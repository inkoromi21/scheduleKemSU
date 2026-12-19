package ru.schedulekemsu.app

import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

internal class CoordinatedTransportTest : EiosApiTestSupport() {
    private fun session(access: String = "old") =
        Session("fixture", access, "refresh", null, accountType = AccountType.STUDENT)

    @Test
    fun hundredInteractiveRequestsUseAtMostTwoSlots() = measure(backgroundOnly = false, mixed = false)

    @Test
    fun hundredBackgroundRequestsUseOnlyOneSlot() = measure(backgroundOnly = true, mixed = false)

    @Test
    fun mixedTrafficHonorsBothLimitsAcrossTransports() = measure(backgroundOnly = false, mixed = true)

    private fun measure(backgroundOnly: Boolean, mixed: Boolean) = runBlocking {
        withTimeout(10_000) {
            val coordinator = NetworkCoordinator()
            val active = AtomicInteger()
            val background = AtomicInteger()
            val peak = AtomicInteger()
            val backgroundPeak = AtomicInteger()
            val total = AtomicInteger()
            val full = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val expected = if (backgroundOnly) 1 else 2
            val api = testApi(coordinator = coordinator) { request ->
                val isBackground = request.url.encodedPath.startsWith("/bg/")
                total.incrementAndGet()
                if (isBackground) backgroundPeak.accumulateAndGet(background.incrementAndGet(), ::maxOf)
                val count = active.incrementAndGet()
                peak.accumulateAndGet(count, ::maxOf)
                if (count == expected) full.complete(Unit)
                try {
                    release.await()
                    yield()
                    request.reply(200, "{}")
                } finally {
                    if (isBackground) background.decrementAndGet()
                    active.decrementAndGet()
                }
            }
            val transports = List(3) { api.SessionTransport() }
            val jobs = List(100) { id ->
                val bg = backgroundOnly || (mixed && id % 2 == 0)
                val priority = when {
                    !bg -> NetworkPriority.INTERACTIVE
                    id % 4 == 0 -> NetworkPriority.PREFETCH
                    else -> NetworkPriority.SYNC
                }
                async(NetworkWork(priority), start = CoroutineStart.UNDISPATCHED) {
                    val path = if (bg) "/bg/$id" else "/ui/$id"
                    transports[id % 3].send(path)
                }
            }
            full.await()
            assertEquals(100 - expected, coordinator.pending().size)
            release.complete(Unit)
            jobs.awaitAll()
            assertEquals(100, total.get())
            assertEquals(expected, peak.get())
            assertEquals(if (backgroundOnly || mixed) 1 else 0, backgroundPeak.get())
            assertEquals(0, active.get())
            assertTrue(coordinator.pending().isEmpty())
        }
    }

    @Test
    fun twoConcurrent401sReleaseBothSlotsBeforeOneRefresh() = runBlocking {
        withTimeout(5_000) {
            val old = AtomicInteger()
            val renewed = AtomicInteger()
            val refresh = AtomicInteger()
            val bothSent = CompletableDeferred<Unit>()
            val api = testApi {
                when {
                    it.url.encodedPath == "/api/refresh-token" -> {
                        refresh.incrementAndGet()
                        it.reply(200, """{"accessToken":"new","refreshToken":"next"}""")
                    }
                    it.header("x-access-token") == "old" -> {
                        if (old.incrementAndGet() == 2) bothSent.complete(Unit)
                        bothSent.await()
                        it.reply(401, """{"message":"jwt expired"}""")
                    }
                    else -> {
                        assertEquals("new", it.header("x-access-token"))
                        renewed.incrementAndGet()
                        it.reply(200, "{}")
                    }
                }
            }
            val manager = EiosSessionManager(api) {}
            manager.session = session()
            List(2) { async { manager.read("/data/$it", emptyMap()) } }.awaitAll()
            assertEquals(2, old.get())
            assertEquals(1, refresh.get())
            assertEquals(2, renewed.get())
        }
    }

    @Test
    fun backgroundRefreshHasAuthPriorityButCannotTakeTheSecondBackgroundSlot() = runBlocking {
        withTimeout(5_000) {
            val coordinator = NetworkCoordinator()
            val paths = CopyOnWriteArrayList<String>()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val api = testApi(coordinator = coordinator) {
                val path = it.url.encodedPath
                paths += path
                if (path == "/hold") {
                    started.complete(Unit)
                    release.await()
                }
                if (path == "/api/refresh-token") it.reply(200, """{"accessToken":"new","refreshToken":"next"}""")
                else it.reply(200, "{}")
            }
            val transport = api.SessionTransport()
            val manager = EiosSessionManager(api) {}
            manager.session = session("e30.eyJleHAiOjF9.signature")
            val holder = async(NetworkWork(NetworkPriority.SYNC)) { transport.send("/hold") }
            started.await()
            val queued = async(NetworkWork(NetworkPriority.PREFETCH), start = CoroutineStart.UNDISPATCHED) {
                transport.send("/prefetch")
            }
            val background = NetworkWork(NetworkPriority.SYNC)
            val refresh = async(background) { manager.restoreSession() }
            while (coordinator.pending().size < 2) yield()
            coordinator.promote(background, NetworkPriority.INTERACTIVE)
            val pending = coordinator.pending().single { it.operation == NetworkOperation.TOKEN_REFRESH }
            assertTrue(pending.background)
            assertEquals(NetworkPriority.AUTH, pending.priority)
            transport.send("/interactive")
            assertEquals(listOf("/hold", "/interactive"), paths)
            release.complete(Unit)
            holder.await()
            refresh.await()
            queued.await()
            assertEquals(listOf("/hold", "/interactive", "/api/refresh-token", "/prefetch"), paths)
        }
    }

    @Test
    fun redirectWaitsForANewSlotBehindAnEarlierRequest() = runBlocking {
        withTimeout(5_000) {
            val coordinator = NetworkCoordinator(NetworkPolicy(maxConcurrentRequests = 1))
            val paths = CopyOnWriteArrayList<String>()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val api = testApi(coordinator = coordinator) {
                paths += it.url.encodedPath
                if (it.url.encodedPath == "/start") {
                    started.complete(Unit)
                    release.await()
                    it.reply(302, "", location = "/target", setCookies = listOf("step=1; Path=/; Secure"))
                } else {
                    assertEquals("step=1", it.header("Cookie"))
                    it.reply(200, "{}")
                }
            }
            val transport = api.SessionTransport()
            val first = async { transport.send("/start") }
            started.await()
            val next = async(start = CoroutineStart.UNDISPATCHED) { transport.send("/other") }
            assertEquals(1, coordinator.pending().size)
            release.complete(Unit)
            assertEquals(200, first.await().status)
            assertEquals(200, next.await().status)
            assertEquals(listOf("/start", "/other", "/target"), paths)
        }
    }

    @Test
    fun closingClientCancelsActiveAndQueuedRequests() = runBlocking {
        withTimeout(5_000) {
            val coordinator = NetworkCoordinator()
            val active = AtomicInteger()
            val started = CompletableDeferred<Unit>()
            val api = testApi(coordinator = coordinator) {
                if (active.incrementAndGet() == 2) started.complete(Unit)
                awaitCancellation()
            }
            val requests = List(8) { id ->
                val transport = api.SessionTransport()
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { transport.send("/data/$id") }.exceptionOrNull()
                }
            }
            started.await()
            assertEquals(6, coordinator.pending().size)
            api.close()
            assertTrue(requests.awaitAll().all { it is CancellationException })
            assertEquals(2, active.get())
            assertTrue(coordinator.pending().isEmpty())
        }
    }

    @Test
    fun logoutDropsQueuedReadsAndPhoto() = invalidateAccount(logout = true)

    @Test
    fun replacementDropsQueuedReadsAndPhoto() = invalidateAccount(logout = false)

    private fun invalidateAccount(logout: Boolean) = runBlocking {
        withTimeout(5_000) {
            val coordinator = NetworkCoordinator()
            val paths = CopyOnWriteArrayList<String>()
            val api = testApi(coordinator = coordinator) {
                paths += it.url.encodedPath
                assertEquals("replacement", it.header("x-access-token"))
                it.reply(200, "{}")
            }
            val manager = EiosSessionManager(api) {}
            val original = session()
            manager.session = original
            val occupied = List(2) {
                async(start = CoroutineStart.UNDISPATCHED) {
                    coordinator.execute(NetworkOperation.DIRECTORY) { awaitCancellation() }
                }
            }
            val reads = List(4) { id ->
                async { runCatching { manager.read("/old/$id", emptyMap()) }.exceptionOrNull() }
            }
            val photo = async { runCatching { manager.photo(original, "/photo", true) }.exceptionOrNull() }
            while (coordinator.pending().size < 5) yield()
            assertTrue(coordinator.pending().any { it.operation == NetworkOperation.PHOTO })
            if (logout) manager.logout {} else manager.session = session("replacement")
            assertTrue((reads + photo).awaitAll().all { it is CancellationException })
            assertTrue(coordinator.pending().isEmpty())
            occupied.forEach { it.cancelAndJoin() }
            if (logout) manager.session = session("replacement")
            manager.read("/new", emptyMap())
            assertEquals(listOf("/new"), paths)
        }
    }

    @Test
    fun streamingPhotoHoldsSlotUntilBodyIsClosed() = runBlocking {
        withTimeout(5_000) {
            val coordinator = NetworkCoordinator()
            val waiting = CompletableDeferred<Unit>()
            val body = ByteChannel()
            val stream = object : ByteReadChannel by body {
                override suspend fun awaitContent(min: Int): Boolean {
                    waiting.complete(Unit)
                    return body.awaitContent(min)
                }
            }
            val api = testApi(coordinator = coordinator) {
                if (it.url.encodedPath == "/photo") Response(200, "", contentType = "image/png", channel = stream)
                else {
                    assertTrue(body.isClosedForRead)
                    it.reply(200, "{}")
                }
            }
            val photo = async(NetworkWork(NetworkPriority.SYNC)) { api.photo("/photo", "test", true) }
            waiting.await()
            val next = async(NetworkWork(NetworkPriority.SYNC), start = CoroutineStart.UNDISPATCHED) {
                api.SessionTransport().send("/api/schedule/integration/teacherList")
            }
            assertEquals(NetworkOperation.DIRECTORY, coordinator.pending().single().operation)
            photo.cancelAndJoin()
            assertEquals(200, next.await().status)
            assertTrue(body.isClosedForRead)
        }
    }
}
