package ru.schedulekemsu.app

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.presentation.schedule.PersonalSyncState
import ru.schedulekemsu.app.presentation.schedule.ScheduleDayRequest
import ru.schedulekemsu.app.presentation.schedule.ScheduleDisplay
import ru.schedulekemsu.app.presentation.schedule.ScheduleRefreshSlot
import ru.schedulekemsu.app.presentation.schedule.ScheduleRefreshSlotKey
import ru.schedulekemsu.app.presentation.schedule.ScheduleVisit
import ru.schedulekemsu.app.presentation.schedule.loading.ScheduleLoadState
import ru.schedulekemsu.app.presentation.schedule.loading.readOpeningCache
import ru.schedulekemsu.app.presentation.schedule.operation.ManualScheduleAction
import ru.schedulekemsu.app.presentation.schedule.operation.OwnedJobRegistry
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleOperations
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleTask
import ru.schedulekemsu.app.presentation.schedule.withOpenedSchedule
import ru.schedulekemsu.app.presentation.schedule.withPersonalSyncFinished
import ru.schedulekemsu.app.presentation.schedule.withScheduleRefreshFinished
import ru.schedulekemsu.app.presentation.schedule.withScheduleRefreshSlotStarted

internal class ScheduleOperationLifecycleTest : EiosApiTestSupport() {
    private val schedule = ScheduleKind.GROUP to 41
    private val target = ScheduleDayRequest(schedule, 700)
  private val account = AccountIdentity("student-a", AccountType.STUDENT, sessionGeneration = 1L)

    private fun startedState(slot: ScheduleRefreshSlot = ScheduleRefreshSlot.MANUAL) =
    ScheduleDisplay(hasSession = true).withAccount(account)
            .withScheduleRefreshSlotStarted(schedule, target, slot, userRequested = true)

  private fun registryFor(
    state: () -> ScheduleDisplay,
    update: (ScheduleDisplay) -> Unit,
        slot: ScheduleRefreshSlot = ScheduleRefreshSlot.MANUAL,
        key: Pair<ScheduleKind, Int> = schedule,
    ownerAccount: AccountIdentity? = account,
    currentAccount: () -> AccountIdentity? = { account }
  ): Pair<OwnedJobRegistry<ScheduleRefreshSlotKey>, (Job, Any) -> Unit> {
        val registry = OwnedJobRegistry<ScheduleRefreshSlotKey>()
        val slotKey = ScheduleRefreshSlotKey(key, slot)
        val register: (Job, Any) -> Unit = { job, token ->
            registry.register(slotKey, token, job) {
                val current = state()
                if (ownerAccount?.matchesScheduleAccount(currentAccount()) == true && current.hasSameAccount(ownerAccount)) {
                    update(current.withScheduleRefreshFinished(key, target.copy(key = key), slot))
                }
            }
        }
        return registry to register
    }

    @Test
    fun manualRefreshSuccessReleasesItsLoadingState() = runBlocking {
        var state = startedState()
        val (registry, register) = registryFor({ state }, { state = it })
        val job = launch(start = CoroutineStart.LAZY) { }
        register(job, Any())
        job.start()
        job.join()
        assertTrue(state.manualRefreshes.isEmpty())
        assertFalse(registry.contains(ScheduleRefreshSlotKey(schedule, ScheduleRefreshSlot.MANUAL)))
    }

    @Test
    fun exceptionReleasesManualRefreshState() = runBlocking {
        var state = startedState()
        val (registry, register) = registryFor({ state }, { state = it })
        var failure: Throwable? = null
        val job = launch(start = CoroutineStart.LAZY) { failure = runCatching { error("decode") }.exceptionOrNull() }
        register(job, Any())
        job.start()
        job.join()
        assertEquals("decode", failure?.message)
        assertTrue(state.manualRefreshes.isEmpty())
        assertFalse(registry.contains(ScheduleRefreshSlotKey(schedule, ScheduleRefreshSlot.MANUAL)))
    }

    @Test
    fun cancellationReleasesManualRefreshState() = runBlocking {
        var state = startedState()
        val (registry, register) = registryFor({ state }, { state = it })
        val entered = CompletableDeferred<Unit>()
        val job = launch(start = CoroutineStart.LAZY) { entered.complete(Unit); awaitCancellation() }
        register(job, Any())
        job.start()
        entered.await()
        job.cancelAndJoin()
        assertTrue(state.manualRefreshes.isEmpty())
    }

    @Test
    fun cancellationBeforeLazyBodyStartsStillReleasesState() = runBlocking {
        var state = startedState()
        val (registry, register) = registryFor({ state }, { state = it })
        val bodyStarted = CompletableDeferred<Unit>()
        val job = launch(start = CoroutineStart.LAZY) { bodyStarted.complete(Unit) }
        register(job, Any())
        job.cancelAndJoin()
        assertTrue(bodyStarted.isCompleted.not())
        assertTrue(state.manualRefreshes.isEmpty())
        assertFalse(registry.contains(ScheduleRefreshSlotKey(schedule, ScheduleRefreshSlot.MANUAL)))
    }

    @Test
    fun manualRefreshAndMissingDayHaveIndependentSlots() = runBlocking {
        var state = startedState()
        val registry = OwnedJobRegistry<ScheduleRefreshSlotKey>()
        val manual = ScheduleRefreshSlotKey(schedule, ScheduleRefreshSlot.MANUAL)
        val day = ScheduleRefreshSlotKey(schedule, ScheduleRefreshSlot.DAY)
        val manualJob = launch(start = CoroutineStart.LAZY) { }
        val dayJob = launch(start = CoroutineStart.LAZY) { }
        registry.register(manual, Any(), manualJob) {
            state = state.withScheduleRefreshFinished(schedule, target, ScheduleRefreshSlot.MANUAL)
        }
        state = state.withScheduleRefreshSlotStarted(schedule, target, ScheduleRefreshSlot.DAY, userRequested = false)
        registry.register(day, Any(), dayJob) {
            state = state.withScheduleRefreshFinished(schedule, target, ScheduleRefreshSlot.DAY)
        }
        manualJob.start()
        manualJob.join()
        assertTrue(state.manualRefreshes.isEmpty())
        assertEquals(target, state.dayLoads[schedule])
        dayJob.start()
        dayJob.join()
        assertTrue(state.dayLoads.isEmpty())
    }

    @Test
    fun staleCompletionCannotClearReplacementOwner() = runBlocking {
        var state = startedState()
        val registry = OwnedJobRegistry<ScheduleRefreshSlotKey>()
        val key = ScheduleRefreshSlotKey(schedule, ScheduleRefreshSlot.MANUAL)
        val oldJob = launch(start = CoroutineStart.LAZY) { }
        val newJob = launch(start = CoroutineStart.LAZY) { }
        val oldToken = Any()
        val newToken = Any()
        registry.register(key, oldToken, oldJob) { state = state.withScheduleRefreshFinished(schedule, target, ScheduleRefreshSlot.MANUAL) }
        registry.register(key, newToken, newJob) { state = state.withScheduleRefreshFinished(schedule, target, ScheduleRefreshSlot.MANUAL) }
        oldJob.cancelAndJoin()
        assertTrue(state.manualRefreshes.containsKey(schedule))
        assertTrue(registry.isOwner(key, newToken))
        newJob.start()
        newJob.join()
        assertTrue(state.manualRefreshes.isEmpty())
    }

    @Test
    fun loadingStateForDifferentSchedulesIsIndependent() = runBlocking {
        val other = ScheduleKind.TEACHER to 91
        val otherTarget = ScheduleDayRequest(other, 700)
        var state = startedState().withScheduleRefreshSlotStarted(other, otherTarget, ScheduleRefreshSlot.MANUAL, true)
        val registry = OwnedJobRegistry<ScheduleRefreshSlotKey>()
        val firstKey = ScheduleRefreshSlotKey(schedule, ScheduleRefreshSlot.MANUAL)
        val secondKey = ScheduleRefreshSlotKey(other, ScheduleRefreshSlot.MANUAL)
        val first = launch(start = CoroutineStart.LAZY) { }
        val second = launch(start = CoroutineStart.LAZY) { }
        registry.register(firstKey, Any(), first) {
            state = state.withScheduleRefreshFinished(schedule, target, ScheduleRefreshSlot.MANUAL)
        }
        registry.register(secondKey, Any(), second) {
            state = state.withScheduleRefreshFinished(other, otherTarget, ScheduleRefreshSlot.MANUAL)
        }
        first.start()
        first.join()
        assertEquals(otherTarget, state.manualRefreshes[other])
        second.start()
        second.join()
        assertTrue(state.manualRefreshes.isEmpty())
    }

    @Test
    fun accountSwitchClearsActiveLoadAndCancelsOldOwner() = runBlocking {
        var state = startedState()
        val registry = OwnedJobRegistry<ScheduleRefreshSlotKey>()
        val key = ScheduleRefreshSlotKey(schedule, ScheduleRefreshSlot.MANUAL)
        val job = launch(start = CoroutineStart.LAZY) { awaitCancellation() }
        registry.register(key, Any(), job) { state = state.withScheduleRefreshFinished(schedule, target, ScheduleRefreshSlot.MANUAL) }
        job.start()
    state = state.withAccount(AccountIdentity("student-b", AccountType.STUDENT))
        registry.clear().forEach { it.cancel() }
        assertTrue(state.manualRefreshes.isEmpty())
        assertFalse(state.personalSyncActive)
        assertTrue(registry.keys().isEmpty())
    }

    @Test
    fun oldAccountCompletionCannotChangeNewAccountState() = runBlocking {
    val nextAccount = AccountIdentity("student-b", AccountType.STUDENT)
        var state = startedState()
        val registry = OwnedJobRegistry<ScheduleRefreshSlotKey>()
        val key = ScheduleRefreshSlotKey(schedule, ScheduleRefreshSlot.MANUAL)
        val oldJob = launch(start = CoroutineStart.LAZY) { }
        registry.register(key, Any(), oldJob) {
            if (account.matchesScheduleAccount(nextAccount) && state.hasSameAccount(account)) {
                state = state.withScheduleRefreshFinished(schedule, target, ScheduleRefreshSlot.MANUAL)
            }
        }
        state = state.withAccount(nextAccount).copy(message = "new account")
        oldJob.start()
        oldJob.join()
        assertTrue(state.hasSameAccount(nextAccount))
        assertEquals("new account", state.message)
        assertTrue(state.manualRefreshes.isEmpty())
    }

    @Test
    fun personalSyncCompletionOnlyClearsItsOwner() {
        val oldOwner = Any()
        val newOwner = Any()
    val oldState = ScheduleDisplay(sync = PersonalSyncState(owner = oldOwner))
    val newer = oldState.copy(sync = PersonalSyncState(owner = newOwner))
        assertSame(newer, newer.withPersonalSyncFinished(oldOwner))
        val finished = newer.withPersonalSyncFinished(newOwner)
        assertFalse(finished.personalSyncActive)
    assertNull(finished.sync.owner)
    }

    @Test
    fun longNetworkPauseFailsPromptlyAndReleasesRefreshIndicator() = runBlocking {
        val clock = FakeNetworkClock(1_000_000)
        val saved = mutableMapOf<NetworkTarget, SavedLimit>()
        val store = object : LimitStore {
            override fun load(target: NetworkTarget) = saved[target]
            override fun save(target: NetworkTarget, limit: SavedLimit?) {
                if (limit == null) saved.remove(target) else saved[target] = limit
            }
        }
        val coordinator = NetworkCoordinator(clock = clock, store = store, jitter = { 0 })
        var requests = 0
        val transport = testApi(coordinator = coordinator) {
            requests++
            Response(429, "{}", retryAfter = "900")
        }.SessionTransport()
        assertEquals(429, transport.send("/limit").status)
        assertEquals(900_000L, coordinator.paused()?.remainingMillis)

    val screen = opened()
    val operations = coordinator(screen)
    val loads = ScheduleLoadState(screen, operations)
        val key = ScheduleRefreshSlotKey(schedule, ScheduleRefreshSlot.MANUAL)
        val blocked = async(start = CoroutineStart.LAZY) {
            runCatching { awaitScheduleResult { transport.send("/blocked") } }
        }
        loads.startRefresh(key, target, true, Any(), blocked)
        assertTrue(blocked.await().exceptionOrNull() is NetworkPaused)
        assertEquals(1, requests)
        assertTrue(screen.value.manualRefreshes.isEmpty())
        assertEquals(900_000L, coordinator.paused()?.remainingMillis)
        clock.advanceBy(15.seconds)
        assertEquals(885_000L, coordinator.paused()?.remainingMillis)
    }

    private val manualKey = ScheduleRefreshSlotKey(schedule, ScheduleRefreshSlot.MANUAL)
    private val dayKey = ScheduleRefreshSlotKey(schedule, ScheduleRefreshSlot.DAY)

    private fun opened() = MutableStateFlow(
    ScheduleDisplay(hasSession = true).withAccount(account).withOpenedSchedule(
      null,
      ScheduleVisit(1, 700, Choice(41, "A", ScheduleKind.GROUP)),
    ),
    )

  @Test
  fun onlyForwardStudentRefinementPreservesVisitAndDayWithinGeneration() {
    val unknown = account.copy(role = null)
    val state = opened().value.copy(account = unknown, selectedDay = 700)
    val refined = state.withAccount(account)
    assertFalse(state.hasSameAccount(account))
    assertTrue(state.resolvesStudent(account))
    assertSame(state.scheduleVisit, refined.scheduleVisit)
    assertEquals(700, refined.selectedDay)
    assertFalse(refined.resolvesStudent(unknown))
    assertNull(refined.withAccount(unknown).scheduleVisit)
    assertNull(state.withAccount(account.copy(sessionGeneration = 2L)).scheduleVisit)
    assertNull(state.withAccount(account.copy(role = AccountType.TEACHER)).scheduleVisit)
  }

  @Test
  fun cacheMissStorageFailureAndStaleVisitRemainDistinct() = runBlocking {
    val screen = opened()
    val graph = scheduleRepositoryTestGraph(api = testApi { error("Local only") })
    graph.authRepository.session =
      Session(account.login, "access", "refresh", null, accountType = account.role)
    val cache = graph.cacheStore
    val choice = checkNotNull(screen.value.openedSchedule)
    assertEquals(account.login, cache.capture().account?.login)
    screen.readOpeningCache({ true }) {
      assertNull(cache.readOpenedSchedule(choice, emptyList()))
    }
    assertNull(screen.value.scheduleVisit?.cacheReadWarning)

    val error = java.io.IOException("SyntheticUser_123")
    screen.readOpeningCache({ false }) { throw error }
    assertNull(screen.value.scheduleVisit?.cacheReadWarning)
    screen.readOpeningCache({ true }) { throw error }
    assertEquals(NetworkFailureKind.IO, error.cacheReadFailure(false).category)
    assertEquals(
      "Не удалось прочитать сохранённое расписание.",
      screen.value.scheduleVisit?.cacheReadWarning,
    )
    assertTrue(screen.value.needsEnsureForDay(700))
    val onlineWaiting = screen.value.copy(
      offline = false,
      authorization = EiosAuthState(phase = EiosAuthPhase.PASSWORD_REQUIRED),
    )
    assertEquals(
      "Не удалось прочитать сохранённое расписание.",
      ru.schedulekemsu.app.presentation.schedule.ScheduleDayUiState(onlineWaiting, 700)
        .missingMessage,
    )
  }

    @Test fun openingDeadlineReleasesOwnerWhileCancellationStaysSilent() = runBlocking {
        val timer = DeadlineDispatcher(coroutineContext)
        val screen = opened()
    val operations = ScheduleLoadState(screen, coordinator(screen))
        suspend fun start(): Job {
            val entered = CompletableDeferred<Unit>()
            val job = launch(timer, start = CoroutineStart.LAZY) {
        screen.readOpeningCache({ true }) {
                    entered.complete(Unit)
                    awaitCancellation()
                }
            }
            operations.startOpening(schedule, Any(), job)
            entered.await()
            return job
        }
        start().cancelAndJoin()
        assertNull(screen.value.scheduleVisit?.cacheReadWarning)
        val read = start()
        timer.advanceBy(60_000)
        read.join()
        assertTrue(screen.value.openingSchedules.isEmpty())
        assertEquals("Истекло время чтения сохранённого расписания.", screen.value.scheduleVisit?.cacheReadWarning)
    assertTrue(screen.value.needsEnsureForDay(700))
    }

    @Test
    fun productionSlotsSurviveDateChangeAndReleaseIndependently() = runBlocking {
        val screen = opened()
    val operations = coordinator(screen)
    val loads = ScheduleLoadState(screen, operations)
        val owner = Any()
        val manual = launch(start = CoroutineStart.LAZY) { awaitCancellation() }
        val day = launch(start = CoroutineStart.LAZY) { }
        loads.startRefresh(manualKey, target, true, owner, manual)
    val origin = checkNotNull(loads.destination())
    assertTrue(operations.owns(loads.owner, ScheduleTask.MANUAL, owner, origin))
    screen.value = screen.value.withScheduleVisitDay(1, 707)
        loads.startRefresh(dayKey, target.copy(weekStart = 707), false, Any(), day)
        assertEquals(707, screen.value.dayLoads[schedule]?.weekStart)
        day.join()
        assertTrue(screen.value.dayLoads.isEmpty())
    assertTrue(manual.isActive)
    val changed = loads.destination()?.copy(account = account.copy())
    assertFalse(operations.owns(loads.owner, ScheduleTask.MANUAL, owner, changed))
        assertEquals(target, screen.value.manualRefreshes[schedule])
        manual.cancelAndJoin()
        assertTrue(screen.value.manualRefreshes.isEmpty())
    }

    @Test
    fun switchingAwayAndBackRejectsOldVisitAndKeepsNewOpening() = runBlocking {
        val screen = opened()
    val operations = coordinator(screen)
    val loads = ScheduleLoadState(screen, operations)
        val first = launch(start = CoroutineStart.LAZY) { awaitCancellation() }
        val refresh = launch(start = CoroutineStart.LAZY) { awaitCancellation() }
        val owner = Any()
        loads.startOpening(schedule, Any(), first)
        loads.startRefresh(manualKey, target, true, owner, refresh)
        yield()
        loads.cancelVisible()
        assertTrue(first.isCancelled && refresh.isCancelled)
        assertTrue(screen.value.manualRefreshes.isEmpty() && screen.value.openingSchedules.isEmpty())
        screen.value = screen.value.withOpenedSchedule(
      null,
      ScheduleVisit(2, 700, Choice(91, "B", ScheduleKind.TEACHER)),
        )
    assertFalse(operations.owns(loads.owner, ScheduleTask.MANUAL, owner, loads.destination()))
        screen.value = screen.value.withOpenedSchedule(
      null,
      ScheduleVisit(3, 700, Choice(41, "A", ScheduleKind.GROUP)),
        )
        val next = launch(start = CoroutineStart.LAZY) { awaitCancellation() }
        loads.startOpening(schedule, Any(), next)
        first.join()
        refresh.join()
        assertEquals(setOf(schedule), screen.value.openingSchedules)
        next.cancelAndJoin()
        assertTrue(screen.value.openingSchedules.isEmpty())
    }

    @Test
    fun sameTargetReplacementAndAccountResetRejectLateCompletions() = runBlocking {
        val screen = opened()
    val operations = coordinator(screen)
    val loads = ScheduleLoadState(screen, operations)
        val old = launch(start = CoroutineStart.LAZY) { awaitCancellation() }
        val oldSync = launch(start = CoroutineStart.LAZY) { awaitCancellation() }
        val oldToken = Any()
        loads.startRefresh(manualKey, target, true, oldToken, old)
        loads.startSync(Any(), oldSync)
        yield()
    assertSame(screen.value, screen.value.withAccount(account.copy()))
    screen.value = screen.value.withScheduleVisitDay(1, 701)
        val replacement = launch(start = CoroutineStart.LAZY) { awaitCancellation() }
        val token = Any()
        loads.startRefresh(manualKey, target, true, token, replacement)
        old.join()
        assertTrue(old.isCancelled)
    assertFalse(operations.syncCanPublish(schedule))
    assertTrue(operations.syncCanPublish(ScheduleKind.TEACHER to 91))
    assertFalse(operations.owns(loads.owner, ScheduleTask.MANUAL, oldToken, loads.destination()))
    assertTrue(operations.owns(loads.owner, ScheduleTask.MANUAL, token, loads.destination()))
    val relogin = account.copy(sessionGeneration = account.sessionGeneration + 1)
    val destination = checkNotNull(loads.destination())
    val sameLogin = destination.copy(account = relogin)
    assertFalse(operations.owns(loads.owner, ScheduleTask.MANUAL, token, sameLogin))
    val cleared = screen.value.withAccount(relogin)
    assertNull(cleared.scheduleVisit)
    assertTrue(cleared.manualRefreshes.isEmpty())
    val next = AccountIdentity("student-b", AccountType.STUDENT)
    val switched = destination.copy(account = next)
    assertFalse(operations.owns(loads.owner, ScheduleTask.MANUAL, token, switched))
    loads.cancelAll()
    assertFalse(screen.value.personalSyncActive)
    assertTrue(operations.syncCanPublish(schedule))
    assertTrue(screen.value.manualRefreshes.isEmpty())
        screen.value = screen.value.withAccount(next).withOpenedSchedule(
      null,
      ScheduleVisit(4, 700, Choice(41, "A", ScheduleKind.GROUP)),
        )
    operations.admit(next)
        val newSync = launch(start = CoroutineStart.LAZY) { awaitCancellation() }
        val newManual = launch(start = CoroutineStart.LAZY) { awaitCancellation() }
        val newOwner = Any()
        loads.startSync(newOwner, newSync)
        loads.startRefresh(manualKey, target, true, Any(), newManual)
        oldSync.join()
        replacement.join()
        assertTrue(oldSync.isCancelled && replacement.isCancelled)
    assertSame(newOwner, screen.value.sync.owner)
        assertEquals(target, screen.value.manualRefreshes[schedule])
        newSync.cancelAndJoin()
        newManual.cancelAndJoin()
        assertFalse(screen.value.personalSyncActive)
        assertTrue(screen.value.manualRefreshes.isEmpty())
    }

    @Test
    fun alreadyCancelledJobAndExpiredDeadlineReleaseProductionOwners() = runBlocking {
        val screen = opened()
    val operations = coordinator(screen)
    val loads = ScheduleLoadState(screen, operations)
        val cancelled = launch(start = CoroutineStart.LAZY) { fail("unexpected start") }
        cancelled.cancelAndJoin()
        loads.startOpening(schedule, Any(), cancelled)
        loads.startSync(Any(), cancelled)
        loads.startRefresh(manualKey, target, true, Any(), cancelled)
        assertTrue(screen.value.openingSchedules.isEmpty() && screen.value.manualRefreshes.isEmpty())
        assertFalse(screen.value.personalSyncActive)
        supervisorScope {
            val expired = async(start = CoroutineStart.LAZY) {
                awaitScheduleResult<Unit>(0L) { error("expired operation must not start") }
            }
            loads.startRefresh(dayKey, target, false, Any(), expired)
            assertTrue(runCatching { expired.await() }.exceptionOrNull() is EiosTransientFailure)
            assertTrue(screen.value.dayLoads.isEmpty())
        }
    }

  private fun coordinator(screen: MutableStateFlow<ScheduleDisplay>): ScheduleOperations =
    ScheduleOperations(OwnedJobRegistry(), { screen.value.account }, { 0L }).also {
      it.admit(checkNotNull(screen.value.account))
    }

  @Test
  fun finishedManualStillBlocksSyncAndCancelledOwnerCannotClearReplacement() = runBlocking {
    val screen = opened()
    val operations = coordinator(screen)
    val loads = ScheduleLoadState(screen, operations)
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val background = launch(start = CoroutineStart.LAZY) { awaitCancellation() }
    loads.startSync(Any(), background)
    val old = launch(start = CoroutineStart.LAZY) {
      try {
        entered.complete(Unit)
        awaitCancellation()
      } finally {
        withContext(NonCancellable) { release.await() }
      }
    }
    loads.startRefresh(manualKey, target, true, Any(), old)
    entered.await()
    val duplicate = launch(start = CoroutineStart.LAZY) { fail("Duplicate request") }
    loads.startRefresh(manualKey, target, true, Any(), duplicate)
    assertTrue(duplicate.isCancelled)
    assertTrue(old.isActive)
    val replacement = launch(start = CoroutineStart.LAZY) { awaitCancellation() }
    val newer = target.copy(weekStart = 707)
    loads.startRefresh(manualKey, newer, true, Any(), replacement)
    assertTrue(old.isCancelled)
    release.complete(Unit)
    old.join()
    assertEquals(newer, screen.value.manualRefreshes[schedule])
    replacement.cancelAndJoin()
    assertFalse(operations.syncCanPublish(schedule))
    background.cancelAndJoin()
    assertTrue(operations.syncCanPublish(schedule))
  }

  @Test
  fun recoveryActionIsConsumedOnceByItsDestinationAndRevokedWithAdmission() {
    val screen = opened()
    val operations = coordinator(screen)
    val loads = ScheduleLoadState(screen, operations)
    val origin = checkNotNull(loads.destination())
    val action = ManualScheduleAction(origin, ScheduleRefreshSlot.MANUAL, 700)
    assertTrue(operations.defer(action.copy(slot = ScheduleRefreshSlot.DAY)))
    assertTrue(operations.defer(action))
    assertNull(operations.take(origin.copy(owner = Any())))
    assertEquals(action, operations.take(origin))
    assertNull(operations.take(origin))
    assertTrue(operations.defer(action))
    assertNull(operations.take(origin.copy(day = 701)))
    assertTrue(operations.defer(action))
    loads.cancelVisible()
    assertNull(operations.take(origin))
    assertTrue(operations.defer(action))
    operations.discard(loads.owner)
    assertNull(operations.take(origin))
    assertTrue(operations.defer(action))
    loads.cancelAll(revoke = true)
    assertFalse(operations.defer(action))
    operations.admit(account)
    assertNull(operations.take(origin))
    assertTrue(operations.defer(action))
    screen.value = screen.value.withAccount(account.copy(sessionGeneration = 2))
    assertNull(operations.take(origin))
    assertFalse(operations.defer(action))
  }

  @Test
  fun cacheEpochAndOwnerRevocationRejectLatePublication() = runBlocking {
    val screen = opened()
    var epoch: Long? = 0L
    val operations = ScheduleOperations(OwnedJobRegistry(), { screen.value.account }, { epoch })
    val loads = ScheduleLoadState(screen, operations)
    val token = Any()
    val job = launch(start = CoroutineStart.LAZY) { awaitCancellation() }
    operations.admit(account)
    loads.startRefresh(manualKey, target, true, token, job)
    val origin = checkNotNull(loads.destination())
    assertTrue(operations.owns(loads.owner, ScheduleTask.MANUAL, token, origin))
    val otherVisit = origin.copy(visitId = 2)
    assertFalse(operations.owns(loads.owner, ScheduleTask.MANUAL, token, otherVisit))
    epoch = null
    assertFalse(operations.owns(loads.owner, ScheduleTask.MANUAL, token, origin))
    epoch = 1L
    assertFalse(operations.owns(loads.owner, ScheduleTask.MANUAL, token, origin))
    loads.cancelAll(revoke = true)
    assertTrue(job.isCancelled)
    assertTrue(screen.value.manualRefreshes.isEmpty())
    val denied = launch(start = CoroutineStart.LAZY) { fail("Admission was revoked") }
    loads.startRefresh(manualKey, target, true, Any(), denied)
    assertTrue(denied.isCancelled)
    assertTrue(screen.value.manualRefreshes.isEmpty())
  }
}
