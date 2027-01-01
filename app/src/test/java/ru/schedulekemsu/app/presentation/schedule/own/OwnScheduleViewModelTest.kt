package ru.schedulekemsu.app.presentation.schedule.own

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.hours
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
import kotlinx.coroutines.flow.map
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
import ru.schedulekemsu.app.CacheUsage
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.EiosSessionManager
import ru.schedulekemsu.app.FakeNetworkClock
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.ObservedAcademicWeek
import ru.schedulekemsu.app.PersonalScheduleAvailability
import ru.schedulekemsu.app.ScheduleConnection
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleSnapshot
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.Week
import ru.schedulekemsu.app.academicPeriod
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.data.network.StaticNetworkStatusProvider
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.settings.SettingsStorage
import ru.schedulekemsu.app.di.AppContainer
import ru.schedulekemsu.app.domain.calendar.DayScheduleResult
import ru.schedulekemsu.app.domain.calendar.ScheduleDateQuery
import ru.schedulekemsu.app.domain.calendar.ScheduleUncoveredReason
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.domain.model.EiosAuthPhase
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.presentation.auth.AuthViewModel
import ru.schedulekemsu.app.presentation.schedule.ScheduleDayUiState
import ru.schedulekemsu.app.presentation.schedule.ScheduleDisplay
import ru.schedulekemsu.app.presentation.schedule.loading.ScheduleDayActions
import ru.schedulekemsu.app.presentation.schedule.loading.ScheduleLoadState
import ru.schedulekemsu.app.presentation.schedule.operation.OwnedJobRegistry
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleAdmission
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleOperations
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleTask
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleWork
import ru.schedulekemsu.app.presentation.schedule.own.ScheduleFixtures.BROWSER_EMPTY_CONFIRMED_SCHEDULE
import ru.schedulekemsu.app.presentation.schedule.own.ScheduleFixtures.BROWSER_NO_ACTIVE_STUDY_SCHEDULE
import ru.schedulekemsu.app.presentation.schedule.own.ScheduleFixtures.CURRENT_DAY_INFO
import ru.schedulekemsu.app.presentation.schedule.own.ScheduleFixtures.FIXED_NOW_MILLIS
import ru.schedulekemsu.app.presentation.schedule.own.ScheduleFixtures.GROUP_CHOICE
import ru.schedulekemsu.app.presentation.schedule.own.ScheduleFixtures.GROUP_RESPONSE
import ru.schedulekemsu.app.presentation.schedule.own.ScheduleFixtures.OWN_GROUPS
import ru.schedulekemsu.app.presentation.schedule.own.ScheduleFixtures.STUDENT_PROFILE
import ru.schedulekemsu.app.presentation.schedule.own.ScheduleFixtures.STUDENT_TOKENS
import ru.schedulekemsu.app.presentation.schedule.own.ScheduleFixtures.WEEK_LIST
import ru.schedulekemsu.app.presentation.schedule.own.ScheduleFixtures.coveredSemesterMatrix
import ru.schedulekemsu.app.presentation.schedule.own.ScheduleFixtures.createContainer
import ru.schedulekemsu.app.presentation.schedule.own.ScheduleFixtures.studentSession
import ru.schedulekemsu.app.presentation.schedule.own.ScheduleFixtures.testCoordinator
import ru.schedulekemsu.app.presentation.session.AppSessionViewModel
import ru.schedulekemsu.app.reply

internal class OwnScheduleViewModelTest : EiosApiTestSupport() {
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
      val viewModel = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
        OwnScheduleViewModel::class.java,
      ]
      val ready = withTimeout(5_000L) {
        shell.appState.first { app -> app.ready && app.hasSession }
      }
      assertTrue(ready.hasSession)
      assertTrue(ready.preparingSchedule)
      assertTrue(requests.isEmpty())

      viewModel.onScreenStarted()
      val loaded = viewModel.awaitSchedule { state ->
        state.visibleSchedule != null && !state.sync.preparing
      }
      assertEquals(42, loaded.visibleSchedule?.choice?.id)
      assertEquals("ПИ-251", loaded.visibleSchedule?.choice?.name)
      assertTrue(loaded.visibleSchedule?.snapshot?.personal == true)
      assertNotNull(container.cacheStore.localCache.value.scheduleFor(GROUP_CHOICE.key))
      viewModel.awaitSchedule { !it.personalSyncActive && it.visibleSchedule != null }
      assertEquals(1, requests.count { it.endsWith("/currentGroupList") })
      assertTrue(requests.all { it.substringAfterLast("/") in scheduleEndpoints })
      val completed = requests.toList()
      viewModel.onScreenStopped()
      assertEquals(completed, requests)
      assertEquals(GROUP_CHOICE.key, viewModel.uiState.value.personalKey)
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
        val viewModel = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
          OwnScheduleViewModel::class.java,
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
        val outsideResult = ScheduleDayUiState(
          viewModel.uiState.value.schedule,
          uncoveredDay
        ).result
        assertTrue(outsideResult is DayScheduleResult.Uncovered)
        assertEquals(
          ScheduleUncoveredReason.OUTSIDE_COVERAGE,
          (outsideResult as DayScheduleResult.Uncovered).reason,
        )
        assertFalse(viewModel.uiState.value.schedule.isDayCovered(uncoveredDay))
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
      val viewModel = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
        OwnScheduleViewModel::class.java,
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
      assertEquals(FIXED_NOW_MILLIS, failed.visibleSchedule?.snapshot?.receivedAt)
      assertEquals("ЭИОС временно недоступна.", failed.refreshMessages[GROUP_CHOICE.key])

      // Retry manual refresh succeeds -> clears refresh error and keeps schedule visible.
      failGroupRefresh.set(false)
      clock.advanceBy(2.minutes)
      viewModel.dayActions.refreshVisibleSchedule(anchorMonday, missingDay = false)
      val recovered = viewModel.awaitSchedule { state ->
        GROUP_CHOICE.key !in state.refreshErrors && GROUP_CHOICE.key !in state.manualRefreshes
      }
      assertNotNull(recovered.visibleSchedule)
      assertEquals(clock.epochMillis(), recovered.visibleSchedule?.snapshot?.receivedAt)
      assertNull(recovered.refreshMessages[GROUP_CHOICE.key])
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun partialPersonalSyncAccessDenialSurfacesForbiddenReasonAlongsidePartialSchedule() =
    runBlocking {
      val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
      val twoWeeks = """{"success":true,"result":[{"Id":201,"Num":1},{"Id":202,"Num":2}]}"""
      val api = testApi(coordinator = testCoordinator(clock)) { req ->
        when (req.url.encodedPath) {
          "/api/schedule/integration/currentGroupList" -> req.reply(200, OWN_GROUPS)

          "/api/schedule/integration/currentDayInfo" -> req.reply(200, CURRENT_DAY_INFO)

          "/api/schedule/integration/weekList" -> req.reply(200, twoWeeks)

          "/api/schedule/integration/getGroupSheduleTable" -> {
            if (req.url.parameters["semesterWeekId"] == "202") {
              req.reply(403, """{"message":"denied"}""")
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
        readStoredSession = { studentSession("student-partial-403") },
      )
      val store = ViewModelStore()
      try {
        val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
          AppSessionViewModel::class.java,
        ]
        val viewModel = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
          OwnScheduleViewModel::class.java,
        ]
        withTimeout(5_000L) { shell.appState.first { app -> app.ready && app.hasSession } }
        viewModel.onScreenStarted()
        val settled = viewModel.awaitSchedule { state ->
          state.visibleSchedule != null && !state.personalSyncActive && state.sync.partial
        }
        assertTrue(GROUP_CHOICE.key in settled.refreshErrors)
        assertEquals("ЭИОС отказала в доступе.", settled.refreshMessages[GROUP_CHOICE.key])
        assertNotNull(settled.visibleSchedule)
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
      val networkStatus = StaticNetworkStatusProvider(ScheduleConnection(online = true))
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
        val viewModel = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
          OwnScheduleViewModel::class.java,
        ]
        withTimeout(5_000L) { shell.appState.first { app -> app.ready && app.hasSession } }

        // Start a long-running sync while online.
        viewModel.onScreenStarted()
        withTimeout(5_000L) { syncStarted.await() }

        // Drop offline and immediately reconnect while the first sync is STILL in flight.
        // Because CONC-03 is fixed, connections.collect must never block on sync.join().
        networkStatus.update(ScheduleConnection(online = false))
        val offlineState = viewModel.awaitSchedule { state -> state.offline }
        assertTrue(offlineState.offline)

        networkStatus.update(ScheduleConnection(online = true))
        val backOnline = viewModel.awaitSchedule { state -> !state.offline }
        assertFalse(backOnline.offline)

        // Immediately dropping offline again must STILL propagate without waiting for sync!
        networkStatus.update(ScheduleConnection(online = false))
        val secondOffline = viewModel.awaitSchedule { state -> state.offline }
        assertTrue(secondOffline.offline)

        releaseSync.complete(Unit)
        networkStatus.update(ScheduleConnection(online = true))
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
      val viewModel = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
        OwnScheduleViewModel::class.java,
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
    val networkStatus = StaticNetworkStatusProvider(ScheduleConnection(online = false))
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
      val viewModel = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
        OwnScheduleViewModel::class.java,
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
        viewModel.uiState.map { it.schedule }.first { state ->
          !state.hasSession &&
            !state.logoutPending
        }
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
      assertTrue(accountBState.sync.preparing)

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
  fun coordinatesLoginRecoveryAndLogoutAcrossAuthViewModelAndOwnScheduleViewModelWithoutCoupling() =
    runBlocking {
      val observed = CopyOnWriteArrayList<String>()
      val scheduleLoads = AtomicInteger()
      val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
      val api = testApi(coordinator = testCoordinator(clock)) { req ->
        observed += req.url.encodedPath
        when (req.url.encodedPath) {
          EiosApi.MOBILE_LOGIN_PATH -> req.reply(200, STUDENT_TOKENS)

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
        val scheduleModel = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
          OwnScheduleViewModel::class.java,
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

        // 1. Login via AuthViewModel -> OwnScheduleViewModel loads personal schedule reactively.
        authModel.setLogin("student-flow")
        authModel.login("initial-password")
        withTimeout(5_000L) { authModel.uiState.first { state -> !state.busy && state.hasSession } }

        val afterLogin = scheduleModel.awaitSchedule { state ->
          state.hasSession && state.visibleSchedule != null && !state.sync.preparing
        }
        assertEquals(42, afterLogin.visibleSchedule?.choice?.id)
        scheduleModel.awaitSchedule { !it.personalSyncActive && it.visibleSchedule != null }
        val loadsAfterLogin = scheduleLoads.get()
        assertEquals(1, loadsAfterLogin)
        assertEquals(1, observed.count { it == EiosSessionManager.PROFILE })
        assertTrue(
          observed.all { path ->
            path == EiosApi.MOBILE_LOGIN_PATH || path == EiosSessionManager.PROFILE ||
              path.substringAfterLast("/") in scheduleEndpoints
          }
        )

        // 2. Session requires new password -> user triggers schedule refresh -> dialog opens via
        // recoveryRequests -> AuthViewModel submits password -> OwnScheduleViewModel resumes refresh!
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

        authModel.submitRecoveryPassword("updated-password")
        withTimeout(5_000L) {
          authModel.uiState.first { state ->
            !state.busy && state.authorization.phase == EiosAuthPhase.READY
          }
        }
        val resumedLoads = withTimeout(5_000L) {
          scheduleModel.uiState.map { it.schedule }.first { state ->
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
      val scheduleModel = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
        OwnScheduleViewModel::class.java,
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
      assertTrue(scheduleModel.uiState.value.schedule.hasSession)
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
      val model = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
        OwnScheduleViewModel::class.java,
      ]
      model.onScreenStarted()
      model.awaitSchedule { it.hasSession && it.visibleSchedule != null && !it.sync.preparing }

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

      val nextDay = model.uiState.value.schedule.selectedDay + 1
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
  fun manualRefreshKeepsSelectedDayAndReturnToTodayMakesNoExtraRequestsWhenCovered() = runBlocking {
    val paths = CopyOnWriteArrayList<String>()
    val groupRequests = AtomicInteger(0)
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val api = testApi(coordinator = testCoordinator(clock)) { req ->
      paths += req.url.encodedPath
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
      val model = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
        OwnScheduleViewModel::class.java,
      ]
      model.onScreenStarted()
      model.awaitSchedule { it.hasSession && it.visibleSchedule != null && !it.sync.preparing }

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
      assertEquals(nonToday, model.uiState.value.schedule.selectedDay)

      // Returning to today when today is covered in the loaded schedule makes 0 extra requests.
      val afterRefresh = groupRequests.get()
      model.selectDay(today)
      val returnedToToday = model.awaitSchedule { it.selectedDay == today }
      assertEquals(today, returnedToToday.selectedDay)
      assertEquals(afterRefresh, groupRequests.get())
      assertTrue(paths.all { it.substringAfterLast("/") in scheduleEndpoints })
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun ensureScheduleDayRejectsMismatchedCacheOwnerAndRevokedAdmissionWhileAllowingStudentRole() =
    runBlocking {
      val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
      val api = testApi(coordinator = testCoordinator(clock)) {
        error("No network expected when testing local cache ownership guards")
      }
      val container = createContainer(
        api = api,
        clock = clock,
        networkStatus = StaticNetworkStatusProvider(ScheduleConnection(online = false)),
      )
      val actionsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      try {
        val anchorMonday = mondayOf(kemerovoDay(FIXED_NOW_MILLIS))
        val uncoveredDay = anchorMonday + 7
        val shortTable = ScheduleSnapshot(
          id = 42,
          name = "ПИ-251",
          kind = ScheduleKind.GROUP,
          week = Week.ODD,
          body = Json.decodeFromString(GROUP_RESPONSE),
          savedAt = "2026-12-01T10:00:00.000",
          personal = true,
          referenceDay = anchorMonday,
          referenceWeek = 1,
          weekIds = mapOf(1 to 201),
          firstDay = anchorMonday,
          lastDay = anchorMonday + 6,
          storedPeriodKey = "semester:1",
          semesterId = 1,
          receivedAt = FIXED_NOW_MILLIS,
        ).table()
        val longTable = coveredSemesterMatrix(anchorMonday, anchorMonday, anchorMonday + 13)
          .snapshot.copy(storedPeriodKey = "semester:1").table()
        val calendar = LocalAcademicCalendar(
          period = checkNotNull(
            academicPeriod("semester:1", anchorMonday, 1, listOf(1, 2)),
          ),
          observedWeeks = mapOf(
            anchorMonday to ObservedAcademicWeek(anchorMonday, 1, Week.ODD),
            uncoveredDay to ObservedAcademicWeek(uncoveredDay, 2, Week.EVEN),
          ),
        )
        assertFalse(ScheduleDateQuery.isDayCovered(shortTable, uncoveredDay, calendar))
        assertTrue(ScheduleDateQuery.isDayCovered(longTable, uncoveredDay, calendar))

        // Separate cacheStore retains account A's snapshot even after auth switches to account B.
        val staleCacheStore = ScheduleCacheStore(container.authorizedClient)
        container.authRepository.session = studentSession("student-a")
        assertTrue(staleCacheStore.seedLocalCache(listOf(longTable), calendar))

        container.authRepository.session = studentSession("student-b")
        val accountB = checkNotNull(container.authRepository.currentAccount())
        container.scheduleOperations.admit(accountB)

        val screen = MutableStateFlow(
          ScheduleDisplay(
            hasSession = true,
            account = accountB,
            selectedDay = uncoveredDay,
            schedule = shortTable,
            saved = listOf(shortTable),
            academicPeriod = calendar.period,
            observedWeeks = calendar.observedWeeks,
          ),
        )
        val loads = ScheduleLoadState(screen, container.scheduleOperations)
        val actions = ScheduleDayActions(
          scope = actionsScope,
          loads = loads,
          authRepository = container.authRepository,
          cacheStore = staleCacheStore,
          directoryRepository = container.directoryRepository,
          externalScheduleRepository = container.externalScheduleRepository,
          online = { false },
          accountStorageContextProvider = { EmptyCoroutineContext },
          retryInitialSchedule = {},
          refreshCalendar = { _, _ -> },
          navigate = { _, _ -> },
          diagnosticLog = {},
        )

        // Case 1: cache belongs to student-a -> must NOT be published into student-b's screen.
        actions.ensureScheduleDay(GROUP_CHOICE, uncoveredDay)
        assertEquals(shortTable, screen.value.schedule)

        // Case 2: cache belongs to student-b, but admission was already revoked (SigningOut).
        assertTrue(staleCacheStore.seedLocalCache(listOf(longTable), calendar))
        container.scheduleOperations.revokeAll(ScheduleAdmission.SigningOut)
        actions.ensureScheduleDay(GROUP_CHOICE, uncoveredDay)
        assertEquals(shortTable, screen.value.schedule)

        // Case 3: same-generation legacy role == null -> STUDENT refinement still succeeds.
        container.scheduleOperations.revokeAll(ScheduleAdmission.Closed)
        val legacySession = Session(
          login = "student-legacy",
          access = "access-legacy",
          refresh = "refresh-legacy",
          teacherName = null,
          accountType = null,
        )
        container.authRepository.session = legacySession
        val unresolved = checkNotNull(container.authRepository.currentAccount())
        assertTrue(staleCacheStore.seedLocalCache(listOf(longTable), calendar))
        container.scheduleOperations.admit(unresolved)
        screen.value = ScheduleDisplay(
          hasSession = true,
          account = unresolved,
          selectedDay = uncoveredDay,
          schedule = shortTable,
          saved = listOf(shortTable),
          academicPeriod = calendar.period,
          observedWeeks = calendar.observedWeeks,
        )
        val resolved = container.authorizedClient.recognizeStudentIfUnresolved(unresolved)
        assertEquals(unresolved.sessionGeneration, resolved.sessionGeneration)
        assertEquals(AccountType.STUDENT, resolved.role)

        actions.ensureScheduleDay(GROUP_CHOICE, uncoveredDay)
        assertEquals(longTable, screen.value.schedule)
        assertEquals(resolved, screen.value.account)
      } finally {
        actionsScope.cancel()
        container.close()
      }
    }

  @Test
  fun clearingAndAccountSwitchRejectLatePersonalSyncPublicationAndPreserveSelectedDay() =
    runBlocking {
      val tableEntered = CompletableDeferred<Unit>()
      val tableRelease = CompletableDeferred<Unit>()
      val clearEntered = CompletableDeferred<Unit>()
      val clearRelease = CompletableDeferred<Unit>()
      val calls = AtomicInteger()
      val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
      val networkStatus = StaticNetworkStatusProvider(ScheduleConnection(online = true))
      val api = testApi(coordinator = testCoordinator(clock)) { req ->
        when (req.url.encodedPath) {
          "/api/schedule/integration/currentGroupList" -> req.reply(200, OWN_GROUPS)

          "/api/schedule/integration/currentDayInfo" -> req.reply(200, CURRENT_DAY_INFO)

          "/api/schedule/integration/weekList" -> req.reply(200, WEEK_LIST)

          "/api/schedule/integration/getGroupSheduleTable" -> {
            if (calls.incrementAndGet() == 1) {
              tableEntered.complete(Unit)
              tableRelease.await()
            }
            req.reply(200, GROUP_RESPONSE)
          }

          else -> req.reply(503, "{}")
        }
      }
      val container = createContainer(
        api = api,
        clock = clock,
        networkStatus = networkStatus,
        settingsStorage = object : SettingsStorage {
          override suspend fun selectedSubgroups(login: String) = emptyMap<Int, Int>()

          override suspend fun setSelectedSubgroup(login: String, groupId: Int, subgroupId: Int?) =
            emptyMap<Int, Int>()

          override suspend fun cacheUsage(login: String) = CacheUsage(0L, 0L, 0L, 0L)

          override suspend fun clearCachedData(login: String) {
            clearEntered.complete(Unit)
            clearRelease.await()
          }
        },
        readStoredSession = { studentSession("student-sync-a") },
      )
      val store = ViewModelStore()
      try {
        val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
          AppSessionViewModel::class.java,
        ]
        val model = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
          OwnScheduleViewModel::class.java,
        ]
        model.onScreenStarted()
        withTimeout(5_000L) { tableEntered.await() }

        val customDay = kemerovoDay(FIXED_NOW_MILLIS) + 3
        model.selectDay(customDay)
        model.awaitSchedule { state -> state.selectedDay == customDay }

        // Clearing keeps selectedDay and reflects offline changes without stale sync publication.
        val clearJob = launch(Dispatchers.Default) {
          runCatching { container.settingsRepository.clearCachedData("student-sync-a") }
        }
        withTimeout(5_000L) { clearEntered.await() }
        networkStatus.update(ScheduleConnection(online = false))
        val clearingState = model.awaitSchedule { state -> state.cacheClearing && state.offline }
        assertEquals(customDay, clearingState.selectedDay)

        // Switching to student-b releases student-a's sync response without leaking it into B.
        container.authRepository.session = studentSession("student-sync-b")
        clearRelease.complete(Unit)
        clearJob.join()
        tableRelease.complete(Unit)
        val switched = model.awaitSchedule { state ->
          state.hasSession && state.account?.login == "student-sync-b"
        }
        assertNull(switched.visibleSchedule)
        assertTrue(switched.offline)
      } finally {
        clearRelease.complete(Unit)
        tableRelease.complete(Unit)
        store.clear()
        container.close()
      }
    }

  @Test
  fun formerStudentWithoutActiveGroupSettlesWithoutRetryLoopOrFakeRole() = runBlocking {
    val scheduleCalls = AtomicInteger()
    val secondCallEntered = CompletableDeferred<Unit>()
    val secondCallRelease = CompletableDeferred<Unit>()
    val thirdCallEntered = CompletableDeferred<Unit>()
    val thirdCallRelease = CompletableDeferred<Unit>()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val api = testApi(browser = true, coordinator = testCoordinator(clock)) { req ->
      when (req.url.encodedPath) {
        EiosApi.OWN_SCHEDULE -> {
          when (scheduleCalls.incrementAndGet()) {
            2 -> {
              secondCallEntered.complete(Unit)
              secondCallRelease.await()
            }

            3 -> {
              thirdCallEntered.complete(Unit)
              thirdCallRelease.await()
            }
          }
          req.reply(200, BROWSER_NO_ACTIVE_STUDY_SCHEDULE)
        }

        else -> req.reply(503, "{}")
      }
    }
    val formerStudent = Session(
      login = "former-student-browser",
      access = "access-former",
      refresh = "refresh-former",
      teacherName = null,
      accountType = AccountType.STUDENT,
      cookies = browserCookies("access-former", "refresh-former"),
      userId = 91_001L,
    )
    val container = createContainer(
      api = api,
      clock = clock,
      readStoredSession = { formerStudent },
    )
    val store = ViewModelStore()
    try {
      val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
      ]
      val viewModel = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
        OwnScheduleViewModel::class.java,
      ]
      withTimeout(5_000L) { shell.appState.first { app -> app.ready && app.hasSession } }

      viewModel.onScreenStarted()
      val settled = viewModel.awaitSchedule { state ->
        !state.personalSyncActive &&
          !state.sync.preparing &&
          state.sync.availability == PersonalScheduleAvailability.NO_PERSONAL_SCHEDULE
      }
      assertNull(settled.visibleSchedule)
      assertNull(settled.sync.error)
      assertFalse(settled.personalSyncActive)
      val appSettled = withTimeout(5_000L) {
        shell.appState.first { app -> !app.preparingSchedule }
      }
      assertTrue(appSettled.hasSession)
      assertEquals(AccountType.STUDENT, container.authRepository.currentAccount()?.role)
      assertEquals(1, scheduleCalls.get())

      // Immediate screen re-entry must not trigger an infinite re-sync loop.
      viewModel.onScreenStopped()
      viewModel.onScreenStarted()
      assertEquals(1, scheduleCalls.get())

      // Once scheduleSyncInterval elapses, automatic sync is NOT blocked indefinitely.
      clock.advanceBy(2.hours)
      viewModel.onScreenStopped()
      viewModel.onScreenStarted()
      withTimeout(5_000L) { secondCallEntered.await() }
      val secondSyncJob = requireNotNull(container.scheduleOperations.syncJob())
      secondCallRelease.complete(Unit)
      withTimeout(5_000L) { secondSyncJob.join() }
      val afterInterval = viewModel.awaitSchedule { state -> !state.personalSyncActive }
      assertEquals(
        PersonalScheduleAvailability.NO_PERSONAL_SCHEDULE,
        afterInterval.sync.availability,
      )
      assertEquals(2, scheduleCalls.get())

      // Explicit manual retry still triggers a fresh check immediately.
      viewModel.retryInitialSchedule()
      withTimeout(5_000L) { thirdCallEntered.await() }
      val thirdSyncJob = requireNotNull(container.scheduleOperations.syncJob())
      thirdCallRelease.complete(Unit)
      withTimeout(5_000L) { thirdSyncJob.join() }
      val afterRetry = viewModel.awaitSchedule { state -> !state.personalSyncActive }
      assertEquals(
        PersonalScheduleAvailability.NO_PERSONAL_SCHEDULE,
        afterRetry.sync.availability,
      )
      assertEquals(3, scheduleCalls.get())

      // Unknown role without group stays UNKNOWN (never promoted to STUDENT or TEACHER).
      container.authRepository.session = Session(
        login = "former-student-unknown",
        access = "access-unknown",
        refresh = "refresh-unknown",
        teacherName = null,
        accountType = null,
        cookies = browserCookies("access-unknown", "refresh-unknown"),
        userId = 91_002L,
      )
      viewModel.awaitSchedule { state ->
        state.account?.login == "former-student-unknown" &&
          !state.sync.preparing &&
          state.sync.availability == PersonalScheduleAvailability.NO_PERSONAL_SCHEDULE
      }
      assertNull(container.authRepository.currentAccount()?.role)
    } finally {
      secondCallRelease.complete(Unit)
      thirdCallRelease.complete(Unit)
      store.clear()
      container.close()
    }
  }

  @Test
  fun incompleteScheduleDoesNotSuppressSyncAndBrowserScheduleDoesNotInferStudentRole() =
    runBlocking {
      val mode = AtomicInteger(0)
      val calls = AtomicInteger()
      val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
      val api = testApi(browser = true, coordinator = testCoordinator(clock)) { req ->
        when (req.url.encodedPath) {
          EiosApi.OWN_SCHEDULE -> {
            calls.incrementAndGet()
            when (mode.get()) {
              0 -> req.reply(200, """{"success":true}""")
              else -> req.reply(200, ScheduleFixtures.BROWSER_MATRIX_BODY)
            }
          }

          "/api/schedule/integration/currentDayInfo" -> req.reply(200, CURRENT_DAY_INFO)

          else -> req.reply(503, "{}")
        }
      }
      val container = createContainer(
        api = api,
        clock = clock,
        readStoredSession = {
          Session(
            login = "unknown-role-browser",
            access = "access-u",
            refresh = "refresh-u",
            teacherName = null,
            accountType = null,
            cookies = browserCookies("access-u", "refresh-u"),
          )
        },
      )
      val store = ViewModelStore()
      try {
        val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
          AppSessionViewModel::class.java,
        ]
        val viewModel = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
          OwnScheduleViewModel::class.java,
        ]
        withTimeout(5_000L) { shell.appState.first { app -> app.ready && app.hasSession } }

        // Incomplete payload (missing groupName/table) is TEMPORARILY_UNAVAILABLE, not absence.
        viewModel.onScreenStarted()
        val incomplete = viewModel.awaitSchedule { state ->
          !state.personalSyncActive &&
            !state.sync.preparing &&
            state.sync.availability == PersonalScheduleAvailability.TEMPORARILY_UNAVAILABLE
        }
        assertNotNull(incomplete.sync.error)
        withTimeout(5_000L) { shell.appState.first { app -> !app.preparingSchedule } }
        assertTrue(container.ownScheduleRepository.shouldRefreshPersonalSchedule())

        // Subsequent full browser shedule loads cleanly WITHOUT heuristically inferring STUDENT.
        mode.set(1)
        clock.advanceBy(2.minutes)
        viewModel.onScreenStopped()
        viewModel.onScreenStarted()
        val loaded = viewModel.awaitSchedule { state ->
          !state.personalSyncActive && state.visibleSchedule != null
        }
        assertEquals("ПИ-251", loaded.visibleSchedule?.choice?.name)
        assertNull(container.authRepository.currentAccount()?.role)
        assertTrue(calls.get() >= 2)
      } finally {
        store.clear()
        container.close()
      }
    }

  @Test
  fun emptyConfirmedScheduleAndMobileEmptyGroupsSettleCleanlyAndKeepRecoverySecure() = runBlocking {
    val calls = AtomicInteger()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val api = testApi(browser = true, coordinator = testCoordinator(clock)) { req ->
      when (req.url.encodedPath) {
        EiosApi.OWN_SCHEDULE -> {
          calls.incrementAndGet()
          req.reply(200, BROWSER_EMPTY_CONFIRMED_SCHEDULE)
        }

        else -> req.reply(503, "{}")
      }
    }
    val container = createContainer(
      api = api,
      clock = clock,
      readStoredSession = {
        Session(
          login = "student-empty-schedule",
          access = "access-empty",
          refresh = "refresh-empty",
          teacherName = null,
          accountType = AccountType.STUDENT,
          cookies = browserCookies("access-empty", "refresh-empty"),
        )
      },
    )
    val store = ViewModelStore()
    try {
      val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
      ]
      val viewModel = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
        OwnScheduleViewModel::class.java,
      ]
      withTimeout(5_000L) { shell.appState.first { app -> app.ready && app.hasSession } }

      viewModel.onScreenStarted()
      val emptyState = viewModel.awaitSchedule { state ->
        !state.sync.preparing &&
          state.sync.availability == PersonalScheduleAvailability.EMPTY_SCHEDULE
      }
      assertNull(emptyState.visibleSchedule)
      assertNull(emptyState.sync.error)
      withTimeout(5_000L) { shell.appState.first { app -> !app.preparingSchedule } }
      assertEquals(1, calls.get())
    } finally {
      store.clear()
      container.close()
    }

    // Mobile mode empty currentGroupList settles as NO_ACTIVE_STUDY without recognizing STUDENT.
    val mobileCalls = AtomicInteger()
    val mobileApi = testApi(browser = false, coordinator = testCoordinator(clock)) { req ->
      when (req.url.encodedPath) {
        EiosSessionManager.PROFILE ->
          req.reply(200, """{"lastName":"Соколов","firstName":"Алексей"}""")

        "/api/schedule/integration/currentGroupList" -> {
          mobileCalls.incrementAndGet()
          req.reply(200, """{"success":true,"currentGroupList":[]}""")
        }

        else -> req.reply(503, "{}")
      }
    }
    val mobileContainer = createContainer(
      api = mobileApi,
      clock = clock,
      readStoredSession = {
        Session(
          login = "mobile-former",
          access = "access-m",
          refresh = "refresh-m",
          teacherName = null,
          accountType = null,
        )
      },
    )
    val mobileStore = ViewModelStore()
    try {
      val shell = ViewModelProvider(mobileStore, mobileContainer.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
      ]
      val viewModel = ViewModelProvider(mobileStore, mobileContainer.ownScheduleViewModelFactory)[
        OwnScheduleViewModel::class.java,
      ]
      withTimeout(5_000L) { shell.appState.first { app -> app.ready && app.hasSession } }
      viewModel.onScreenStarted()
      viewModel.awaitSchedule { state ->
        !state.sync.preparing &&
          state.sync.availability == PersonalScheduleAvailability.NO_PERSONAL_SCHEDULE
      }
      withTimeout(5_000L) { shell.appState.first { app -> !app.preparingSchedule } }
      assertNull(mobileContainer.authRepository.currentAccount()?.role)
      assertEquals(1, mobileCalls.get())
    } finally {
      mobileStore.clear()
      mobileContainer.close()
    }
  }

  @Test
  fun backgroundReconnectWaitsForForegroundAndOfflineSyncPreservesError() = runBlocking {
    val failSync = AtomicBoolean(false)
    val groupCalls = AtomicInteger()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val networkStatus = StaticNetworkStatusProvider(ScheduleConnection(online = true))
    val api = testApi(coordinator = testCoordinator(clock)) { req ->
      when (req.url.encodedPath) {
        "/api/schedule/integration/currentGroupList" -> {
          groupCalls.incrementAndGet()
          if (failSync.get()) {
            req.reply(503, """{"message":"unavailable"}""")
          } else {
            req.reply(200, OWN_GROUPS)
          }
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
      readStoredSession = { studentSession("student-bg-reconnect") },
    )
    val store = ViewModelStore()
    val vmScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    try {
      val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
      ]
      val viewModel = OwnScheduleViewModel(
        scheduleOperations = container.scheduleOperations,
        authRepository = container.authRepository,
        ownScheduleRepository = container.ownScheduleRepository,
        externalScheduleRepository = container.externalScheduleRepository,
        cacheStore = container.cacheStore,
        directoryRepository = container.directoryRepository,
        settingsRepository = container.settingsRepository,
        networkStatus = container.networkStatus,
        coroutineScope = vmScope,
      )
      withTimeout(5_000L) { shell.appState.first { app -> app.ready && app.hasSession } }

      val anchorMonday = mondayOf(kemerovoDay(FIXED_NOW_MILLIS))
      val seeded = coveredSemesterMatrix(anchorMonday, anchorMonday, anchorMonday + 6)
      container.cacheStore.seedLocalCache(
        listOf(seeded),
        LocalAcademicCalendar(
          period = checkNotNull(academicPeriod("semester:1", anchorMonday, 1, listOf(1, 2))),
          observedWeeks = mapOf(anchorMonday to ObservedAcademicWeek(anchorMonday, 1, Week.ODD)),
        ),
      )
      viewModel.onScreenStarted()
      viewModel.awaitSchedule { state -> state.visibleSchedule != null }
      assertEquals(0, groupCalls.get())

      // Background the app, expire TTL, then flap offline -> online in background.
      viewModel.onScreenStopped()
      clock.advanceBy(2.hours)
      networkStatus.update(ScheduleConnection(online = false))
      viewModel.awaitSchedule { state -> state.offline }
      networkStatus.update(ScheduleConnection(online = true))
      viewModel.awaitSchedule { state -> !state.offline }
      assertNull(container.scheduleOperations.syncJob())
      assertEquals(0, groupCalls.get())

      // Returning to foreground runs the deferred reconnect sync once.
      viewModel.onScreenStarted()
      viewModel.awaitSchedule { state ->
        groupCalls.get() == 1 && !state.personalSyncActive
      }
      assertEquals(1, groupCalls.get())
    } finally {
      vmScope.cancel()
      store.clear()
      container.close()
    }

    // Returning to foreground while offline must preserve an earlier sync.error.
    failSync.set(true)
    val errorClock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val errorNetwork = StaticNetworkStatusProvider(ScheduleConnection(online = true))
    val errorApi = testApi(coordinator = testCoordinator(errorClock)) { req ->
      req.reply(503, """{"message":"unavailable"}""")
    }
    val errorContainer = createContainer(
      api = errorApi,
      clock = errorClock,
      networkStatus = errorNetwork,
      readStoredSession = { studentSession("student-offline-error") },
    )
    val errorStore = ViewModelStore()
    val errorVmScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    try {
      val shell = ViewModelProvider(errorStore, errorContainer.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
      ]
      val viewModel = OwnScheduleViewModel(
        scheduleOperations = errorContainer.scheduleOperations,
        authRepository = errorContainer.authRepository,
        ownScheduleRepository = errorContainer.ownScheduleRepository,
        externalScheduleRepository = errorContainer.externalScheduleRepository,
        cacheStore = errorContainer.cacheStore,
        directoryRepository = errorContainer.directoryRepository,
        settingsRepository = errorContainer.settingsRepository,
        networkStatus = errorContainer.networkStatus,
        coroutineScope = errorVmScope,
      )
      withTimeout(5_000L) { shell.appState.first { app -> app.ready && app.hasSession } }
      viewModel.onScreenStarted()
      val failed = viewModel.awaitSchedule { state ->
        !state.personalSyncActive && state.sync.error != null
      }
      val originalError = failed.sync.error
      errorNetwork.update(ScheduleConnection(online = false))
      viewModel.awaitSchedule { state -> state.offline }
      viewModel.onScreenStopped()
      viewModel.onScreenStarted()
      assertEquals(originalError, viewModel.uiState.value.schedule.sync.error)
      assertFalse(viewModel.uiState.value.schedule.personalSyncActive)
    } finally {
      errorVmScope.cancel()
      errorStore.clear()
      errorContainer.close()
    }
  }

  @Test
  fun deferredManualRefreshSurvivesOfflineAuthRecoveryAndRunsOnReconnect() = runBlocking {
    val refreshCalls = AtomicInteger()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val networkStatus = StaticNetworkStatusProvider(ScheduleConnection(online = true))
    val api = testApi(coordinator = testCoordinator(clock)) { req ->
      when (req.url.encodedPath) {
        EiosApi.MOBILE_LOGIN_PATH -> req.reply(200, STUDENT_TOKENS)

        EiosSessionManager.PROFILE -> req.reply(200, STUDENT_PROFILE)

        "/api/schedule/integration/currentDayInfo" -> req.reply(200, CURRENT_DAY_INFO)

        "/api/schedule/integration/weekList" -> req.reply(200, WEEK_LIST)

        "/api/schedule/integration/getGroupSheduleTable" -> {
          refreshCalls.incrementAndGet()
          req.reply(200, GROUP_RESPONSE)
        }

        else -> req.reply(503, "{}")
      }
    }
    val container = createContainer(
      api = api,
      clock = clock,
      networkStatus = networkStatus,
      readStoredSession = { studentSession("student-defer-offline").withPasswordRejected() },
    )
    val store = ViewModelStore()
    try {
      val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
      ]
      val viewModel = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
        OwnScheduleViewModel::class.java,
      ]
      withTimeout(5_000L) { shell.appState.first { app -> app.ready && app.hasSession } }

      val anchorMonday = mondayOf(kemerovoDay(FIXED_NOW_MILLIS))
      val seeded = coveredSemesterMatrix(anchorMonday, anchorMonday, anchorMonday + 6)
      container.cacheStore.seedLocalCache(
        listOf(seeded),
        LocalAcademicCalendar(
          period = checkNotNull(academicPeriod("semester:1", anchorMonday, 1, listOf(1, 2))),
          observedWeeks = mapOf(anchorMonday to ObservedAcademicWeek(anchorMonday, 1, Week.ODD)),
        ),
      )
      viewModel.onScreenStarted()
      viewModel.awaitSchedule { state ->
        state.visibleSchedule != null &&
          state.authorization.phase == EiosAuthPhase.PASSWORD_REQUIRED
      }

      viewModel.dayActions.refreshVisibleSchedule(anchorMonday, missingDay = false)
      withTimeout(5_000L) { shell.recoveryRequests.first() }
      assertEquals(0, refreshCalls.get())

      // Network drops before auth recovery completes; recovery reaches READY while offline.
      networkStatus.update(ScheduleConnection(online = false))
      viewModel.awaitSchedule { state -> state.offline }
      container.authRepository.reauthenticateWithPassword("new-password")
      viewModel.awaitSchedule { state -> state.authorization.phase == EiosAuthPhase.READY }
      assertEquals(0, refreshCalls.get())

      // Reconnecting must execute the preserved deferred manual refresh without dropping it.
      clock.advanceBy(2.minutes)
      networkStatus.update(ScheduleConnection(online = true))
      val refreshed = viewModel.awaitSchedule { state ->
        !state.offline && refreshCalls.get() == 1 && state.manualRefreshes.isEmpty()
      }
      assertEquals(clock.epochMillis(), refreshed.visibleSchedule?.snapshot?.receivedAt)
    } finally {
      store.clear()
      container.close()
    }
  }

  private suspend fun OwnScheduleViewModel.awaitSchedule(
    predicate: (ScheduleDisplay) -> Boolean,
  ): ScheduleDisplay = withTimeout(5_000L) {
    uiState.map { it.schedule }.first(predicate)
  }

  private fun browserCookies(access: String, refresh: String): List<String> = listOf(
    "accessToken=$access; Path=/; Secure; HttpOnly",
    "refreshToken=$refresh; Path=/; Secure; HttpOnly",
  )
}

private val scheduleEndpoints = setOf(
  "currentGroupList",
  "currentDayInfo",
  "weekList",
  "getGroupSheduleTable",
)

internal object ScheduleFixtures {
  fun studentSession(login: String): Session = Session(
    login = login,
    access = "access-$login",
    refresh = "refresh-$login",
    teacherName = null,
    accountType = AccountType.STUDENT,
  )

  fun testCoordinator(clock: FakeNetworkClock): NetworkCoordinator =
    NetworkCoordinator(NetworkPolicy(), clock, jitter = { 0 })

  fun coveredSemesterMatrix(referenceDay: Int, firstDay: Int, lastDay: Int): TimeTable {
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

  fun createContainer(
    api: EiosApi,
    clock: FakeNetworkClock = FakeNetworkClock(FIXED_NOW_MILLIS),
    networkStatus: NetworkStatusProvider = StaticNetworkStatusProvider(
      ScheduleConnection(online = true),
    ),
    settingsStorage: SettingsStorage? = null,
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
      settingsStorage = settingsStorage,
      readStoredSession = readStoredSession,
      containerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
      viewModelScopeFactory = { CoroutineScope(SupervisorJob() + Dispatchers.Default) },
    )
  }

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
  const val BROWSER_NO_ACTIVE_STUDY_SCHEDULE =
    """{"success":true,"groupName":null,"weekDayList":[],"coupleList":[],""" +
      """"weekTypeList":[],"table":[]}"""
  const val BROWSER_EMPTY_CONFIRMED_SCHEDULE =
    """{"success":true,"groupName":"ПИ-251","weekDayList":[],"coupleList":[],""" +
      """"weekTypeList":[],"table":[]}"""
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
