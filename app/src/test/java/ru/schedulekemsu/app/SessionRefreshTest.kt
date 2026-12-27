package ru.schedulekemsu.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

internal class SessionRefreshTest : EiosApiTestSupport() {
    private val expired = "e30.eyJleHAiOjF9.signature"
    private val tokens = """{"accessToken":"new","refreshToken":"next"}"""
    private val expiredReply = """{"message":"jwt expired"}"""
    private val date = "Fri, 18 Dec 2026 10:00:00 GMT"
    private val refreshPath = "/api/refresh-token"

    private fun session(access: String = expired) =
        Session("fixture", access, "refresh", null, "fixture-password", AccountType.STUDENT)

    @Test
    fun twentyExpiredReadsShareOneRefreshAndOnePersistence() = runBlocking {
        withTimeout(5_000) {
            val refreshes = AtomicInteger()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val reads = CopyOnWriteArrayList<String>()
            val saved = CopyOnWriteArrayList<Session>()
            val api = testApi { request ->
                if (request.url.encodedPath == refreshPath) {
                    refreshes.incrementAndGet()
                    started.complete(Unit)
                    release.await()
                    request.reply(200, tokens, setCookies = listOf("sid=rotated; Path=/"))
                } else {
                    assertEquals("new", request.header("x-access-token"))
                    assertEquals("sid=rotated", request.header("Cookie"))
                    reads += request.url.encodedPath
                    request.reply(200, "{}")
                }
            }
            val manager = EiosSessionManager(api) { saved += it }
            manager.session = session()
            val wave = List(20) { id ->
                async(start = CoroutineStart.UNDISPATCHED) { manager.read("/data/$id", emptyMap()) }
            }
            started.await()
            assertTrue(reads.isEmpty())
            release.complete(Unit)
            wave.awaitAll()
            assertEquals(1, refreshes.get())
            assertEquals((0..19).map { "/data/$it" }.sorted(), reads.sorted())
            val stored = saved.single()
            assertSame(stored, manager.session)
            assertEquals("new", stored.access)
            assertEquals("next", stored.refresh)
            assertEquals("sid=rotated", stored.cookies.single().substringBefore(';'))
        }
    }

    @Test
    fun simultaneousExpiredRepliesRepeatEachReadOnlyOnce() = runBlocking {
        withTimeout(5_000) {
            val oldReads = AtomicInteger()
            val allStarted = CompletableDeferred<Unit>()
            val refreshes = AtomicInteger()
            val retries = CopyOnWriteArrayList<String>()
            val api = testApi { request ->
                when {
                    request.url.encodedPath == refreshPath -> {
                        refreshes.incrementAndGet()
                        request.reply(200, tokens)
                    }
                    request.header("x-access-token") == "old" -> {
                        oldReads.incrementAndGet()
                        allStarted.await()
                        request.reply(401, expiredReply)
                    }
                    else -> {
                        assertEquals("new", request.header("x-access-token"))
                        retries += request.url.encodedPath
                        request.reply(200, "{}")
                    }
                }
            }
            val manager = EiosSessionManager(api) {}
            manager.session = session("old")
            // All reads reserve the old transport before the first 401. Only two can be on the wire.
            val wave = List(20) { id ->
                async(start = CoroutineStart.UNDISPATCHED) { manager.read("/data/$id", emptyMap()) }
            }
            allStarted.complete(Unit)
            wave.awaitAll()
            assertEquals(20, oldReads.get())
            assertEquals(1, refreshes.get())
            assertEquals((0..19).map { "/data/$it" }.sorted(), retries.sorted())
        }
    }

    @Test
    fun failureIsSharedByTwentyWaitersAndSubsequentCallsWithoutSchedulingRetries() = runBlocking {
        withTimeout(5_000) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val clock = FakeNetworkClock()
            val api = testApi(coordinator = NetworkCoordinator(clock = clock)) { request ->
                assertEquals(refreshPath, request.url.encodedPath)
                calls.incrementAndGet()
                started.complete(Unit)
                release.await()
                Response(429, "{}", retryAfter = "15", date = date)
            }
            val manager = EiosSessionManager(api, clock.monotonic) { fail("Unexpected persistence") }
            val original = session()
            manager.session = original
            val wave = List(20) { id ->
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { manager.read("/data/$id", emptyMap()) }.exceptionOrNull()
                }
            }
            started.await()
            release.complete(Unit)
            for (error in wave.awaitAll()) {
                assertTrue(error is EiosRefreshFailure)
                assertEquals(429, (error as EiosRefreshFailure).http?.status)
                assertEquals("15", error.retryAfter)
                assertEquals(date, error.http?.serverDate)
            }
            clock.advanceBy(14.seconds)
            repeat(5) {
                assertTrue(runCatching { manager.restoreSession() }.exceptionOrNull() is EiosRefreshFailure)
            }
            assertEquals(1, calls.get())
            assertSame(original, manager.session)
            assertEquals(EiosAuthPhase.EXPIRED, manager.authorization.value.phase)
            clock.advanceBy(1.seconds)
            assertEquals(1, calls.get())
            assertTrue(runCatching { manager.restoreSession() }.exceptionOrNull() is EiosRefreshFailure)
            assertEquals(2, calls.get())
        }
    }

  @Test
  fun repositoryDoesNotRetryRefreshErrorsOrStartPasswordRecovery() = runBlocking {
    for (status in listOf(400, 404, 405, 408, 429, 500, 501, 502, 503, 504, 599)) {
      val requests = CopyOnWriteArrayList<String>()
      val api = testApi {
        requests += it.url.encodedPath
        if (it.url.encodedPath == refreshPath) {
          Response(status, "{}", retryAfter = "3600", date = date)
        } else {
          it.reply(401, expiredReply)
        }
      }
      val graph = scheduleRepositoryTestGraph(
        api = api,
        saveSession = { fail("Unexpected persistence") },
      )
      val original = session("old")
      graph.authRepository.session = original
      repeat(3) {
        val error = runCatching {
          graph.directoryRepository.catalog(Catalog.FACULTIES)
        }.exceptionOrNull() as EiosRefreshFailure
        assertEquals(status, error.http?.status)
        assertEquals(date, error.http?.serverDate)
        assertEquals("3600", error.retryAfter)
      }
      assertEquals(listOf("/api/schedule/integration/facultyList", refreshPath), requests)
      assertSame(original, graph.authRepository.session)
      assertFalse(graph.authRepository.authorization.value.phase.waitsForUser)
    }
  }

  @Test
  fun timeoutAndMalformedSuccessKeepOriginalTokensAndCookies() = runBlocking {
    val bodies = listOf(
      null,
      "",
      "{",
      "{}",
      """{"success":false}""",
      """{"accessToken":"new"}""",
      """{"refreshToken":"new"}""",
      """{"accessToken":"$expired","refreshToken":"next"}""",
      """{"accessToken":"new","refreshToken":"$expired"}""",
      """{"accessToken":"new","refreshToken":" "}""",
    )
    for (body in bodies) {
      val requests = CopyOnWriteArrayList<String>()
      val api = testApi {
        requests += it.url.encodedPath
        if (body == null) {
          throw SocketTimeoutException()
        }
        Response(200, body, setCookies = listOf("sid=discard; Path=/"), date = date)
      }
      val graph = scheduleRepositoryTestGraph(
        api = api,
        saveSession = { fail("Unexpected persistence") },
      )
      val original = session().withCookies(listOf("sid=original; Path=/"))
      graph.authRepository.session = original
      val error = runCatching {
        graph.directoryRepository.catalog(Catalog.FACULTIES)
      }.exceptionOrNull() as EiosRefreshFailure
      val failure = NetworkFailure.classify(error)
      if (body == null) {
        assertEquals(NetworkFailureKind.TIMEOUT, failure.kind)
      } else {
        assertEquals(NetworkFailureKind.INVALID_RESPONSE, failure.kind)
        assertEquals(200, failure.http?.status)
        assertEquals(date, failure.http?.serverDate)
      }
      assertSame(original, graph.authRepository.session)
      assertFalse(graph.authRepository.authorization.value.phase.waitsForUser)
      assertEquals(listOf(refreshPath), requests)
    }
  }

    @Test
    fun cancellingFirstWaiterDoesNotCancelRefreshForAnother() = runBlocking {
        withTimeout(5_000) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val requests = CopyOnWriteArrayList<String>()
            val api = testApi {
                requests += it.url.encodedPath
                if (it.url.encodedPath == refreshPath) {
                    started.complete(Unit)
                    release.await()
                    it.reply(200, tokens)
                } else it.reply(200, "{}")
            }
            val manager = EiosSessionManager(api) {}
            manager.session = session()
            val first = async { manager.read("/cancel", emptyMap()) }
            started.await()
            val other = async(start = CoroutineStart.UNDISPATCHED) { manager.read("/keep", emptyMap()) }
            first.cancelAndJoin()
            release.complete(Unit)
            other.await()
            assertEquals(listOf(refreshPath, "/keep"), requests)
            assertEquals("next", manager.session?.refresh)
        }
    }

    @Test
    fun logoutCancelsRefreshWithoutWaitingForServer() = runBlocking {
        withTimeout(5_000) {
            val started = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val api = testApi {
                started.complete(Unit)
                try { awaitCancellation() } finally { stopped.complete(Unit) }
            }
            val manager = EiosSessionManager(api) { fail("Unexpected persistence") }
            manager.session = session()
            val pending = async { runCatching { manager.restoreSession() }.exceptionOrNull() }
            started.await()
            manager.logout {}
            stopped.await()
            assertTrue(pending.await() is CancellationException)
            assertNull(manager.session)
            assertEquals(EiosAuthPhase.SIGNED_OUT, manager.authorization.value.phase)
        }
    }

    @Test
    fun lateRefreshCannotOverwriteReplacementEvenWithSameLogin() = runBlocking {
        withTimeout(5_000) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val replied = CompletableDeferred<Unit>()
            val api = testApi {
                if (it.url.encodedPath == refreshPath) {
                    started.complete(Unit)
                    withContext(NonCancellable) {
                        release.await()
                        it.reply(200, tokens, setCookies = listOf("sid=late; Path=/")).also { replied.complete(Unit) }
                    }
                } else {
                    assertEquals("replacement", it.header("x-access-token"))
                    assertNull(it.header("Cookie"))
                    it.reply(200, "{}")
                }
            }
            val saved = CopyOnWriteArrayList<Session>()
            val manager = EiosSessionManager(api) { saved += it }
            manager.session = session()
            val pending = async { runCatching { manager.read("/old", emptyMap()) }.exceptionOrNull() }
            val replacement = session("replacement")
            try {
                started.await()
                manager.session = replacement
                manager.read("/new", emptyMap())
            } finally { release.complete(Unit) }
            replied.await()
            assertTrue(pending.await() is CancellationException)
            assertSame(replacement, manager.session)
            assertTrue(saved.isEmpty())
        }
    }
    @Test
    fun newLoginReplacesAccountWhileOldRefreshIsPending() = runBlocking {
        withTimeout(5_000) {
            val started = CompletableDeferred<Unit>()
            val saved = CopyOnWriteArrayList<Session>()
            val api = testApi {
                when (it.url.encodedPath) {
                    refreshPath -> {
                        started.complete(Unit)
                        awaitCancellation()
                    }
                    EiosApi.loginPath -> it.reply(200, tokens)
                    EiosSessionManager.PROFILE -> it.reply(200, """{"userType":"обучающийся"}""")
                    else -> error("Unexpected request")
                }
            }
            val manager = EiosSessionManager(api) { saved += it }
            manager.session = session()
            val old = async { runCatching { manager.restoreSession() }.exceptionOrNull() }
            started.await()
            val next = manager.login("another", "fixture-password")
            assertTrue(old.await() is CancellationException)
            assertSame(next, manager.session)
            assertEquals("another", saved.single().login)
            assertEquals(EiosAuthPhase.READY, manager.authorization.value.phase)
        }
    }

    @Test
    fun expiryAfterRotationCannotTriggerAnotherRefreshOrReadReplay() = runBlocking {
        val requests = CopyOnWriteArrayList<String>()
        val api = testApi {
            requests += it.url.encodedPath
            if (it.url.encodedPath == refreshPath) it.reply(200, tokens)
            else it.reply(401, expiredReply)
        }
        val manager = EiosSessionManager(api) {}
        manager.session = session("old")
        repeat(3) {
            val error = runCatching { manager.read("/data", emptyMap()) }.exceptionOrNull() as EiosAuthFailure
            assertEquals(EiosAuthProblem.SESSION_EXPIRED, error.problem)
            assertEquals(401, error.http?.status)
        }
        assertEquals(listOf("/data", refreshPath, "/data"), requests)
    }

    @Test
    fun successfulReadOnPreviousTransportFinishesWithoutReplacingRotatedCookies() = runBlocking {
        withTimeout(5_000) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val saved = CopyOnWriteArrayList<Session>()
            val api = testApi {
                when {
                    it.url.encodedPath == "/slow" -> {
                        started.complete(Unit)
                        release.await()
                        it.reply(200, """{"value":"original"}""", setCookies = listOf("sid=late; Path=/"))
                    }
                    it.url.encodedPath == refreshPath ->
                        it.reply(200, tokens, setCookies = listOf("sid=current; Path=/"))
                    it.header("x-access-token") == "old" -> it.reply(401, expiredReply)
                    else -> {
                        assertEquals("sid=current", it.header("Cookie"))
                        it.reply(200, "{}")
                    }
                }
            }
            val manager = EiosSessionManager(api) { saved += it }
            manager.session = session("old")
            val slow = async { manager.read("/slow", emptyMap()) }
            try {
                started.await()
                manager.read("/fast", emptyMap())
            } finally { release.complete(Unit) }
            assertEquals("original", slow.await().text("value"))
            manager.read("/check", emptyMap())
            assertEquals("sid=current", saved.single().cookies.single().substringBefore(';'))
            assertSame(saved.single(), manager.session)
        }
    }
}
