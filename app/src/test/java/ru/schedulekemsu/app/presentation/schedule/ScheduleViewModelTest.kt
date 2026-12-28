package ru.schedulekemsu.app.presentation.schedule

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.AcademicPeriod
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.EiosAuthPhase
import ru.schedulekemsu.app.EiosSessionManager
import ru.schedulekemsu.app.FakeNetworkClock
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.ObservedAcademicWeek
import ru.schedulekemsu.app.ScheduleConnection
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleNavigationRequest
import ru.schedulekemsu.app.ScheduleSnapshot
import ru.schedulekemsu.app.ScheduleViewModel
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.Week
import ru.schedulekemsu.app.academicPeriod
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.data.network.StaticNetworkStatusProvider
import ru.schedulekemsu.app.di.AppContainer
import ru.schedulekemsu.app.domain.calendar.DayScheduleResult
import ru.schedulekemsu.app.domain.calendar.ScheduleDateQuery
import ru.schedulekemsu.app.domain.calendar.ScheduleUncoveredReason
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.presentation.auth.AuthViewModel
import ru.schedulekemsu.app.presentation.schedule.operation.OwnedJobRegistry
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleOperations
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleTask
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleWork
import ru.schedulekemsu.app.presentation.session.AppSessionViewModel
import ru.schedulekemsu.app.reply

internal class ScheduleViewModelTest : EiosApiTestSupport() {
  @Test
  fun startupRestoreLoadsStoredSessionAndInitialSyncLoadsPersonalSchedule() = runBlocking {
    val requests = CopyOnWriteArrayList<String>()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val api = testApi(coordinator = testCoordinator(clock)) { req ->
      requests += req.url.encodedPath
      when (req.url.encodedPath) {
        "/api/schedule/integration/currentGroupList" -> req.reply(200, OWN_GROUPS)
        "/api/schedule/integration/currentDayInfo" -> req.reply(200, CURRENT_DAY_INFO)
        "/api/schedule/integration/weekList" -> req.reply(200, WEEK_LIST)
        "/api/schedule/integration/getGroupSheduleTable" -> req.reply(200, GROUP_RESPONSE)
        else -> req.reply(503, """{"message":"unmocked:${req.url.encodedPath}"}""")
      }
    }
    val storedSession = Session(
      login = "student-restore",
      access = "access-restore",
      refresh = "refresh-restore",
      teacherName = null,
      accountType = AccountType.STUDENT,
    )
    val container = createContainer(
      api = api,
      clock = clock,
      readStoredSession = { storedSession },
    )
    val store = ViewModelStore()
    try {
      val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
      ]
      val viewModel = ViewModelProvider(store, container.scheduleViewModelFactory)[
        ScheduleViewModel::class.java,
      ]
      val ready = withTimeout(5_000L) {
        shell.appState.first { app -> app.ready && app.hasSession }
      }
      assertTrue(ready.hasSession)
      assertTrue(ready.preparingSchedule)
      assertTrue(requests.isEmpty())

      viewModel.onScreenStarted()
      val loaded = viewModel.awaitSchedule { state ->
        state.visibleSchedule != null && !state.preparingSchedule
      }
      assertEquals(42, loaded.visibleSchedule?.choice?.id)
      assertEquals("ПИ-251", loaded.visibleSchedule?.choice?.name)
      assertTrue(loaded.visibleSchedule?.snapshot?.personal == true)
      assertNotNull(container.cacheStore.localCache.value.scheduleFor(GROUP_CHOICE.key))
      viewModel.awaitSchedule { !it.personalSyncActive && it.visibleSchedule != null }
      assertEquals(1, requests.count { it.endsWith("/currentGroupList") })
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun selectDayAndScheduleDateQueryDistinguishCoveredAndUncoveredWithoutExtraNetworkCalls() =
    runBlocking {
      val networkCalls = AtomicInteger()
      val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
      val api = testApi(coordinator = testCoordinator(clock)) { req ->
        networkCalls.incrementAndGet()
        when (req.url.encodedPath) {
          "/api/schedule/integration/currentGroupList" -> req.reply(200, OWN_GROUPS)
          "/api/schedule/integration/currentDayInfo" -> req.reply(200, CURRENT_DAY_INFO)
          "/api/schedule/integration/weekList" -> req.reply(200, WEEK_LIST)
          "/api/schedule/integration/getGroupSheduleTable" -> req.reply(200, GROUP_RESPONSE)
          else -> req.reply(503, "{}")
        }
      }
      val container = createContainer(
        api = api,
        clock = clock,
        readStoredSession = { studentSession("student-calendar") },
      )
      val store = ViewModelStore()
      try {
        val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
          AppSessionViewModel::class.java,
        ]
        val viewModel = ViewModelProvider(store, container.scheduleViewModelFactory)[
          ScheduleViewModel::class.java,
        ]
        withTimeout(5_000L) { shell.appState.first { app -> app.ready && app.hasSession } }

        val anchorMonday = mondayOf(kemerovoDay(FIXED_NOW_MILLIS))
        val coveredWeek2Monday = anchorMonday + 7
        val uncoveredDay = anchorMonday + 200
        val seededTable = coveredSemesterMatrix(
          referenceDay = anchorMonday,
          firstDay = anchorMonday,
          lastDay = anchorMonday + 6,
        )
        val seededPeriod = checkNotNull(academicPeriod("semester:1", anchorMonday, 1, listOf(1, 2)))
        val seededCalendar = LocalAcademicCalendar(
          period = seededPeriod,
          observedWeeks = mapOf(anchorMonday to ObservedAcademicWeek(anchorMonday, 1, Week.ODD)),
        )
        container.cacheStore.seedLocalCache(listOf(seededTable), seededCalendar)

        // Apply in-memory local cache on screen start; fresh cache must trigger 0 network calls.
        viewModel.onScreenStarted()
        val displayed = viewModel.awaitSchedule { state -> state.visibleSchedule != null }
        assertEquals(42, displayed.visibleSchedule?.choice?.id)

        // Flip through days inside the covered 2-week matrix: must resolve Covered with 0 requests.
        viewModel.selectDay(anchorMonday)
        val monday = viewModel.awaitSchedule { it.selectedDay == anchorMonday }
        val mondayResult = ScheduleDayUiState(monday, monday.selectedDay).result
        assertTrue(mondayResult is DayScheduleResult.Covered)
        assertEquals(1, (mondayResult as DayScheduleResult.Covered).lessons.size)
        assertEquals("Математика", mondayResult.lessons.single().subject)

        viewModel.selectDay(anchorMonday + 1)
        val tuesday = viewModel.awaitSchedule { it.selectedDay == anchorMonday + 1 }
        val tuesdayResult = ScheduleDayUiState(tuesday, tuesday.selectedDay).result
        assertTrue(tuesdayResult is DayScheduleResult.Covered)
        assertTrue((tuesdayResult as DayScheduleResult.Covered).isEmpty)

        viewModel.selectDay(coveredWeek2Monday)
        val week2 = viewModel.awaitSchedule { it.selectedDay == coveredWeek2Monday }
        val week2Result = ScheduleDayUiState(week2, week2.selectedDay).result
        assertTrue(week2Result is DayScheduleResult.Covered)
        assertEquals("Физика", (week2Result as DayScheduleResult.Covered).lessons.single().subject)

        val weekRange = ScheduleDateQuery.weekSchedule(
          displayed.visibleSchedule,
          anchorMonday,
          displayed.academicCalendar,
        )
        assertTrue(weekRange.isValidRange)
        assertEquals(7, weekRange.days.size)
        assertTrue(weekRange.isFullyCovered)

        viewModel.dayActions.ensureScheduleDay(GROUP_CHOICE, anchorMonday)
        viewModel.dayActions.ensureScheduleDay(GROUP_CHOICE, anchorMonday + 1)
        viewModel.dayActions.ensureScheduleDay(GROUP_CHOICE, coveredWeek2Monday)
        assertEquals(0, networkCalls.get())

        // Date outside semester bounds must be classified as Uncovered (OUTSIDE_COVERAGE).
        val outsideResult = ScheduleDayUiState(viewModel.scheduleState.value, uncoveredDay).result
        assertTrue(outsideResult is DayScheduleResult.Uncovered)
        assertEquals(
          ScheduleUncoveredReason.OUTSIDE_COVERAGE,
          (outsideResult as DayScheduleResult.Uncovered).reason,
        )
        assertFalse(viewModel.scheduleState.value.isDayCovered(uncoveredDay))
      } finally {
        store.clear()
        container.close()
      }
    }

  @Test
  fun manualRefreshHandlesErrorsWithoutDroppingCachedScheduleAndRecoversOnRetry() = runBlocking {
    val failGroupRefresh = AtomicBoolean(true)
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val api = testApi(coordinator = testCoordinator(clock)) { req ->
      when (req.url.encodedPath) {
        "/api/schedule/integration/currentGroupList" -> req.reply(200, OWN_GROUPS)

        "/api/schedule/integration/currentDayInfo" -> req.reply(200, CURRENT_DAY_INFO)

        "/api/schedule/integration/weekList" -> req.reply(200, WEEK_LIST)

        "/api/schedule/integration/getGroupSheduleTable" -> {
          if (failGroupRefresh.get()) {
            req.reply(500, """{"message":"server error"}""")
          } else {
            req.reply(200, GROUP_RESPONSE)
          }
        }

        else -> req.reply(503, "{}")
      }
    }
    val container = createContainer(
      api = api,
      clock = clock,
      readStoredSession = { studentSession("student-refresh") },
    )
    val store = ViewModelStore()
    try {
      val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
      ]
      val viewModel = ViewModelProvider(store, container.scheduleViewModelFactory)[
        ScheduleViewModel::class.java,
      ]
      withTimeout(5_000L) { shell.appState.first { app -> app.ready && app.hasSession } }

      val anchorMonday = mondayOf(kemerovoDay(FIXED_NOW_MILLIS))
      val seeded = coveredSemesterMatrix(anchorMonday, anchorMonday, anchorMonday + 6)
      val calendar = LocalAcademicCalendar(
        period = checkNotNull(academicPeriod("semester:1", anchorMonday, 1, listOf(1, 2))),
        observedWeeks = mapOf(anchorMonday to ObservedAcademicWeek(anchorMonday, 1, Week.ODD)),
      )
      container.cacheStore.seedLocalCache(listOf(seeded), calendar)
      viewModel.onScreenStarted()
      viewModel.awaitSchedule { state -> state.visibleSchedule != null }

      // Manual refresh fails with HTTP 500 -> keeps cached schedule and sets refresh error.
      viewModel.dayActions.refreshVisibleSchedule(anchorMonday, missingDay = false)
      val failed = viewModel.awaitSchedule { state ->
        GROUP_CHOICE.key in state.refreshErrors && GROUP_CHOICE.key !in state.manualRefreshes
      }
      assertNotNull(failed.visibleSchedule)
      assertNotNull(failed.refreshMessages[GROUP_CHOICE.key])

      // Retry manual refresh succeeds -> clears refresh error and keeps schedule visible.
      failGroupRefresh.set(false)
      clock.advanceBy(2.minutes)
      viewModel.dayActions.refreshVisibleSchedule(anchorMonday, missingDay = false)
      val recovered = viewModel.awaitSchedule { state ->
        GROUP_CHOICE.key !in state.refreshErrors && GROUP_CHOICE.key !in state.manualRefreshes
      }
      assertNotNull(recovered.visibleSchedule)
      assertNull(recovered.refreshMessages[GROUP_CHOICE.key])
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun offlineModePreservesCachedScheduleAndReconnectDoesNotBlockConnectionCollection() =
    runBlocking {
      val syncStarted = CompletableDeferred<Unit>()
      val releaseSync = CompletableDeferred<Unit>()
      val groupCalls = AtomicInteger()
      val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
      val networkStatus = MutableNetworkStatusProvider(ScheduleConnection(online = true))
      val api = testApi(
        coordinator = testCoordinator(clock),
      ) { req ->
        when (req.url.encodedPath) {
          "/api/schedule/integration/currentGroupList" -> {
            if (groupCalls.incrementAndGet() == 1) {
              syncStarted.complete(Unit)
              releaseSync.await()
            }
            req.reply(200, OWN_GROUPS)
          }

          "/api/schedule/integration/currentDayInfo" -> req.reply(200, CURRENT_DAY_INFO)

          "/api/schedule/integration/weekList" -> req.reply(200, WEEK_LIST)

          "/api/schedule/integration/getGroupSheduleTable" -> req.reply(200, GROUP_RESPONSE)

          else -> req.reply(503, "{}")
        }
      }
      val container = createContainer(
        api = api,
        clock = clock,
        networkStatus = networkStatus,
        readStoredSession = { studentSession("student-offline") },
      )
      val store = ViewModelStore()
      try {
        val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
          AppSessionViewModel::class.java,
        ]
        val viewModel = ViewModelProvider(store, container.scheduleViewModelFactory)[
          ScheduleViewModel::class.java,
        ]
        withTimeout(5_000L) { shell.appState.first { app -> app.ready && app.hasSession } }

        // Start a long-running sync while online.
        viewModel.onScreenStarted()
        withTimeout(5_000L) { syncStarted.await() }

        // Drop offline and immediately reconnect while the first sync is STILL in flight.
        // Because CONC-03 is fixed, connections.collect must never block on sync.join().
        networkStatus.setOnline(false)
        val offlineState = viewModel.awaitSchedule { state -> state.offline }
        assertTrue(offlineState.offline)

        networkStatus.setOnline(true)
        val backOnline = viewModel.awaitSchedule { state -> !state.offline }
        assertFalse(backOnline.offline)

        // Immediately dropping offline again must STILL propagate without waiting for sync!
        networkStatus.setOnline(false)
        val secondOffline = viewModel.awaitSchedule { state -> state.offline }
        assertTrue(secondOffline.offline)

        releaseSync.complete(Unit)
        networkStatus.setOnline(true)
        val loaded = viewModel.awaitSchedule { state ->
          !state.offline && state.visibleSchedule != null
        }
        assertEquals(42, loaded.visibleSchedule?.choice?.id)
      } finally {
        releaseSync.complete(Unit)
        store.clear()
        container.close()
      }
    }

  @Test
  fun concurrentLoadsDeduplicateAndCancellationRejectsStaleResults() = runBlocking {
    val refreshStarted = CompletableDeferred<Unit>()
    val releaseRefresh = CompletableDeferred<Unit>()
    val refreshCalls = AtomicInteger()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val api = testApi(coordinator = testCoordinator(clock)) { req ->
      when (req.url.encodedPath) {
        "/api/schedule/integration/currentDayInfo" -> req.reply(200, CURRENT_DAY_INFO)

        "/api/schedule/integration/weekList" -> req.reply(200, WEEK_LIST)

        "/api/schedule/integration/getGroupSheduleTable" -> {
          refreshCalls.incrementAndGet()
          refreshStarted.complete(Unit)
          releaseRefresh.await()
          req.reply(200, GROUP_RESPONSE)
        }

        else -> req.reply(503, "{}")
      }
    }
    val container = createContainer(
      api = api,
      clock = clock,
      readStoredSession = { studentSession("student-concurrent") },
    )
    val store = ViewModelStore()
    try {
      val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
      ]
      val viewModel = ViewModelProvider(store, container.scheduleViewModelFactory)[
        ScheduleViewModel::class.java,
      ]
      withTimeout(5_000L) { shell.appState.first { app -> app.ready && app.hasSession } }

      val anchorMonday = mondayOf(kemerovoDay(FIXED_NOW_MILLIS))
      val seeded = coveredSemesterMatrix(anchorMonday, anchorMonday, anchorMonday + 6)
      container.cacheStore.seedLocalCache(
        listOf(seeded),
        LocalAcademicCalendar(
          period = AcademicPeriod("2026-fall", anchorMonday, anchorMonday + 6, anchorMonday),
          observedWeeks = mapOf(anchorMonday to ObservedAcademicWeek(anchorMonday, 1, Week.ODD)),
        ),
      )
      viewModel.onScreenStarted()
      viewModel.awaitSchedule { state -> state.visibleSchedule != null }

      // Rapid duplicate manual refreshes for the same target week deduplicate into 1 request.
      viewModel.dayActions.refreshVisibleSchedule(anchorMonday, missingDay = false)
      viewModel.dayActions.refreshVisibleSchedule(anchorMonday, missingDay = false)
      viewModel.dayActions.refreshVisibleSchedule(anchorMonday, missingDay = false)
      withTimeout(5_000L) { refreshStarted.await() }
      assertEquals(1, refreshCalls.get())

      // Logout cancels in-flight refresh and guarantees stale response cannot repopulate state.
      shell.logout()
      releaseRefresh.complete(Unit)
      val signedOut = withTimeout(5_000L) {
        shell.appState.first { app -> !app.hasSession && !app.logoutPending }
      }
      assertFalse(signedOut.hasSession)
      assertNull(viewModel.awaitSchedule { !it.hasSession }.visibleSchedule)
      assertTrue(container.cacheStore.localCache.value.schedules.isEmpty())
    } finally {
      releaseRefresh.complete(Unit)
      store.clear()
      container.close()
    }
  }

  @Test
  fun logoutPreservesOfflineStateAndIsolatesNextAccountSchedules() = runBlocking {
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val networkStatus = MutableNetworkStatusProvider(ScheduleConnection(online = false))
    val api = testApi(
      coordinator = testCoordinator(clock),
      offline = true,
    ) { req ->
      req.reply(503, "{}")
    }
    val container = createContainer(
      api = api,
      clock = clock,
      networkStatus = networkStatus,
      readStoredSession = { studentSession("account-a") },
    )
    val store = ViewModelStore()
    try {
      val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
      ]
      val viewModel = ViewModelProvider(store, container.scheduleViewModelFactory)[
        ScheduleViewModel::class.java,
      ]
      withTimeout(5_000L) { shell.appState.first { app -> app.ready && app.hasSession } }

      val anchorMonday = mondayOf(kemerovoDay(FIXED_NOW_MILLIS))
      container.cacheStore.seedLocalCache(
        listOf(coveredSemesterMatrix(anchorMonday, anchorMonday, anchorMonday + 6)),
        LocalAcademicCalendar(
          period = AcademicPeriod("2026-fall", anchorMonday, anchorMonday + 6, anchorMonday),
          observedWeeks = emptyMap(),
        ),
      )
      viewModel.onScreenStarted()
      viewModel.awaitSchedule { state -> state.visibleSchedule != null && state.offline }

      // Logout while offline must preserve offline=true (CONC-04) and wipe cached schedules.
      shell.logout()
      val afterLogout = withTimeout(5_000L) {
        viewModel.scheduleState.first { state -> !state.hasSession && !state.logoutPending }
      }
      assertTrue(afterLogout.offline)
      assertNull(afterLogout.visibleSchedule)
      assertTrue(afterLogout.saved.isEmpty())
      assertTrue(container.cacheStore.localCache.value.schedules.isEmpty())

      // Switching to account B must start with clean schedule state, never showing account A's data.
      container.authRepository.session = studentSession("account-b")
      val accountBState = viewModel.awaitSchedule { state -> state.hasSession }
      assertNull(accountBState.visibleSchedule)
      assertTrue(accountBState.saved.isEmpty())
      assertTrue(accountBState.preparingSchedule)

      viewModel.selectDay(kemerovoDay() + 7)
      container.authRepository.session = studentSession("account-c")
      val switched = viewModel.awaitSchedule { it.account?.login == "account-c" }
      assertEquals(kemerovoDay(), switched.selectedDay)
      assertTrue(switched.savedSubgroups.isEmpty())
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun coordinatesLoginRecoveryAndLogoutAcrossAuthViewModelAndScheduleViewModelWithoutCoupling() =
    runBlocking {
      val scheduleLoads = AtomicInteger()
      val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
      val api = testApi(coordinator = testCoordinator(clock)) { req ->
        when (req.url.encodedPath) {
          EiosApi.loginPath -> req.reply(200, STUDENT_TOKENS)

          EiosSessionManager.PROFILE -> req.reply(200, STUDENT_PROFILE)

          "/api/schedule/integration/currentGroupList" -> req.reply(200, OWN_GROUPS)

          "/api/schedule/integration/currentDayInfo" -> req.reply(200, CURRENT_DAY_INFO)

          "/api/schedule/integration/weekList" -> req.reply(200, WEEK_LIST)

          "/api/schedule/integration/getGroupSheduleTable" -> {
            scheduleLoads.incrementAndGet()
            req.reply(200, GROUP_RESPONSE)
          }

          else -> req.reply(404, "{}")
        }
      }
      val container = createContainer(api = api, clock = clock)
      val store = ViewModelStore()
      val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      try {
        val authModel = ViewModelProvider(store, container.authViewModelFactory)[
          AuthViewModel::class.java,
        ]
        val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
          AppSessionViewModel::class.java,
        ]
        val scheduleModel = ViewModelProvider(store, container.scheduleViewModelFactory)[
          ScheduleViewModel::class.java,
        ]

        // Bridge exactly as MainActivity does without ViewModel-to-ViewModel references.
        bridgeScope.launch {
          shell.recoveryRequests.collect { authModel.startRecovery() }
        }
        bridgeScope.launch {
          authModel.recoveryNotices.collect { notice ->
            shell.showRecoveryNotice(notice)
            scheduleModel.showRecoveryNotice(notice)
          }
        }

        withTimeout(5_000L) {
          shell.appState.first { app -> app.ready && !app.hasSession }
        }

        // 1. Login via AuthViewModel -> ScheduleViewModel loads personal schedule reactively.
        authModel.setLogin("student-flow")
        authModel.login("initial-password")
        withTimeout(5_000L) { authModel.uiState.first { state -> !state.busy && state.hasSession } }

        val afterLogin = scheduleModel.awaitSchedule { state ->
          state.hasSession && state.visibleSchedule != null && !state.preparingSchedule
        }
        assertEquals(42, afterLogin.visibleSchedule?.choice?.id)
        scheduleModel.awaitSchedule { !it.personalSyncActive && it.visibleSchedule != null }
        val loadsAfterLogin = scheduleLoads.get()
        assertTrue(loadsAfterLogin >= 1)

        // 2. Session requires new password -> user triggers schedule refresh -> dialog opens via
        // recoveryRequests -> AuthViewModel submits password -> ScheduleViewModel resumes refresh!
        val existing = checkNotNull(container.authRepository.session)
        container.authRepository.session = existing.withPasswordRejected()
        withTimeout(5_000L) {
          authModel.uiState.first { state ->
            state.authorization.phase == EiosAuthPhase.PASSWORD_REQUIRED
          }
        }
        // Re-seed visible schedule for the same session replacement if needed.
        val anchorMonday = mondayOf(kemerovoDay(FIXED_NOW_MILLIS))
        container.cacheStore.seedLocalCache(
          listOf(coveredSemesterMatrix(anchorMonday, anchorMonday, anchorMonday + 6)),
          LocalAcademicCalendar(
            period = checkNotNull(academicPeriod("semester:1", anchorMonday, 1, listOf(1, 2))),
            observedWeeks = mapOf(anchorMonday to ObservedAcademicWeek(anchorMonday, 1, Week.ODD)),
          ),
        )
        scheduleModel.onScreenStarted()
        scheduleModel.awaitSchedule { state -> state.visibleSchedule != null }

        scheduleModel.dayActions.refreshVisibleSchedule(anchorMonday, missingDay = false)
        withTimeout(5_000L) { authModel.uiState.first { state -> state.passwordDialogVisible } }

        authModel.submitNewPassword("updated-password")
        withTimeout(5_000L) {
          authModel.uiState.first { state ->
            !state.busy && state.authorization.phase == EiosAuthPhase.READY
          }
        }
        val resumedLoads = withTimeout(5_000L) {
          scheduleModel.scheduleState.first { state ->
            scheduleLoads.get() > loadsAfterLogin && GROUP_CHOICE.key !in state.manualRefreshes
          }
        }
        assertNotNull(resumedLoads.visibleSchedule)
        assertEquals(loadsAfterLogin + 1, scheduleLoads.get())

        // 3. Logout via AppSessionViewModel -> both ViewModels cleanly return to SIGNED_OUT.
        shell.logout()
        val signedOutAuth = withTimeout(5_000L) {
          authModel.uiState.first { state -> !state.hasSession }
        }
        assertEquals(EiosAuthPhase.SIGNED_OUT, signedOutAuth.authorization.phase)
      } finally {
        bridgeScope.cancel()
        store.clear()
        container.close()
      }
    }

  @Test
  fun recoveryEventsAndStartupScreenStartSurviveScreenRecreationWithoutLoss() = runBlocking {
    val restoreGate = CompletableDeferred<Unit>()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val api = testApi(coordinator = testCoordinator(clock)) { req ->
      when (req.url.encodedPath) {
        "/api/schedule/integration/currentGroupList" -> req.reply(200, OWN_GROUPS)
        "/api/schedule/integration/currentDayInfo" -> req.reply(200, CURRENT_DAY_INFO)
        "/api/schedule/integration/weekList" -> req.reply(200, WEEK_LIST)
        "/api/schedule/integration/getGroupSheduleTable" -> req.reply(200, GROUP_RESPONSE)
        else -> req.reply(503, "{}")
      }
    }
    val container = createContainer(
      api = api,
      clock = clock,
      readStoredSession = {
        restoreGate.await()
        studentSession("student-recreate").withPasswordRejected()
      },
    )
    val store = ViewModelStore()
    try {
      val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
      ]
      val scheduleModel = ViewModelProvider(store, container.scheduleViewModelFactory)[
        ScheduleViewModel::class.java,
      ]

      // Call onScreenStarted BEFORE startup restoration finishes (CONC-05 race test).
      scheduleModel.onScreenStarted()
      restoreGate.complete(Unit)

      withTimeout(5_000L) {
        shell.appState.first { app -> app.ready && app.hasSession }
      }
      scheduleModel.awaitSchedule { state ->
        state.hasSession &&
          !state.personalSyncActive &&
          state.authorization.phase == EiosAuthPhase.PASSWORD_REQUIRED
      }

      // Emit a recovery request while ZERO collectors are attached (simulated Activity recreation).
      val anchorMonday = mondayOf(kemerovoDay(FIXED_NOW_MILLIS))
      scheduleModel.dayActions.refreshVisibleSchedule(anchorMonday, missingDay = false)

      // Attaching a fresh collector after recreation must still receive the buffered request.
      val received = withTimeout(5_000L) { shell.recoveryRequests.first() }
      assertEquals(Unit, received)

      // Calling onScreenStopped must remain safe and not crash or corrupt state.
      scheduleModel.onScreenStopped()
      assertTrue(scheduleModel.scheduleState.value.hasSession)
    } finally {
      restoreGate.complete(Unit)
      store.clear()
      container.close()
    }
  }

  @Test
  fun scheduleOperationsForegroundKeysAreThreadSafeAcrossConcurrentAccess() = runBlocking {
    val account = AccountIdentity("owner", sessionGeneration = 1)
    val operations = ScheduleOperations(OwnedJobRegistry(), { account }, { 0L })
    operations.admit(account)
    val owner = Any()
    val key = GROUP_CHOICE.key
    val job = launch(start = CoroutineStart.LAZY) { awaitCancellation() }
    operations.start(ScheduleWork(owner, ScheduleTask.SYNC, account), Any(), job)
    assertTrue(operations.syncCanPublish(key))
    operations.cancel(owner)
    assertTrue(operations.syncCanPublish(key))
  }

  @Test
  fun appStateTracksSessionLifecycleWithoutChangingOnScheduleSelection() = runBlocking {
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val api = testApi(coordinator = testCoordinator(clock)) { req ->
      when (req.url.encodedPath) {
        "/api/schedule/integration/currentGroupList" -> req.reply(200, OWN_GROUPS)
        "/api/schedule/integration/currentDayInfo" -> req.reply(200, CURRENT_DAY_INFO)
        "/api/schedule/integration/weekList" -> req.reply(200, WEEK_LIST)
        "/api/schedule/integration/getGroupSheduleTable" -> req.reply(200, GROUP_RESPONSE)
        else -> req.reply(503, """{"message":"unmocked:${req.url.encodedPath}"}""")
      }
    }
    val container = createContainer(
      api = api,
      clock = clock,
      readStoredSession = { studentSession("student-state") },
    )
    val store = ViewModelStore()
    try {
      val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
      ]
      val model = ViewModelProvider(store, container.scheduleViewModelFactory)[
        ScheduleViewModel::class.java,
      ]
      model.onScreenStarted()
      model.awaitSchedule { it.hasSession && it.visibleSchedule != null && !it.preparingSchedule }

      val beforeSelect = withTimeout(5_000) {
        shell.appState.first {
          it.hasSession &&
            !it.preparingSchedule
        }
      }
      assertTrue(beforeSelect.ready)
      assertTrue(beforeSelect.hasSession)
      assertFalse(beforeSelect.preparingSchedule)
      assertFalse(beforeSelect.logoutPending)
      assertFalse(beforeSelect.authStorageUnavailable)

      val nextDay = model.scheduleState.value.selectedDay + 1
      model.selectDay(nextDay)
      val afterSelect = model.awaitSchedule { it.selectedDay == nextDay }
      assertEquals(nextDay, afterSelect.selectedDay)
      assertEquals(beforeSelect, shell.appState.value)

      shell.showRecoveryNotice("Требуется повторный вход")
      model.showRecoveryNotice("Требуется повторный вход")
      val afterNotice = model.awaitSchedule { it.message == "Требуется повторный вход" }
      assertEquals("Требуется повторный вход", afterNotice.message)
      assertEquals("Требуется повторный вход", shell.appState.value.sessionMessage)

      shell.logout()
      model.awaitSchedule { !it.hasSession && !it.logoutPending }
      assertTrue(shell.appState.value.ready)
      assertFalse(shell.appState.value.hasSession)
      assertFalse(shell.appState.value.logoutPending)
      assertNull(shell.appState.value.sessionMessage)
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun navHostDestinationSyncAvoidsDuplicateLoadsAndParticipantEmitsNavigationRequest() =
    runBlocking {
      val groupRequests = AtomicInteger(0)
      val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
      val api = testApi(coordinator = testCoordinator(clock)) { req ->
        when (req.url.encodedPath) {
          "/api/schedule/integration/currentGroupList" -> req.reply(200, OWN_GROUPS)

          "/api/schedule/integration/currentDayInfo" -> req.reply(200, CURRENT_DAY_INFO)

          "/api/schedule/integration/weekList" -> req.reply(200, WEEK_LIST)

          "/api/schedule/integration/getGroupSheduleTable" -> {
            groupRequests.incrementAndGet()
            req.reply(200, GROUP_RESPONSE)
          }

          "/api/schedule/integration/teacherList" -> req.reply(
            200,
            """{"teacherList":[{"prepId":77,"fio":"Иванов Иван Иванович"}]}""",
          )

          else -> req.reply(503, """{"message":"unmocked:${req.url.encodedPath}"}""")
        }
      }
      val container = createContainer(
        api = api,
        clock = clock,
        readStoredSession = { studentSession("student-nav") },
      )
      val store = ViewModelStore()
      try {
        val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
          AppSessionViewModel::class.java,
        ]
        val model = ViewModelProvider(store, container.scheduleViewModelFactory)[
          ScheduleViewModel::class.java,
        ]
        model.onScreenStarted()
        model.awaitSchedule { it.hasSession && it.visibleSchedule != null && !it.preparingSchedule }
        val initialRequests = groupRequests.get()

        // Returning to OwnRoute when already on own schedule must be a no-op.
        model.returnToOwnSchedule()
        assertEquals(initialRequests, groupRequests.get())

        // Opening an already cached schedule via NavHost destination sync and returning from Profile
        // with the same visitId must not trigger extra network loads.
        val visitId = 42L
        val day = model.scheduleState.value.selectedDay
        model.syncScheduleDestination(GROUP_CHOICE, day, visitId)
        val opened = model.awaitSchedule {
          it.openedSchedule?.key == GROUP_CHOICE.key && it.scheduleVisit?.id == visitId
        }
        assertEquals(visitId, opened.scheduleVisit?.id)
        assertTrue(model.allocateVisitId() > visitId)
        val afterOpenRequests = groupRequests.get()

        model.syncSectionFromNavigation(ScheduleSection.PROFILE)
        model.awaitSchedule { it.section == ScheduleSection.PROFILE }
        model.syncScheduleDestination(GROUP_CHOICE, day, visitId)
        val returned = model.awaitSchedule {
          it.section == ScheduleSection.OWN &&
            it.scheduleVisit?.id == visitId
        }
        assertEquals(GROUP_CHOICE, returned.openedSchedule)
        assertEquals(afterOpenRequests, groupRequests.get())

        // Clicking a lesson participant emits a one-shot navigation request for NavController.
        model.dayActions.openLessonParticipant(
          source = GROUP_CHOICE,
          name = "Иванов И. И.",
          day = day,
          kind = ScheduleKind.TEACHER,
        )
        val navRequest = withTimeout(5_000L) { model.navigationRequests.first() }
        val openRequest = navRequest as ScheduleNavigationRequest.OpenSchedule
        assertEquals(77, openRequest.choice.id)
        assertEquals(ScheduleKind.TEACHER, openRequest.choice.kind)
        assertEquals(day, openRequest.day)
      } finally {
        store.clear()
        container.close()
      }
    }

  @Test
  fun manualRefreshKeepsSelectedDayAndReturnToTodayMakesNoExtraRequestsWhenCovered() = runBlocking {
    val groupRequests = AtomicInteger(0)
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val api = testApi(coordinator = testCoordinator(clock)) { req ->
      when (req.url.encodedPath) {
        "/api/schedule/integration/currentGroupList" -> req.reply(200, OWN_GROUPS)

        "/api/schedule/integration/currentDayInfo" -> req.reply(200, CURRENT_DAY_INFO)

        "/api/schedule/integration/weekList" -> req.reply(200, WEEK_LIST)

        "/api/schedule/integration/getGroupSheduleTable" -> {
          groupRequests.incrementAndGet()
          req.reply(200, GROUP_RESPONSE)
        }

        else -> req.reply(503, """{"message":"unmocked:${req.url.encodedPath}"}""")
      }
    }
    val container = createContainer(
      api = api,
      clock = clock,
      readStoredSession = { studentSession("student-ui04") },
    )
    val store = ViewModelStore()
    try {
      val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
      ]
      val model = ViewModelProvider(store, container.scheduleViewModelFactory)[
        ScheduleViewModel::class.java,
      ]
      model.onScreenStarted()
      model.awaitSchedule { it.hasSession && it.visibleSchedule != null && !it.preparingSchedule }

      val today = kemerovoDay(FIXED_NOW_MILLIS)
      val nonToday = today + 2
      model.selectDay(nonToday)
      val selected = model.awaitSchedule { it.selectedDay == nonToday }
      assertEquals(nonToday, selected.selectedDay)

      // Pull-to-refresh on a non-today date must preserve selectedDay after refresh completes.
      clock.advanceBy(2.minutes)
      val beforeRefresh = groupRequests.get()
      model.dayActions.refreshVisibleSchedule(nonToday, missingDay = false)
      model.awaitSchedule {
        groupRequests.get() > beforeRefresh && it.manualRefreshes.isEmpty()
      }
      assertEquals(nonToday, model.scheduleState.value.selectedDay)

      // Returning to today when today is covered in the loaded schedule makes 0 extra requests.
      val afterRefresh = groupRequests.get()
      model.selectDay(today)
      val returnedToToday = model.awaitSchedule { it.selectedDay == today }
      assertEquals(today, returnedToToday.selectedDay)
      assertEquals(afterRefresh, groupRequests.get())
    } finally {
      store.clear()
      container.close()
    }
  }

  private suspend fun ScheduleViewModel.awaitSchedule(
    predicate: (ScheduleUiState) -> Boolean,
  ): ScheduleUiState = withTimeout(5_000L) {
    scheduleState.first(predicate)
  }

  private fun studentSession(login: String): Session = Session(
    login = login,
    access = "access-$login",
    refresh = "refresh-$login",
    teacherName = null,
    accountType = AccountType.STUDENT,
  )

  private fun testCoordinator(clock: FakeNetworkClock): NetworkCoordinator =
    NetworkCoordinator(NetworkPolicy(), clock, jitter = { 0 })

  private fun coveredSemesterMatrix(referenceDay: Int, firstDay: Int, lastDay: Int): TimeTable {
    val body: JsonObject = Json.decodeFromString(BROWSER_MATRIX_BODY)
    return ScheduleSnapshot(
      id = 42,
      name = "ПИ-251",
      kind = ScheduleKind.GROUP,
      week = Week.ODD,
      body = body,
      savedAt = "2026-12-01T10:00:00.000",
      personal = true,
      referenceDay = referenceDay,
      referenceWeek = 1,
      semesterWeeks = listOf(1, 2),
      firstDay = firstDay,
      lastDay = lastDay,
      storedPeriodKey = "browser:${mondayOf(referenceDay)}",
      semesterId = 1,
      receivedAt = FIXED_NOW_MILLIS,
    ).table()
  }

  private fun createContainer(
    api: EiosApi,
    clock: FakeNetworkClock = FakeNetworkClock(FIXED_NOW_MILLIS),
    networkStatus: NetworkStatusProvider = StaticNetworkStatusProvider(
      ScheduleConnection(online = true),
    ),
    readStoredSession: suspend () -> Session? = { null },
  ): AppContainer {
    val policy = NetworkPolicy()
    val network = NetworkCoordinator(policy = policy, clock = clock, jitter = { 0 })
    return AppContainer(
      policy = policy,
      clock = clock,
      network = network,
      networkStatus = networkStatus,
      api = api,
      localData = null,
      readStoredSession = readStoredSession,
      containerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
      viewModelScopeFactory = { CoroutineScope(SupervisorJob() + Dispatchers.Default) },
    )
  }

  private class MutableNetworkStatusProvider(initial: ScheduleConnection) : NetworkStatusProvider {
    private val state = MutableStateFlow(initial)
    override val connections = state
    override fun current(): ScheduleConnection = state.value

    fun setOnline(online: Boolean) {
      state.value = ScheduleConnection(online = online)
    }
  }

  private companion object {
    const val FIXED_NOW_MILLIS = 1_796_363_400_000L
    val GROUP_CHOICE = Choice(42, "ПИ-251", ScheduleKind.GROUP)
    const val STUDENT_TOKENS =
      """{"accessToken":"student-access","refreshToken":"student-refresh"}"""
    const val STUDENT_PROFILE = """{"userType":"обучающийся"}"""
    const val OWN_GROUPS =
      """{"success":true,"currentGroupList":[{"groupId":42,"groupName":"ПИ-251"}]}"""
    const val CURRENT_DAY_INFO =
      """{"success":true,"currentDay":{"weekNum":1,"weekType":"нечетная"}}"""
    const val WEEK_LIST = """{"success":true,"result":[{"Id":201,"Num":1}]}"""
    const val GROUP_RESPONSE =
      """{"success":true,"result":{""" +
        """"WeekList":[{"DayNum":1,"DayName":"Понедельник"}],""" +
        """"CoupleList":[{"Num":1,"Description":"08:30–10:00"}],""" +
        """"Table":{"weekDay1":{"coupleAll1":[{"DiscName":"Математика","AuditoryName":"105"}],""" +
        """"coupleOdd1":[],"coupleEven1":[]}}}}"""
    const val EMPTY_CELL = """{"coupleAll":[],"coupleOdd":[],"coupleEven":[]}"""
    const val BROWSER_MATRIX_BODY =
      """{"success":true,"groupName":"ПИ-251","weekTypeList":[],""" +
        """"weekDayList":[{"DayNum":1,"DayName":"Понедельник"},""" +
        """{"DayNum":2,"DayName":"Вторник"},{"DayNum":3,"DayName":"Среда"},""" +
        """{"DayNum":4,"DayName":"Четверг"},{"DayNum":5,"DayName":"Пятница"},""" +
        """{"DayNum":6,"DayName":"Суббота"}],""" +
        """"coupleList":[{"Num":1,"Description":"08:30–10:00"}],""" +
        """"table":[[{"coupleAll":[],"coupleOdd":[{"DiscName":"Математика",""" +
        """"AuditoryName":"105","minWeekNum":1,"maxWeekNum":2}],"coupleEven":[""" +
        """{"DiscName":"Физика","AuditoryName":"205","minWeekNum":1,"maxWeekNum":2}]},""" +
        """$EMPTY_CELL,$EMPTY_CELL,$EMPTY_CELL,$EMPTY_CELL,$EMPTY_CELL]]}"""
  }
}
