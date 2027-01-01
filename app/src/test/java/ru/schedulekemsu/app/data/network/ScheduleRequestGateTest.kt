package ru.schedulekemsu.app.data.network

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.EiosError
import ru.schedulekemsu.app.EiosHttpFailure
import ru.schedulekemsu.app.EiosSessionManager
import ru.schedulekemsu.app.FakeNetworkClock
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkOperation
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.UnconfirmedSchedule
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.di.AppContainer
import ru.schedulekemsu.app.reply
import ru.schedulekemsu.app.studentTestSession

internal class ScheduleRequestGateTest : EiosApiTestSupport() {
  @Test
  fun calendarCacheFollowsAccountAndClearEpochs() = runBlocking {
    val hits = AtomicInteger()
    val api = testApi { it.reply(200, """{"call":${hits.incrementAndGet()}}""") }
    val (auth, _, gate) = createGate(api)
    gate.withBatch {
      suspend fun call() = gate.read("currentDayInfo")["call"].toString()
      assertEquals("1", call())
      auth.session = studentTestSession("student-1", "access-2")
      assertEquals("2", call())
      auth.session = studentTestSession("student-2", "access-3")
      assertEquals("3", call())
      gate.resetScope()
      assertEquals("4", call())
      auth.logout()
      assertTrue(runCatching { call() }.exceptionOrNull() is EiosError)
      assertEquals(4, hits.get())
    }
  }

  @Test
  fun warmCalendarStillChecksBrowserQuery() = runBlocking {
    val hits = AtomicInteger()
    val api = testApi(browser = true) {
      hits.incrementAndGet()
      it.reply(200, """{"success":true}""")
    }
    val (_, _, gate) = createGate(api, browser = true)
    gate.withBatch {
      gate.read("currentDayInfo")
      val error = runCatching {
        gate.read("currentDayInfo", mapOf("unexpected" to 1))
      }.exceptionOrNull()
      assertTrue(error is UnconfirmedSchedule)
      assertEquals(1, hits.get())
    }
  }

  @Test
  fun lateCalendarOwnerCannotOverwriteNewEpochInSharedBatch() = runBlocking {
    withTimeout(5_000L) {
      val started = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val hits = AtomicInteger()
      val api = testApi {
        val call = hits.incrementAndGet()
        if (call == 1) {
          started.complete(Unit)
          release.await()
        }
        it.reply(200, """{"call":$call}""")
      }
      val (_, _, gate) = createGate(api)
      gate.withBatch {
        coroutineScope {
          val old = async { gate.read("weekList") }
          started.await()
          gate.resetScope()
          try {
            assertEquals("2", gate.read("weekList")["call"].toString())
          } finally {
            release.complete(Unit)
          }
          assertEquals("1", old.await()["call"].toString())
          assertEquals("2", gate.read("weekList")["call"].toString())
          assertEquals(2, hits.get())
        }
      }
    }
  }

  @Test
  fun childrenShareOnlyMatchingCalendarQueriesWithinOneBatch() = runBlocking {
    val hits = AtomicInteger()
    val api = testApi { it.reply(200, """{"call":${hits.incrementAndGet()}}""") }
    val (_, _, gate) = createGate(api)
    suspend fun read(id: Int) = gate.read("weekList", mapOf("id" to id))
    gate.withBatch {
      coroutineScope {
        val first = async(Dispatchers.Default) { read(1) }
        val second = async(Dispatchers.Default) { read(1) }
        val other = async(Dispatchers.Default) { gate.read("currentDayInfo") }
        assertEquals(first.await(), second.await())
        other.await()
        assertTrue(read(2) != first.await())
      }
    }
    assertEquals(3, hits.get())
    gate.withBatch { read(1) }
    assertEquals(4, hits.get())
  }

  @Test
  fun mutatingQueryMapAfterRequestOnceDoesNotCorruptBatchReuse() = runBlocking {
    val hits = AtomicInteger()
    val nanos = AtomicLong(1_000L)
    val api = testApi { request ->
      val attempt = hits.incrementAndGet()
      request.reply(200, """{"success":true,"attempt":$attempt}""")
    }
    val (_, _, gate) = createGate(api, nanoClock = nanos::get)
    val mutableQuery = mutableMapOf("prepId" to 7)

    gate.withBatch {
      val first = gate.requestOnce("prepSheduleTable", mutableQuery)
      mutableQuery["prepId"] = 99
      nanos.addAndGet(50L)

      val reused = gate.requestOnce("prepSheduleTable", mapOf("prepId" to 7))
      assertEquals(first, reused)
      assertEquals(1, hits.get())

      val distinct = gate.requestOnce("prepSheduleTable", mutableQuery)
      assertEquals("2", distinct.body["attempt"].toString())
      assertEquals(2, hits.get())
    }
  }

  @Test
  fun deduplicatesConcurrentRequestsForSameSchedule() = runBlocking {
    withTimeout(5_000L) {
      val started = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val hits = AtomicInteger()
      val api = testApi { request ->
        hits.incrementAndGet()
        started.complete(Unit)
        release.await()
        request.reply(200, """{"success":true,"version":1}""")
      }
      val (_, _, gate) = createGate(api)

      val first = async(start = CoroutineStart.UNDISPATCHED) {
        gate.requestOnce("getGroupSheduleTable", mapOf("groupId" to 42, "semesterWeekId" to 7))
      }
      started.await()
      val second = async(start = CoroutineStart.UNDISPATCHED) {
        gate.requestOnce("getGroupSheduleTable", mapOf("groupId" to 42, "semesterWeekId" to 7))
      }
      yield()
      release.complete(Unit)

      val firstResult = first.await()
      val secondResult = second.await()
      assertEquals(1, hits.get())
      assertEquals(firstResult, secondResult)
    }
  }

  @Test
  fun executesDifferentScheduleRequestsIndependently() = runBlocking {
    withTimeout(5_000L) {
      val firstStarted = CompletableDeferred<Unit>()
      val secondStarted = CompletableDeferred<Unit>()
      val releaseAll = CompletableDeferred<Unit>()
      val hits = AtomicInteger()
      val api = testApi { request ->
        hits.incrementAndGet()
        when (request.url.encodedPath) {
          "/api/schedule/integration/getGroupSheduleTable" -> {
            firstStarted.complete(Unit)
            releaseAll.await()
            request.reply(200, """{"success":true,"kind":"group"}""")
          }

          "/api/schedule/integration/prepSheduleTable" -> {
            secondStarted.complete(Unit)
            releaseAll.await()
            request.reply(200, """{"success":true,"kind":"teacher"}""")
          }

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
      val (_, _, gate) = createGate(api)

      val groupCall = async(start = CoroutineStart.UNDISPATCHED) {
        gate.requestOnce("getGroupSheduleTable", mapOf("groupId" to 10, "semesterWeekId" to 3))
      }
      val teacherCall = async(start = CoroutineStart.UNDISPATCHED) {
        gate.requestOnce("prepSheduleTable", mapOf("prepId" to 20))
      }
      firstStarted.await()
      secondStarted.await()
      releaseAll.complete(Unit)

      assertEquals("\"group\"", groupCall.await().body["kind"].toString())
      assertEquals("\"teacher\"", teacherCall.await().body["kind"].toString())
      assertEquals(2, hits.get())
    }
  }

  @Test
  fun reusesRecentResponseInsideBatchAndFetchesFreshOutsideBatch() = runBlocking {
    val hits = AtomicInteger()
    val nanos = AtomicLong(1_000L)
    val api = testApi { request ->
      val attempt = hits.incrementAndGet()
      request.reply(200, """{"success":true,"attempt":$attempt}""")
    }
    val (_, _, gate) = createGate(api, nanoClock = nanos::get)

    gate.withBatch {
      val first = gate.requestOnce("prepSheduleTable", mapOf("prepId" to 7))
      nanos.addAndGet(50L)
      val reused = gate.requestOnce("prepSheduleTable", mapOf("prepId" to 7))
      assertEquals(first, reused)
      assertEquals(1, hits.get())

      val firstCal = gate.read("currentDayInfo")
      val cachedCal = gate.read("currentDayInfo")
      assertEquals(firstCal, cachedCal)
      assertEquals(2, hits.get())
    }

    // Outside the batch, startedAt is null so a fresh network read is performed.
    val fresh = gate.requestOnce("prepSheduleTable", mapOf("prepId" to 7))
    assertEquals("3", fresh.body["attempt"].toString())
    assertEquals(3, hits.get())
  }

  @Test
  fun cancellingWaiterKeepsOwnerAliveAndCancellingOwnerLetsWaiterRetry() = runBlocking {
    withTimeout(5_000L) {
      val firstStarted = CompletableDeferred<Unit>()
      val releaseFirst = CompletableDeferred<Unit>()
      val secondStarted = CompletableDeferred<Unit>()
      val releaseSecond = CompletableDeferred<Unit>()
      val hits = AtomicInteger()
      val api = testApi { request ->
        when (hits.incrementAndGet()) {
          1 -> {
            firstStarted.complete(Unit)
            releaseFirst.await()
            request.reply(200, """{"success":true,"call":1}""")
          }

          2 -> {
            secondStarted.complete(Unit)
            releaseSecond.await()
            request.reply(200, """{"success":true,"call":2}""")
          }

          else -> request.reply(200, """{"success":true,"call":3}""")
        }
      }
      val (_, _, gate) = createGate(api)

      // Scenario 1: cancelling one waiter does not cancel the in-flight owner.
      val owner = async(start = CoroutineStart.UNDISPATCHED) {
        gate.requestOnce("prepSheduleTable", mapOf("prepId" to 5))
      }
      firstStarted.await()
      val cancelledWaiter = async(start = CoroutineStart.UNDISPATCHED) {
        gate.requestOnce("prepSheduleTable", mapOf("prepId" to 5))
      }
      yield()
      cancelledWaiter.cancelAndJoin()
      releaseFirst.complete(Unit)
      assertEquals("1", owner.await().body["call"].toString())
      assertEquals(1, hits.get())

      // Scenario 2: cancelling the owner allows a waiting caller to re-acquire and succeed.
      val doomedOwner = async(start = CoroutineStart.UNDISPATCHED) {
        gate.requestOnce("prepSheduleTable", mapOf("prepId" to 6))
      }
      secondStarted.await()
      val survivingWaiter = async(start = CoroutineStart.UNDISPATCHED) {
        gate.requestOnce("prepSheduleTable", mapOf("prepId" to 6))
      }
      yield()
      doomedOwner.cancelAndJoin()
      releaseSecond.complete(Unit)
      assertEquals("3", survivingWaiter.await().body["call"].toString())
      assertEquals(3, hits.get())
    }
  }

  @Test
  fun failedSharedRequestIsEvictedSoNextAttemptFetchesAgain() = runBlocking {
    val hits = AtomicInteger()
    val api = testApi { request ->
      if (hits.incrementAndGet() == 1) {
        request.reply(404, """{"success":false}""")
      } else {
        request.reply(200, """{"success":true,"recovered":true}""")
      }
    }
    val (_, _, gate) = createGate(api)

    val failure = runCatching {
      gate.requestOnce("prepSheduleTable", mapOf("prepId" to 9))
    }.exceptionOrNull()
    assertTrue(failure is EiosHttpFailure)
    assertEquals(1, hits.get())

    val recovered = gate.requestOnce("prepSheduleTable", mapOf("prepId" to 9))
    assertEquals("true", recovered.body["recovered"].toString())
    assertEquals(2, hits.get())
  }

  @Test
  fun sessionReplacementAndLogoutResetEpochAndPreventCrossAccountReuse() = runBlocking {
    val hits = AtomicInteger()
    val nanos = AtomicLong(10_000L)
    val api = testApi { request ->
      val call = hits.incrementAndGet()
      request.reply(200, """{"success":true,"call":$call}""")
    }
    val (authRepository, _, gate) = createGate(api, nanoClock = nanos::get)
    val initialEpoch = gate.currentEpoch()

    gate.withBatch {
      val first = gate.requestOnce("shedule")
      assertEquals("1", first.body["call"].toString())

      // Immediate re-login under the SAME login replaces session and resets request scope.
      authRepository.session = studentTestSession("student-1", "access-2")
      val afterReplaceEpoch = gate.currentEpoch()
      assertNotSame(initialEpoch, afterReplaceEpoch)

      val second = gate.requestOnce("shedule")
      assertEquals("2", second.body["call"].toString())

      authRepository.logout()
      val afterLogoutEpoch = gate.currentEpoch()
      assertNotSame(afterReplaceEpoch, afterLogoutEpoch)
    }
    assertEquals(2, hits.get())
  }

  @Test
  fun browserModeEnforcesEndpointAllowlistAndDisablesPerWeekDownload() = runBlocking {
    val hits = AtomicInteger()
    val api = testApi(browser = true) { request ->
      hits.incrementAndGet()
      request.reply(200, """{"success":true}""")
    }
    val (_, _, gate) = createGate(api, browser = true)

    assertFalse(gate.supportsPerWeekDownload)

    // Allowed browser endpoints succeed.
    gate.requestOnce("shedule")
    gate.requestOnce("groupSchedule", mapOf("groupId" to 12))
    gate.requestOnce("prepScheduleById", mapOf("prepId" to 34))
    assertEquals(3, hits.get())

    // Mobile-only endpoints are blocked without hitting the network.
    val blockedWeekList = runCatching { gate.requestOnce("weekList") }.exceptionOrNull()
    val blockedMobileGroup = runCatching {
      gate.requestOnce("getGroupSheduleTable", mapOf("groupId" to 12, "semesterWeekId" to 1))
    }.exceptionOrNull()
    val blockedZeroId = runCatching {
      gate.requestOnce("groupSchedule", mapOf("groupId" to 0))
    }.exceptionOrNull()
    assertTrue(blockedWeekList is UnconfirmedSchedule)
    assertTrue(blockedMobileGroup is UnconfirmedSchedule)
    assertTrue(blockedZeroId is UnconfirmedSchedule)
    assertEquals(3, hits.get())
  }

  @Test
  fun logoutCancelsInFlightRequestThroughAuthorizedClient() = runBlocking {
    withTimeout(5_000L) {
      val started = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val api = testApi { request ->
        started.complete(Unit)
        release.await()
        request.reply(200, """{"success":true}""")
      }
      val (authRepository, _, gate) = createGate(api)

      val inFlight = async(start = CoroutineStart.UNDISPATCHED) {
        runCatching { gate.requestOnce("prepSheduleTable", mapOf("prepId" to 11)) }
      }
      started.await()

      authRepository.logout()
      release.complete(Unit)

      assertTrue(inFlight.await().exceptionOrNull() is CancellationException)
    }
  }

  @Test
  fun interactiveWaiterPromotesQueuedBackgroundRequestToInteractiveSlot() = runBlocking {
    withTimeout(5_000L) {
      val holderEntered = CompletableDeferred<Unit>()
      val releaseHolder = CompletableDeferred<Unit>()
      val hits = AtomicInteger()
      val clock = FakeNetworkClock(1_700_000_000_000L)
      val policy = NetworkPolicy(maxConcurrentRequests = 2, maxBackgroundRequests = 1)
      val network = NetworkCoordinator(policy = policy, clock = clock, jitter = { 0 })
      val api = testApi(coordinator = network) { request ->
        hits.incrementAndGet()
        request.reply(200, """{"success":true,"promoted":true}""")
      }
      val container = AppContainer(
        policy = policy,
        clock = clock,
        network = network,
        networkStatus = StaticNetworkStatusProvider(),
        api = api,
        containerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
      )
      try {
        container.authRepository.session = studentTestSession("student-promote", "access-promote")
        val holder = async(
          NetworkWork(NetworkPriority.SYNC),
          start = CoroutineStart.UNDISPATCHED,
        ) {
          network.execute(NetworkOperation.PERSONAL_SCHEDULE) {
            holderEntered.complete(Unit)
            releaseHolder.await()
          }
        }
        holderEntered.await()

        val prefetch = async(
          NetworkWork(NetworkPriority.PREFETCH),
          start = CoroutineStart.UNDISPATCHED,
        ) {
          container.requestGate.requestOnce(
            "getGroupSheduleTable",
            mapOf("groupId" to 42, "semesterWeekId" to 7),
          )
        }
        while (network.pending().isEmpty()) {
          yield()
        }
        assertEquals(NetworkPriority.PREFETCH, network.pending().single().priority)

        // Joining with INTERACTIVE must promote the queued background request into the idle slot
        // without waiting for the background holder to release.
        val interactive = async(NetworkWork(NetworkPriority.INTERACTIVE)) {
          container.requestGate.requestOnce(
            "getGroupSheduleTable",
            mapOf("groupId" to 42, "semesterWeekId" to 7),
          )
        }
        val interactiveResult = withTimeout(1_000L) { interactive.await() }
        val prefetchResult = withTimeout(1_000L) { prefetch.await() }
        assertEquals(interactiveResult, prefetchResult)
        assertEquals(1, hits.get())
        assertTrue(holder.isActive)
        releaseHolder.complete(Unit)
        holder.await()
      } finally {
        releaseHolder.complete(Unit)
        container.close()
      }
    }
  }

  private fun createGate(
    api: EiosApi,
    browser: Boolean = false,
    nanoClock: () -> Long = System::nanoTime,
  ): Triple<AuthRepository, SessionAuthorizedClient, ScheduleRequestGate> {
    val manager = EiosSessionManager(api) {}
    val authRepository = AuthRepository(manager)
    val authorizedClient = SessionAuthorizedClient(manager)
    val gate = ScheduleRequestGate(
      authorizedClient = authorizedClient,
      clock = FakeNetworkClock(1_700_000_000_000L),
      browser = browser,
      nanoClock = nanoClock,
    )
    authRepository.addSessionChangeListener(gate::onSessionChanged)
    authRepository.session = studentTestSession("student-1", "access-1", browser = browser)
    return Triple(authRepository, authorizedClient, gate)
  }
}
