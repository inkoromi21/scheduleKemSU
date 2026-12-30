package ru.schedulekemsu.app

import io.ktor.utils.io.ByteChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

internal class RateLimitTransportTest : EiosApiTestSupport() {
    private val clock = FakeNetworkClock(1_000_000)
    private val saved = mutableMapOf<NetworkTarget, SavedLimit>()
    private val store = object : LimitStore {
        override fun load(target: NetworkTarget) = saved[target]
        override fun save(target: NetworkTarget, limit: SavedLimit?) {
            if (limit == null) saved.remove(target) else saved[target] = limit
        }
    }

    private fun coordinator() = NetworkCoordinator(clock = clock, store = store, jitter = { 0 })
    private fun session(login: String) = Session(login, "old", "refresh", null, accountType = AccountType.STUDENT)

    @Test
    fun competingLimitsKeepLaterDeadlineAndFailQueuedOperationsWithoutSending() = runBlocking {
        withTimeout(5_000) {
            for (second in listOf("86400", "30")) {
                val network = coordinator()
                val count = AtomicInteger()
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val transport = testApi(coordinator = network) {
                    if (count.incrementAndGet() == 2) started.complete(Unit)
                    started.await()
                    if (it.url.encodedPath == "/second") {
                        release.await()
                        Response(429, "{}", retryAfter = second)
                    } else Response(503, "{}", retryAfter = "3600")
                }.SessionTransport()
                val late = async { transport.send("/second") }
                val first = async { transport.send("/first") }
                val queued = List(12) {
                    async { runCatching { transport.send("/queued") }.exceptionOrNull() }
                }
                assertEquals(503, first.await().status)
                assertTrue(queued.awaitAll().all { it is NetworkPaused })
                release.complete(Unit)
                assertEquals(429, late.await().status)
                val expected = maxOf(3600, second.toInt()) * 1000L
                assertEquals(expected, network.paused()?.remainingMillis)
                assertEquals(expected, coordinator().paused()?.remainingMillis)
                assertTrue(network.pending().isEmpty())
                assertEquals(2, count.get())
                saved.clear()
            }
        }
    }

    @Test
    fun olderSuccessCannotShortenPauseAndNoLoginOrRefreshCanBypassIt() = runBlocking {
        withTimeout(5_000) {
            val network = coordinator()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val count = AtomicInteger()
            val api = testApi(coordinator = network) {
                if (count.incrementAndGet() == 1) {
                    started.complete(Unit)
                    release.await()
                    it.reply(200, "{}")
                } else Response(429, "{}", retryAfter = "86400")
            }
            val transport = api.SessionTransport()
            val early = async { transport.send("/old") }
            started.await()
            assertEquals(429, transport.send("/limit").status)
            release.complete(Unit)
            assertEquals(200, early.await().status)
            clock.advanceBy(3600.seconds)
            for (path in listOf(EiosApi.loginPath, "/api/auth-by-code", "/api/refresh-token", "/read")) {
                val error = runCatching { transport.send(path, body = buildJsonObject {}) }.exceptionOrNull()
                assertEquals(82_800_000L, (error as NetworkPaused).remainingMillis)
            }
            assertEquals(2, count.get())
        }
    }

  @Test
  fun restartLogoutReplacementCacheCleanupAndReconnectionKeepDeadlineAndCachedData() = runBlocking {
    var count = 0
    val network = coordinator()
    val initialApi = testApi(coordinator = network) {
      count++
      Response(429, "{}", retryAfter = "3600")
    }
    val graph = scheduleRepositoryTestGraph(initialApi)
    graph.authRepository.session = session("first")
    val directory = graph.directoryRepository
    val firstFailure = runCatching { directory.catalog(Catalog.TEACHERS) }.exceptionOrNull()
    assertEquals("3600", (firstFailure as EiosTransientFailure).retryAfter)
    val table = TimeTable(
      ScheduleSnapshot(1, "test", ScheduleKind.GROUP, null, buildJsonObject {}, "saved"),
      emptyList(),
    )
    assertSame(table, graph.cacheStore.refreshLocalSchedules("first", listOf(table)).single())
    val beforeClear = graph.cacheStore.capture()
    graph.settingsRepository.clearCachedData("first")
    assertFalse(graph.cacheStore.isScheduleCurrent(beforeClear))
    graph.authRepository.session = session("second")
    val afterReplacement = runCatching { directory.catalog(Catalog.TEACHERS) }.exceptionOrNull()
    assertTrue(afterReplacement is NetworkPaused)
    graph.authRepository.logout()
    assertNull(graph.authRepository.session)
    graph.authRepository.session = session("third")
    val afterLogout = runCatching { directory.catalog(Catalog.GROUPS) }.exceptionOrNull()
    assertTrue(afterLogout is NetworkPaused)
    clock.advanceBy(90.seconds)
    val restored = coordinator()
    for (offline in listOf(true, false)) {
      val api = testApi(offline = offline, coordinator = restored) {
        count++
        it.reply(200, "{}")
      }
      val error = runCatching { api.SessionTransport().send("/read") }.exceptionOrNull()
      assertEquals(3_510_000L, (error as NetworkPaused).remainingMillis)
    }
    assertEquals(1, count)
  }

    @Test
    fun onlyOneRealProbeThenSerialRecoveryAndNormalParallelismAfterRestart() = runBlocking {
        withTimeout(5_000) {
            val original = testApi(coordinator = coordinator()) { Response(429, "{}", retryAfter = "30") }
            original.SessionTransport().send("/limit")
            clock.advanceBy(30.seconds)
            val network = coordinator()
            val calls = AtomicInteger()
            val starts = List(4) { CompletableDeferred<Unit>() }
            val gates = List(4) { CompletableDeferred<Unit>() }
            val transport = testApi(coordinator = network) {
                val index = calls.getAndIncrement()
                starts[index].complete(Unit)
                gates[index].await()
                it.reply(200, "{}")
            }.SessionTransport()
            assertEquals(0, calls.get())
            val reads = List(4) { async(start = CoroutineStart.UNDISPATCHED) { transport.send("/data/$it") } }
            starts[0].await()
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { transport.send("/cancel") }
            assertEquals(4, network.pending().size)
            waiting.cancelAndJoin()
            assertEquals(3, network.pending().size)
            assertEquals(1, calls.get())
            gates[0].complete(Unit)
            starts[1].await()
            assertEquals(2, calls.get())
            assertEquals(2, network.pending().size)
            gates[1].complete(Unit)
            starts[2].await()
            starts[3].await()
            assertEquals(4, calls.get())
            gates.forEach { it.complete(Unit) }
            reads.awaitAll()
            assertTrue(saved.isEmpty())
        }
    }

    @Test
    fun probeCancellationReleasesSlotWithoutOpeningSecondLane() = runBlocking {
        withTimeout(5_000) {
            val network = coordinator()
            val started = CompletableDeferred<Unit>()
            val count = AtomicInteger()
            val transport = testApi(coordinator = network) {
                when (count.incrementAndGet()) {
                    1 -> it.reply(500, "{}")
                    2 -> { started.complete(Unit); awaitCancellation() }
                    else -> it.reply(502, "{}")
                }
            }.SessionTransport()
            transport.send("/initial")
            clock.advanceBy(30.seconds)
            val probe = async { transport.send("/probe") }
            started.await()
            val next = async(start = CoroutineStart.UNDISPATCHED) { transport.send("/next") }
            assertEquals(1, network.pending().size)
            probe.cancelAndJoin()
            assertEquals(502, next.await().status)
            assertEquals(60_000L, network.paused()?.remainingMillis)
            assertEquals(3, count.get())
        }
    }

    @Test
    fun repeatedOverloadIncreasesDelayAcrossRestartWithoutTimerOrRetries() = runBlocking {
        var count = 0
        val statuses = listOf(500, 502, 503, 504, 503, 500, 502)
        for ((index, seconds) in listOf(30, 60, 120, 240, 480, 900, 900).withIndex()) {
            val network = coordinator()
            val transport = testApi(coordinator = network) {
                count++
                it.reply(statuses[index], "{}")
            }.SessionTransport()
            assertEquals(statuses[index], transport.send("/data").status)
            assertEquals(seconds * 1000L, network.paused()?.remainingMillis)
            clock.advanceBy((seconds - 1).seconds)
            assertTrue(runCatching { transport.send("/blocked") }.exceptionOrNull() is NetworkPaused)
            clock.advanceBy(1.seconds)
            assertEquals(index + 1, count)
        }
    }

    @Test
    fun onlySeparatePhotoHostHasAnIndependentGate() = runBlocking {
        var count = 0
        val network = coordinator()
        val api = testApi(origin = "https://api-next.kemsu.ru/", coordinator = network) {
            count++
            when (it.url.host) {
                "api.kemsu.ru" -> Response(429, "{}", retryAfter = "3600")
                else -> it.reply(503, "{}")
            }
        }
        repeat(2) {
            val failure = runCatching { api.photo("https://api.kemsu.ru/photo", "token", false) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(NetworkFailureKind.RATE_LIMITED, NetworkFailure.classify(failure as IOException).kind)
        }
        assertNull(network.paused())
        assertEquals(503, api.SessionTransport().send("/read").status)
        val blocked = runCatching { api.photo("/photo", "token", true) }.exceptionOrNull()
        assertTrue(generateSequence(blocked) { it.cause }.any { it is NetworkPaused })
        assertEquals(30_000L, network.paused()?.remainingMillis)
        assertEquals(3_600_000L, network.paused(NetworkTarget.PHOTO_HOST)?.remainingMillis)
        assertEquals(2, count)
    }

    @Test
    fun safeGetsRetryOnceButMalformedJsonAndStatusErrorsAreTerminal() = runBlocking {
        for (scenario in listOf("timeout", "disconnect", "408", "401", "403", "404", "json")) {
            var count = 0
            val transport = testApi {
                count++
                when (scenario) {
                    "timeout" -> throw SocketTimeoutException()
                    "disconnect" -> throw EOFException()
                    "json" -> it.reply(200, "{")
                    else -> it.reply(scenario.toInt(), "{}")
                }
            }.SessionTransport()
            val result = runCatching { transport.send("/read") }
            if (scenario == "json") assertTrue(result.exceptionOrNull() is EiosInvalidResponse)
            assertEquals(scenario, if (scenario in listOf("timeout", "disconnect", "408")) 2 else 1, count)
        }
    }

    @Test
    fun transportFailureWindowCountsPhysicalAttemptsAndStopsRetryOnThirdFailure() = runBlocking {
        var count = 0
        val network = coordinator()
        val transport = testApi(coordinator = network) { count++; throw EOFException() }.SessionTransport()
        runCatching { transport.send("/first") }
        assertEquals(2, count)
        clock.advanceBy(61.seconds)
        runCatching { transport.send("/next") }
        assertNull(network.paused())
        runCatching { transport.send("/last") }
        assertEquals(30_000L, network.paused()?.remainingMillis)
        assertTrue(runCatching { transport.send("/blocked") }.exceptionOrNull() is NetworkPaused)
        assertEquals(5, count)
    }

    @Test
    fun postLoginTwoFactorAndRefreshNeverRepeat() = runBlocking {
        for (path in listOf(EiosApi.loginPath, "/api/auth-by-code", "/api/refresh-token", "/post")) {
            for (status in listOf(408, 429, 503, null)) {
                var count = 0
                val transport = testApi {
                    count++
                    if (status == null) throw SocketTimeoutException()
                    it.reply(status, "{}")
                }.SessionTransport()
                runCatching { transport.send(path, body = buildJsonObject {}) }
                assertEquals("$path $status", 1, count)
            }
        }
    }

    @Test
    fun refreshBackoffUsesSharedDeadlineAndCannotBeBypassedFromAnotherSubsystem() = runBlocking {
        val network = coordinator()
        var count = 0
        val api = testApi(coordinator = network) {
            count++
            Response(503, "{}", retryAfter = "3600")
        }
        val manager = EiosSessionManager(api, clock.monotonic) {}
        manager.session = Session("student", "e30.eyJleHAiOjF9.signature", "refresh", null, accountType = AccountType.STUDENT)
        repeat(2) {
            val error = runCatching { manager.read("/protected", emptyMap()) }.exceptionOrNull()
            assertEquals("3600", (error as EiosRefreshFailure).retryAfter)
            clock.advanceBy(31.seconds)
        }
        assertTrue(runCatching { api.SessionTransport().send("/other") }.exceptionOrNull() is NetworkPaused)
        assertEquals(1, count)
    }

    @Test
    fun repeatedReadingAfterJwtRefreshHasNoExtraTransportRetry() = runBlocking {
        val paths = mutableListOf<String>()
        val api = testApi {
            paths += it.url.encodedPath
            when {
                it.url.encodedPath == "/api/refresh-token" -> it.reply(200, """{"accessToken":"new","refreshToken":"next"}""")
                it.header("x-access-token") == "old" -> it.reply(401, """{"message":"jwt expired"}""")
                else -> it.reply(408, "{}")
            }
        }
        val manager = EiosSessionManager(api) {}
        manager.session = session("first")
        val failure = runCatching { manager.read("/protected", emptyMap()) }.exceptionOrNull()
        assertEquals(408, (failure as EiosTransientFailure).http?.status)
        assertEquals(listOf("/protected", "/api/refresh-token", "/protected"), paths)
    }

    @Test
    fun headersCloseAdmissionBeforeBodyFinishesAndCancellationKeepsLimit() = runBlocking {
        withTimeout(5_000) {
            val network = coordinator()
            val body = ByteChannel()
            val count = AtomicInteger()
            val api = testApi(coordinator = network) {
                count.incrementAndGet()
                Response(429, "", channel = body, retryAfter = "3600")
            }
            val transport = api.SessionTransport()
            val pending = async { transport.send("/slow") }
            while (network.paused() == null) yield()
            assertTrue(pending.isActive)
            assertTrue(runCatching { transport.send("/blocked") }.exceptionOrNull() is NetworkPaused)
            pending.cancelAndJoin()
            assertEquals(3_600_000L, coordinator().paused()?.remainingMillis)
            assertEquals(1, count.get())
            assertTrue(network.pending().isEmpty())
        }
    }

  @Test
  fun calendarFallbackCannotStartAnotherRequestAfterOverload() = runBlocking {
    val paths = mutableListOf<String>()
    val network = coordinator()
    val api = testApi(coordinator = network) {
      paths += it.url.encodedPath
      it.reply(503, "{}")
    }
    val graph = scheduleRepositoryTestGraph(api)
    graph.authRepository.session = session("first")
    val error = runCatching {
      graph.tableLoader.load(Choice(1, "test", ScheduleKind.GROUP))
    }.exceptionOrNull()
    assertTrue(error is NetworkPaused)
    assertEquals(listOf("/api/schedule/integration/currentDayInfo"), paths)
  }

    @Test
    fun explicitServerDelayOn408PreventsImmediateRetry() = runBlocking {
        val network = coordinator()
        var count = 0
        val transport = testApi(coordinator = network) {
            count++
            Response(408, "{}", retryAfter = "3600")
        }.SessionTransport()
        assertEquals(408, transport.send("/read").status)
        assertEquals(3_600_000L, network.paused()?.remainingMillis)
        assertEquals(1, count)
    }

  @Test
  fun photoTimeoutHasOneRetryAndInvalidMimeDoesNotRetry() = runBlocking {
    var count = 0
    val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
    val api = testApi {
      when (++count) {
        1 -> it.reply(408, "{}")

        2 -> Response(
          200,
          "",
          contentType = "image/png",
          channel = io.ktor.utils.io.ByteReadChannel(png),
        )

        else -> Response(200, "invalid", contentType = "text/plain")
      }
    }
    assertArrayEquals(png, api.photo("/photo", "token", true))
    assertEquals(2, count)
    val invalid = runCatching { api.photo("/wrong", "token", true) }.exceptionOrNull()
    assertTrue(invalid is IOException)
    assertEquals(3, count)
  }

  @Test
  fun offlineDisconnectDoesNotRetryOrTriggerServerBackoffPause() = runBlocking {
    val calls = AtomicInteger()
    val network = coordinator()
    val offlineApi = testApi(offline = true, coordinator = network) {
      calls.incrementAndGet()
      throw EOFException("network lost")
    }
    val offlineTransport = offlineApi.SessionTransport()

    repeat(3) { index ->
      val error = runCatching { offlineTransport.send("/drop/$index") }.exceptionOrNull()
      assertTrue(error is EiosAuthFailure)
      assertEquals(EiosAuthProblem.OFFLINE, (error as EiosAuthFailure).problem)
    }
    assertEquals(3, calls.get())
    assertNull(network.paused())

    val photoError = runCatching {
      offlineApi.photo("/photo-drop", "token", true)
    }.exceptionOrNull()
    assertTrue(photoError is IOException)
    assertEquals(NetworkFailureKind.OFFLINE, NetworkFailure.classify(photoError as Exception).kind)
    assertEquals(4, calls.get())
    assertNull(network.paused())
    assertNull(network.paused(NetworkTarget.PHOTO_HOST))

    val onlineApi = testApi(offline = false, coordinator = network) { request ->
      calls.incrementAndGet()
      request.reply(200, """{"ok":true}""")
    }
    assertEquals(200, onlineApi.SessionTransport().send("/recover").status)
    assertEquals(5, calls.get())
  }
}
