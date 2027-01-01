package ru.schedulekemsu.app.presentation.schedule.external

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.AcademicPeriod
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.EiosSessionManager
import ru.schedulekemsu.app.FakeNetworkClock
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.ObservedAcademicWeek
import ru.schedulekemsu.app.ScheduleConnection
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleNavigationRequest
import ru.schedulekemsu.app.ScheduleNavigationTarget
import ru.schedulekemsu.app.ScheduleVisitIds
import ru.schedulekemsu.app.Week
import ru.schedulekemsu.app.academicPeriod
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.data.network.StaticNetworkStatusProvider
import ru.schedulekemsu.app.di.AppContainer
import ru.schedulekemsu.app.domain.calendar.DayScheduleResult
import ru.schedulekemsu.app.domain.model.EiosAuthPhase
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.presentation.schedule.ScheduleDayUiState
import ru.schedulekemsu.app.presentation.schedule.ScheduleDisplay
import ru.schedulekemsu.app.presentation.schedule.ScheduleSection
import ru.schedulekemsu.app.presentation.schedule.own.OwnScheduleViewModel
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

internal class ExternalScheduleViewModelTest : EiosApiTestSupport() {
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
        ViewModelProvider(store, container.appSessionViewModelFactory)[
          AppSessionViewModel::class.java,
        ]
        val model = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
          OwnScheduleViewModel::class.java,
        ]
        model.onScreenStarted()
        model.awaitSchedule { it.hasSession && it.visibleSchedule != null && !it.sync.preparing }
        val initialRequests = groupRequests.get()

        // Returning to OwnRoute when already on own schedule must be a no-op.
        model.syncSectionFromNavigation(ScheduleSection.OWN)
        assertEquals(initialRequests, groupRequests.get())

        // Opening an already cached schedule via NavHost destination sync and returning from Profile
        // with the same visitId must not trigger extra network loads.
        val visitId = 42L
        val day = model.uiState.value.schedule.selectedDay
        model.setExternalVisible(true)
        val ids = ScheduleVisitIds()
        val external = container.open(store, ids.resolve(visitId), day)
        val opened = external.awaitVisit {
          it.openedSchedule?.key == GROUP_CHOICE.key && it.scheduleVisit?.id == visitId
        }
        assertEquals(visitId, opened.scheduleVisit?.id)
        assertTrue(ids.resolve() > visitId)
        val afterOpenRequests = groupRequests.get()

        external.cover(false)
        model.syncSectionFromNavigation(ScheduleSection.PROFILE)
        model.awaitSchedule { it.section == ScheduleSection.PROFILE }
        external.activate()
        val returned = external.awaitVisit {
          it.section == ScheduleSection.OWN &&
            it.scheduleVisit?.id == visitId
        }
        assertEquals(GROUP_CHOICE, returned.openedSchedule)
        assertEquals(afterOpenRequests, groupRequests.get())

        // Clicking a lesson participant emits a one-shot navigation request for NavController.
        external.dayActions.openLessonParticipant(
          source = GROUP_CHOICE,
          name = "Иванов И. И.",
          day = day,
          kind = ScheduleKind.TEACHER,
        )
        val navRequest = withTimeout(5_000L) { external.navigationRequests.first() }
        val openRequest = navRequest as ScheduleNavigationRequest.OpenSchedule
        assertEquals(77, openRequest.choice.id)
        assertEquals(ScheduleKind.TEACHER, openRequest.choice.kind)
        assertEquals(day, openRequest.day)
        external.selectDay(day + 1)
        external.awaitVisit { it.selectedDay == day + 1 }
        model.setExternalVisible(false)
        model.syncSectionFromNavigation(ScheduleSection.OWN)
        val personal = model.awaitSchedule { it.section == ScheduleSection.OWN }
        assertEquals(day, personal.selectedDay)
        assertEquals(GROUP_CHOICE.key, personal.visibleSchedule?.choice?.key)
        assertTrue(personal.manualRefreshes.isEmpty())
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

  private fun AppContainer.open(
    store: ViewModelStore,
    id: Long,
    day: Int,
    handle: SavedStateHandle = SavedStateHandle()
  ): ExternalScheduleViewModel {
    val factory = externalScheduleViewModelFactory(
      ScheduleNavigationTarget(GROUP_CHOICE, day, id),
      checkNotNull(authRepository.currentAccount()),
      handle,
    )
    return ViewModelProvider(store, factory)[ExternalScheduleViewModel::class.java].also {
      it.activate()
    }
  }

  private suspend fun ExternalScheduleViewModel.awaitVisit(
    predicate: (ScheduleDisplay) -> Boolean
  ) = withTimeout(5_000L) { uiState.first { it.active && predicate(it.schedule) }.schedule }

  @Test
  fun sameTargetRetainsSeparateDatesOfflineAndRestoresBeforeCoverage() = runBlocking {
    val requests = AtomicInteger()
    val api = testApi { req ->
      requests.incrementAndGet()
      req.reply(503, "{}")
    }
    val container =
      createContainer(
        api,
        networkStatus = StaticNetworkStatusProvider(ScheduleConnection(online = false)),
        readStoredSession = { studentSession("offline") }
      )
    val first = ViewModelStore()
    val second = ViewModelStore()
    try {
      val shell = ViewModelProvider(
        first,
        container.appSessionViewModelFactory
      )[AppSessionViewModel::class.java]
      withTimeout(5_000L) { shell.appState.first { it.ready && it.hasSession } }
      val day = mondayOf(kemerovoDay())
      val table = coveredSemesterMatrix(day, day, day + 6)
      assertTrue(
        container.cacheStore.seedLocalCache(
          listOf(table),
          LocalAcademicCalendar(
            checkNotNull(academicPeriod("semester:1", day, 1, listOf(1, 2))),
            emptyMap()
          )
        )
      )
      val handle = SavedStateHandle(mapOf(EXTERNAL_DAY to day + 1))
      val earlier = container.open(first, 1L, day, handle)
      val restored = earlier.awaitVisit { it.openingSchedules.isEmpty() }
      assertEquals(day + 1, restored.selectedDay)
      assertEquals(table, restored.schedule)
      val emptyDay = ScheduleDayUiState(restored, day + 1)
      assertTrue(emptyDay.result is DayScheduleResult.Covered)
      assertTrue(emptyDay.lessons.isEmpty())
      assertFalse(emptyDay.needsEnsure)
      earlier.selectDay(day + 2)
      earlier.cover(false)
      val later = container.open(second, 2L, day)
      assertEquals(day, later.awaitVisit { it.hasSession }.selectedDay)
      later.selectDay(day + 3)
      later.awaitVisit { it.selectedDay == day + 3 }
      second.clear()
      earlier.activate()
      val returned = earlier.awaitVisit { it.selectedDay == day + 2 }
      assertEquals(1L, returned.scheduleVisit?.id)
      assertEquals(day + 2, handle.get<Int>(EXTERNAL_DAY))
      assertEquals(table, returned.schedule)
      earlier.selectDay(kemerovoDay())
      earlier.awaitVisit { it.selectedDay == kemerovoDay() }
      assertEquals(0, requests.get())
      val original = checkNotNull(container.authRepository.currentAccount())
      container.authRepository.session = studentSession("offline")
      val repeated = checkNotNull(container.authRepository.currentAccount())
      assertTrue(original.sessionGeneration != repeated.sessionGeneration)
      withTimeout(5_000L) { earlier.uiState.first { !it.schedule.hasSession } }
      val replacement = container.open(second, 3L, day)
      replacement.awaitVisit { it.account == repeated }
      container.authRepository.session = studentSession("other")
      withTimeout(5_000L) { replacement.uiState.first { !it.schedule.hasSession } }
      assertNull(replacement.uiState.value.schedule.schedule)
    } finally {
      first.clear()
      second.clear()
      container.close()
    }
  }

  @Test
  fun sameKeyJobsBelongToTheirEntryAndCannotReleaseAnotherIndicator() = runBlocking {
    val refreshStarted = CompletableDeferred<Unit>()
    val releaseRefresh = CompletableDeferred<Unit>()
    val refreshCalls = AtomicInteger()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val api = testApi(coordinator = testCoordinator(clock)) { req ->
      when (req.url.encodedPath) {
        EiosApi.MOBILE_LOGIN_PATH -> req.reply(200, STUDENT_TOKENS)

        EiosSessionManager.PROFILE -> req.reply(200, STUDENT_PROFILE)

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
      readStoredSession = { studentSession("student-concurrent").withPasswordRejected() },
    )
    val store = ViewModelStore()
    val nested = ViewModelStore()
    try {
      val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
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

      val first = container.open(store, 11, anchorMonday)
      val second = container.open(nested, 12, anchorMonday)
      first.awaitVisit { it.schedule != null && it.openingSchedules.isEmpty() }
      second.awaitVisit { it.schedule != null && it.openingSchedules.isEmpty() }
      val account = container.authRepository.currentAccount()
      first.awaitVisit { it.authorization.phase == EiosAuthPhase.PASSWORD_REQUIRED }
      first.retry()
      withTimeout(5_000L) { shell.recoveryRequests.first() }
      assertEquals(0, refreshCalls.get())
      container.authRepository.reauthenticateWithPassword("updated-password")
      assertEquals(account, container.authRepository.currentAccount())
      second.activate()
      first.awaitVisit { it.authorization.phase == EiosAuthPhase.READY }
      withTimeout(5_000L) { refreshStarted.await() }
      first.awaitVisit { it.manualRefreshes.isNotEmpty() }
      assertTrue(second.uiState.value.schedule.manualRefreshes.isEmpty())
      second.retry()
      second.awaitVisit { it.manualRefreshes.isNotEmpty() }
      nested.clear()
      assertTrue(first.uiState.value.schedule.manualRefreshes.isNotEmpty())
      first.selectDay(anchorMonday + 1)
      first.awaitVisit { it.manualRefreshes.isEmpty() && it.selectedDay == anchorMonday + 1 }
      assertEquals(1, refreshCalls.get())
      shell.logout()
      releaseRefresh.complete(Unit)
      val closed = withTimeout(5_000L) { first.uiState.first { !it.schedule.hasSession } }
      assertNull(closed.schedule.schedule)
    } finally {
      releaseRefresh.complete(Unit)
      nested.clear()
      store.clear()
      container.close()
    }
  }

  @Test
  fun revokedAdmissionRejectsLateExternalRefreshAndRecoveryNotice() = runBlocking {
    val refreshEntered = CompletableDeferred<Unit>()
    val refreshRelease = CompletableDeferred<Unit>()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val api = testApi(coordinator = testCoordinator(clock)) { req ->
      when (req.url.encodedPath) {
        "/api/schedule/integration/currentDayInfo" -> req.reply(200, CURRENT_DAY_INFO)

        "/api/schedule/integration/weekList" -> req.reply(200, WEEK_LIST)

        "/api/schedule/integration/getGroupSheduleTable" -> {
          refreshEntered.complete(Unit)
          refreshRelease.await()
          req.reply(200, GROUP_RESPONSE)
        }

        else -> req.reply(503, "{}")
      }
    }
    val container = createContainer(
      api = api,
      clock = clock,
      readStoredSession = { studentSession("student-ext") },
    )
    val store = ViewModelStore()
    try {
      val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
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

      val visit = container.open(store, 21L, anchorMonday)
      visit.awaitVisit { it.schedule != null && it.openingSchedules.isEmpty() }

      visit.retry()
      withTimeout(5_000L) { refreshEntered.await() }

      // Switching day revokes the in-flight manual refresh for the old day.
      val nextDay = anchorMonday + 1
      visit.selectDay(nextDay)
      visit.awaitVisit { it.selectedDay == nextDay && it.manualRefreshes.isEmpty() }
      refreshRelease.complete(Unit)

      // Revoking session resets the visit and prevents recovery notices on the closed state.
      shell.logout()
      val closed = withTimeout(5_000L) { visit.uiState.first { !it.schedule.hasSession } }
      visit.showRecoveryNotice("Устаревшее сообщение")
      assertNull(closed.schedule.schedule)
      assertNull(visit.uiState.value.schedule.message)
    } finally {
      refreshRelease.complete(Unit)
      store.clear()
      container.close()
    }
  }

  @Test
  fun reconnectRefreshesStaleExternalCacheAndResumesDeferredManualRefresh() = runBlocking {
    val refreshCalls = AtomicInteger()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val networkStatus = object : NetworkStatusProvider {
      val state = MutableStateFlow(ScheduleConnection(online = false))
      override val connections = state

      override fun current(): ScheduleConnection = state.value
    }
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
      readStoredSession = { studentSession("student-ext-reconnect") },
    )
    val store = ViewModelStore()
    try {
      val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
      ]
      withTimeout(5_000L) { shell.appState.first { app -> app.ready && app.hasSession } }

      val anchorMonday = mondayOf(kemerovoDay(FIXED_NOW_MILLIS))
      val staleTable = coveredSemesterMatrix(anchorMonday, anchorMonday, anchorMonday + 6).let {
        it.snapshot.copy(
          personal = false,
          receivedAt = FIXED_NOW_MILLIS - 25.hours.inWholeMilliseconds,
        ).table()
      }
      container.cacheStore.seedLocalCache(
        listOf(staleTable),
        LocalAcademicCalendar(
          period = AcademicPeriod("2026-fall", anchorMonday, anchorMonday + 6, anchorMonday),
          observedWeeks = mapOf(anchorMonday to ObservedAcademicWeek(anchorMonday, 1, Week.ODD)),
        ),
      )

      val visit = container.open(store, 31L, anchorMonday)
      val offline = visit.awaitVisit {
        it.offline && it.schedule != null && it.openingSchedules.isEmpty()
      }
      assertEquals(0, refreshCalls.get())
      assertEquals(staleTable.snapshot.receivedAt, offline.schedule?.snapshot?.receivedAt)

      // Reconnecting while viewing a stale external cache refreshes it automatically once.
      networkStatus.state.value = ScheduleConnection(online = true)
      val refreshed = visit.awaitVisit {
        !it.offline &&
          refreshCalls.get() == 1 &&
          it.schedule?.snapshot?.receivedAt == FIXED_NOW_MILLIS
      }
      assertEquals(FIXED_NOW_MILLIS, refreshed.schedule?.snapshot?.receivedAt)

      // Defer a manual refresh under PASSWORD_REQUIRED, go offline as auth becomes READY,
      // then reconnect: the deferred manual refresh must survive and execute once.
      val existing = checkNotNull(container.authRepository.session)
      container.authRepository.session = existing.withPasswordRejected()
      val newVisit = container.open(ViewModelStore(), 32L, anchorMonday)
      val newStore = ViewModelStore()
      try {
        val deferredVisit = container.open(newStore, 33L, anchorMonday)
        deferredVisit.awaitVisit {
          it.authorization.phase == EiosAuthPhase.PASSWORD_REQUIRED &&
            it.openingSchedules.isEmpty()
        }
        container.cacheStore.seedLocalCache(
          listOf(staleTable),
          LocalAcademicCalendar(
            period = AcademicPeriod("2026-fall", anchorMonday, anchorMonday + 6, anchorMonday),
            observedWeeks = mapOf(anchorMonday to ObservedAcademicWeek(anchorMonday, 1, Week.ODD)),
          ),
        )
        deferredVisit.retry()
        withTimeout(5_000L) { shell.recoveryRequests.first() }
        val beforeRecovery = refreshCalls.get()

        networkStatus.state.value = ScheduleConnection(online = false)
        deferredVisit.awaitVisit { it.offline }
        container.authRepository.reauthenticateWithPassword("updated-password")
        deferredVisit.awaitVisit { it.authorization.phase == EiosAuthPhase.READY }
        assertEquals(beforeRecovery, refreshCalls.get())

        clock.advanceBy(2.minutes)
        networkStatus.state.value = ScheduleConnection(online = true)
        val resumed = deferredVisit.awaitVisit {
          !it.offline &&
            refreshCalls.get() > beforeRecovery &&
            it.manualRefreshes.isEmpty()
        }
        assertEquals(clock.epochMillis(), resumed.schedule?.snapshot?.receivedAt)
      } finally {
        newVisit.cover(false)
        newStore.clear()
      }
    } finally {
      store.clear()
      container.close()
    }
  }
}
