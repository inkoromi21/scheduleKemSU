package ru.schedulekemsu.app

import kotlinx.coroutines.Job
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.domain.model.EiosAuthPhase
import ru.schedulekemsu.app.domain.model.EiosAuthState
import ru.schedulekemsu.app.presentation.schedule.PersonalSyncState
import ru.schedulekemsu.app.presentation.schedule.ScheduleDayRequest
import ru.schedulekemsu.app.presentation.schedule.ScheduleDisplay
import ru.schedulekemsu.app.presentation.schedule.ScheduleRefreshSlot
import ru.schedulekemsu.app.presentation.schedule.ScheduleSection
import ru.schedulekemsu.app.presentation.schedule.ScheduleVisit
import ru.schedulekemsu.app.presentation.schedule.operation.OwnedJobRegistry
import ru.schedulekemsu.app.presentation.schedule.withScheduleRefreshFinished

internal class ScheduleLoadingStateTest {
  private fun table(id: Int) = TimeTable(
    ScheduleSnapshot(
      id = id,
      name = "ПИ-$id",
      kind = ScheduleKind.GROUP,
      week = Week.ODD,
      body = JsonObject(emptyMap()),
      savedAt = ""
    ),
    emptyList()
  )

  private fun scheduleDisplay(
    table: TimeTable?,
    day: Int = 20_810,
    manualRefreshes: Map<Pair<ScheduleKind, Int>, ScheduleDayRequest> = emptyMap(),
    dayLoads: Map<Pair<ScheduleKind, Int>, ScheduleDayRequest> = emptyMap(),
    openingSchedules: Set<Pair<ScheduleKind, Int>> = emptySet(),
    dayLoadFailures: Set<ScheduleDayRequest> = emptySet(),
    refreshErrors: Set<Pair<ScheduleKind, Int>> = emptySet(),
    section: ScheduleSection = ScheduleSection.OWN,
    hasSession: Boolean = true,
    offline: Boolean = false,
    authorization: EiosAuthState = EiosAuthState(EiosAuthPhase.READY),
    cacheClearing: Boolean = false,
    logoutPending: Boolean = false,
    academicPeriod: AcademicPeriod? = null,
    observedWeeks: Map<Int, ObservedAcademicWeek> = emptyMap(),
    personalSyncActive: Boolean = false
  ) = ScheduleDisplay(
    hasSession = hasSession,
    section = section,
    schedule = table,
    scheduleVisit = table?.let { ScheduleVisit(1, day, it.choice) },
    manualRefreshes = manualRefreshes,
    dayLoads = dayLoads,
    openingSchedules = openingSchedules,
    dayLoadFailures = dayLoadFailures,
    refreshErrors = refreshErrors,
    offline = offline,
    authorization = authorization,
    cacheClearing = cacheClearing,
    logoutPending = logoutPending,
    academicPeriod = academicPeriod,
    observedWeeks = observedWeeks,
    sync = PersonalSyncState(
      owner = if (personalSyncActive) {
        Any()
      } else {
        null
      }
    )
  )

  @Test
  fun finishingRefreshClearsOnlyItsWeekAndLoadingState() {
    val key = table(1).choice.key
    val week = ScheduleDayRequest(key, mondayOf(20_810))
    val otherWeek = ScheduleDayRequest(key, mondayOf(20_810) + 7)
    val otherSchedule = table(2).choice.key
    val state = ScheduleDisplay(
      hasSession = true,
      scheduleVisit = ScheduleVisit(1, 20_810, table(1).choice),
      manualRefreshes = mapOf(key to week, otherSchedule to otherWeek),
      dayLoads = mapOf(key to week, otherSchedule to otherWeek)
    )

    val manualDone = state.withScheduleRefreshFinished(key, week, ScheduleRefreshSlot.MANUAL)
    assertTrue(key in manualDone.dayLoads)
    val finished = manualDone.withScheduleRefreshFinished(key, week, ScheduleRefreshSlot.DAY)

    assertFalse(key in finished.manualRefreshes)
    assertFalse(key in finished.dayLoads)
    assertTrue(otherSchedule in finished.dayLoads)
    assertTrue(otherSchedule in finished.manualRefreshes)
  }

  @Test
  fun finishingManualRefreshWithoutDayRequestClearsOnlyManualRefresh() {
    val key = table(1).choice.key
    val week = ScheduleDayRequest(key, mondayOf(20_810))
    val state = ScheduleDisplay(
      manualRefreshes = mapOf(key to week),
      dayLoads = mapOf(key to week)
    )

    val finished = state.withScheduleRefreshFinished(key, week, ScheduleRefreshSlot.MANUAL)

    assertFalse(key in finished.manualRefreshes)
    assertTrue(key in finished.dayLoads)
  }

  @Test
  fun staleRequestCannotRemoveNewRequestTokenOrJob() {
    val key = table(1).choice.key
    val oldToken = Any()
    val newToken = Any()
    val oldJob = Job()
    val newJob = Job()
    val registry = OwnedJobRegistry<Pair<ScheduleKind, Int>>()
    val target = ScheduleDayRequest(key, mondayOf(20_810))
    var state = ScheduleDisplay(
      hasSession = true,
      manualRefreshes = mapOf(key to target),
      dayLoads = mapOf(key to target),
    )
    registry.register(key, oldToken, oldJob) {
      state = state.withScheduleRefreshFinished(key, target, ScheduleRefreshSlot.MANUAL)
        .withScheduleRefreshFinished(key, target, ScheduleRefreshSlot.DAY)
    }
    registry.register(key, newToken, newJob) {}
    oldJob.complete()
    assertTrue(key in state.manualRefreshes)
    assertTrue(key in state.dayLoads)
    assertTrue(registry.isOwner(key, newToken))
    assertSame(newJob, registry.job(key))
    assertTrue(newJob.complete())
    assertFalse(registry.isOwner(key, newToken))
    assertNull(registry.job(key))
  }

  @Test
  fun missingDayWithoutActiveRequestDoesNotShowSkeletonButCanStartLoad() {
    val table = table(1)
    val key = table.choice.key
    val day = 20_810
    val state = scheduleDisplay(table, day = day)

    assertFalse(state.isLoadingForDay(day))
    assertTrue(state.needsEnsureForDay(day))
  }

  @Test
  fun failuresBlockOnlyTheirWeekNotAnotherWeekOrGlobalRefresh() {
    val table = table(1)
    val key = table.choice.key
    val day = 20_810
    val stateWithWeekFailure = scheduleDisplay(
      table,
      day = day,
      dayLoadFailures = setOf(ScheduleDayRequest(key, mondayOf(day) + 7)),
      refreshErrors = setOf(key)
    )

    assertFalse(stateWithWeekFailure.isLoadingForDay(day))
    assertTrue(stateWithWeekFailure.needsEnsureForDay(day))
    assertFalse(
      scheduleDisplay(
        table,
        day = day,
        dayLoadFailures = setOf(ScheduleDayRequest(key, mondayOf(day)))
      )
        .needsEnsureForDay(day)
    )
  }

  @Test
  fun activeLoadsAreWeekScopedAndShowSkeletonOnlyForTheirWeek() {
    val table = table(1)
    val key = table.choice.key
    val day = 20_810
    val thisWeek = ScheduleDayRequest(key, mondayOf(day))
    val otherWeek = ScheduleDayRequest(key, mondayOf(day) + 7)

    assertTrue(
      scheduleDisplay(table, day = day, dayLoads = mapOf(key to thisWeek)).isLoadingForDay(day)
    )
    assertTrue(
      scheduleDisplay(table, day = day, openingSchedules = setOf(key)).isLoadingForDay(day)
    )
    assertTrue(
      scheduleDisplay(
        table,
        day = day,
        manualRefreshes = mapOf(key to thisWeek)
      ).isLoadingForDay(day)
    )
    assertTrue(
      scheduleDisplay(table, day, manualRefreshes = mapOf(key to otherWeek)).needsEnsureForDay(day)
    )
    assertFalse(
      scheduleDisplay(table, day, manualRefreshes = mapOf(key to thisWeek)).needsEnsureForDay(day)
    )
    val otherWeekActive = scheduleDisplay(table, day = day, dayLoads = mapOf(key to otherWeek))
    assertFalse(otherWeekActive.isLoadingForDay(day))
    assertFalse(otherWeekActive.needsEnsureForDay(day))
  }

  @Test
  fun blockedOrFailedDayDoesNotShowSkeleton() {
    val table = table(1)
    val key = table.choice.key
    val day = 20_810
    val blocked = listOf(
      scheduleDisplay(table, day = day, offline = true),
      scheduleDisplay(
        table,
        day = day,
        authorization = EiosAuthState(EiosAuthPhase.PASSWORD_REQUIRED)
      ),
      scheduleDisplay(table, day = day, section = ScheduleSection.PROFILE),
      scheduleDisplay(table, day = day, cacheClearing = true),
      scheduleDisplay(table, day = day, logoutPending = true),
      scheduleDisplay(table, day = day, hasSession = false),
      scheduleDisplay(
        table,
        day = day,
        dayLoadFailures = setOf(ScheduleDayRequest(key, mondayOf(day)))
      ),
      scheduleDisplay(
        table,
        day = day,
        academicPeriod = AcademicPeriod(
          "p",
          day - 10,
          day - 1,
          day - 10
        )
      )
    )

    for (state in blocked) {
      assertFalse(state.isLoadingForDay(day))
    }
  }

  @Test
  fun initialPersonalLoadingRemainsSupported() {
    val state = ScheduleDisplay(hasSession = true, sync = PersonalSyncState(owner = Any()))

    assertTrue(state.isLoadingForDay(20_810))
  }

  private val anchorDay = 20_810
  private val weeks = (1..17).toList()
  private val period = checkNotNull(
    academicPeriod("weeks:${weeks.joinToString(",")}", anchorDay, 17, weeks)
  )
  private val observations = mapOf(anchorDay to ObservedAcademicWeek(anchorDay, 17, Week.ODD))

  private fun browserTable(
    referenceDay: Int = period.firstDay,
    referenceWeek: Int? = 1,
    week: Week? = Week.ODD
  ) = TimeTable(
    ScheduleSnapshot(
      id = 1,
      name = "ПИ-1",
      kind = ScheduleKind.GROUP,
      week = week,
      body = JsonObject(emptyMap()),
      savedAt = "",
      referenceDay = referenceDay,
      referenceWeek = referenceWeek,
      firstDay = mondayOf(referenceDay),
      lastDay = mondayOf(referenceDay) + 6,
      storedPeriodKey = "browser:${mondayOf(referenceDay)}"
    ),
    listOf(
      ScheduleDay(
        "Понедельник",
        listOf(
          Lesson(
            1,
            "08:30–10:00",
            Week.BOTH,
            "Математика",
            weeks = WeekRange.Bounded(1, 15),
          )
        ),
        1
      ),
      ScheduleDay("Вторник", emptyList(), 2)
    )
  )

  @Test
  fun localMatrixCoversPopulatedAndEmptyDaysWithoutAutoLoadingOrSkeleton() {
    val table = browserTable()
    val key = table.choice.key
    val populatedDay = period.firstDay + 21
    val emptyDay = period.firstDay + 105

    val populated =
      scheduleDisplay(
        table,
        day = populatedDay,
        academicPeriod = period,
        observedWeeks = observations
      )
    assertEquals(LocalAcademicCalendar(period, observations), populated.academicCalendar)
    assertFalse(populated.isLoadingForDay(populatedDay))
    assertFalse(populated.needsEnsureForDay(populatedDay))

    val empty =
      scheduleDisplay(
        table,
        day = emptyDay,
        academicPeriod = period,
        observedWeeks = observations
      )
    assertFalse(empty.isLoadingForDay(emptyDay))
    assertFalse(empty.needsEnsureForDay(emptyDay))

    val refreshing = scheduleDisplay(
      table,
      day = populatedDay,
      academicPeriod = period,
      observedWeeks = observations,
      manualRefreshes = mapOf(key to ScheduleDayRequest(key, mondayOf(populatedDay)))
    )
    assertFalse(refreshing.isLoadingForDay(populatedDay))
    assertFalse(refreshing.needsEnsureForDay(populatedDay))
  }

  @Test
  fun explicitlyLoadedEmptyDayIsAvailableButUncoveredDayLoadsOnceAndFailureBlocksRetry() {
    val table = browserTable(referenceWeek = null, week = null)
    val key = table.choice.key
    val emptyLoadedDay = period.firstDay + 1
    val missingDay = period.firstDay + 7
    val request = ScheduleDayRequest(key, mondayOf(missingDay))

    val empty = scheduleDisplay(table, day = emptyLoadedDay, academicPeriod = period)
    assertFalse(empty.isLoadingForDay(emptyLoadedDay))
    assertFalse(empty.needsEnsureForDay(emptyLoadedDay))

    val missing = scheduleDisplay(table, day = missingDay, academicPeriod = period)
    assertFalse(missing.isLoadingForDay(missingDay))
    assertTrue(missing.needsEnsureForDay(missingDay))

    val loading = scheduleDisplay(
      table,
      day = missingDay,
      academicPeriod = period,
      dayLoads = mapOf(key to request)
    )
    assertTrue(loading.isLoadingForDay(missingDay))
    assertFalse(loading.needsEnsureForDay(missingDay))

    val failed = scheduleDisplay(
      table,
      day = missingDay,
      academicPeriod = period,
      dayLoadFailures = setOf(request)
    )
    assertFalse(failed.isLoadingForDay(missingDay))
    assertFalse(failed.needsEnsureForDay(missingDay))
  }
}
