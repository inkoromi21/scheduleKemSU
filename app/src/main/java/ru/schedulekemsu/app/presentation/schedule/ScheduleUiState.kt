package ru.schedulekemsu.app.presentation.schedule

import ru.schedulekemsu.app.AcademicPeriod
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosAuthState
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.ObservedAcademicWeek
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.academicWeekOn
import ru.schedulekemsu.app.domain.calendar.DayScheduleResult
import ru.schedulekemsu.app.domain.calendar.ScheduleDateQuery
import ru.schedulekemsu.app.domain.calendar.ScheduleRangeResult
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.matchesTeacher
import ru.schedulekemsu.app.mondayOf

/**
 * Independent immutable UI state for schedule display, date/week selection, loading indicators,
 * and refresh errors. Calendar coverage queries delegate exclusively to [ScheduleDateQuery].
 */
internal data class ScheduleUiState(
  val hasSession: Boolean = false,
  val busy: Boolean = false,
  val logoutPending: Boolean = false,
  val cacheClearing: Boolean = false,
  val account: AccountIdentity? = null,
  val section: ScheduleSection = ScheduleSection.OWN,
  val message: String? = null,
  val selectedDay: Int = kemerovoDay(),
  val schedule: TimeTable? = null,
  val saved: List<TimeTable> = emptyList(),
  val authorization: EiosAuthState = EiosAuthState(),
  val preparingSchedule: Boolean = false,
  val personalSyncActive: Boolean = false,
  val personalSyncOwner: Any? = null,
  val personalScheduleError: String? = null,
  val openedSchedule: Choice? = null,
  val scheduleVisit: ScheduleVisit? = null,
  val academicPeriod: AcademicPeriod? = null,
  val observedWeeks: Map<Int, ObservedAcademicWeek> = emptyMap(),
  val refreshMessages: Map<Pair<ScheduleKind, Int>, String> = emptyMap(),
  val dayMessages: Map<ScheduleDayRequest, String> = emptyMap(),
  val refreshErrors: Set<Pair<ScheduleKind, Int>> = emptySet(),
  val manualRefreshes: Map<Pair<ScheduleKind, Int>, ScheduleDayRequest> = emptyMap(),
  val openingSchedules: Set<Pair<ScheduleKind, Int>> = emptySet(),
  val dayLoadFailures: Set<ScheduleDayRequest> = emptySet(),
  val dayLoads: Map<Pair<ScheduleKind, Int>, ScheduleDayRequest> = emptyMap(),
  val offline: Boolean = false,
  val partialScheduleUpdate: Boolean = false,
  val savedSubgroups: Map<Int, Int> = emptyMap(),
) {
  val initialPersonalLoading: Boolean
    get() = hasSession &&
      section == ScheduleSection.OWN &&
      openedSchedule == null &&
      personalSyncActive &&
      visibleSchedule == null &&
      !authorization.phase.waitsForUser &&
      !offline &&
      personalScheduleError == null

  val personalSchedules: List<TimeTable>
    get() = when (account?.role) {
      AccountType.TEACHER -> {
        val personal = saved.firstOrNull { table ->
          table.snapshot.personal &&
            table.choice.kind == ScheduleKind.TEACHER &&
            account.teacherName?.let { name -> table.choice.name.matchesTeacher(name) } == true
        }
        listOfNotNull(personal)
      }

      else -> saved.filter { table ->
        table.choice.kind == ScheduleKind.GROUP && table.snapshot.personal
      }
    }

  val visibleSchedule: TimeTable?
    get() = schedule.takeIf { section == ScheduleSection.OWN }

  val refreshableSchedule: Choice?
    get() = openedSchedule ?: schedule?.choice

  val academicCalendar: LocalAcademicCalendar
    get() = LocalAcademicCalendar(academicPeriod, observedWeeks)

  val personalStudentTimetable: TimeTable?
    get() = schedule?.takeIf { table ->
      account?.role == AccountType.STUDENT &&
        section == ScheduleSection.OWN &&
        openedSchedule == null &&
        table.snapshot.personal &&
        table.choice.kind == ScheduleKind.GROUP
    }

  fun hasSameAccount(owner: AccountIdentity?): Boolean = account == owner

  /** Only a same-generation student refinement may retain the visit and pending work. */
  fun resolvesStudent(owner: AccountIdentity?): Boolean =
    account?.role == null && owner?.role == AccountType.STUDENT &&
      account?.matchesScheduleAccount(owner) == true

  fun withAccount(owner: AccountIdentity?): ScheduleUiState {
    if (hasSameAccount(owner)) {
      return this
    }
    if (resolvesStudent(owner)) {
      return copy(account = owner)
    }
    return copy(
      account = owner,
      selectedDay = kemerovoDay(),
      section = ScheduleSection.OWN,
      savedSubgroups = emptyMap(),
      saved = emptyList(),
      partialScheduleUpdate = false,
      academicPeriod = null,
      observedWeeks = emptyMap(),
      schedule = null,
      openedSchedule = null,
      scheduleVisit = null,
      refreshMessages = emptyMap(),
      dayMessages = emptyMap(),
      message = null,
      refreshErrors = emptySet(),
      dayLoadFailures = emptySet(),
      manualRefreshes = emptyMap(),
      dayLoads = emptyMap(),
      openingSchedules = emptySet(),
      personalSyncActive = false,
      personalSyncOwner = null,
      personalScheduleError = null,
    )
  }

  fun withSavedSchedules(tables: List<TimeTable>): ScheduleUiState {
    openedSchedule?.let { opened ->
      val selected = tables.firstOrNull { it.choice.key == opened.key } ?: schedule
      val available = if (selected != null && tables.none { it.choice.key == opened.key }) {
        tables + selected
      } else {
        tables
      }
      return copy(saved = available, schedule = selected)
    }
    val currentKey = schedule?.choice?.key
    val available = copy(saved = tables).personalSchedules
    val selected = available.firstOrNull { it.choice.key == currentKey } ?: available.firstOrNull()
    return copy(saved = tables, schedule = selected)
  }

  fun afterSynchronization(
    tables: List<TimeTable>,
    screenStarted: Boolean,
    owner: AccountIdentity? = null,
  ): ScheduleUiState {
    val updated = owner?.let { withAccount(it) } ?: this
    if (screenStarted && updated.visibleSchedule != null) {
      return updated
    }
    return updated.withSavedSchedules(tables)
  }

  fun withNavigationSection(section: ScheduleSection): ScheduleUiState =
    if (this.section == section) this else copy(section = section)

  fun withSelectedDay(day: Int): ScheduleUiState {
    val updatedVisit = scheduleVisit?.let { visit ->
      if (visit.selectedDay == day) visit else visit.copy(selectedDay = day)
    }
    return if (selectedDay == day && updatedVisit == scheduleVisit) {
      this
    } else {
      copy(selectedDay = day, scheduleVisit = updatedVisit)
    }
  }

  fun withScheduleVisitDay(visitId: Long, day: Int): ScheduleUiState {
    val visit = scheduleVisit ?: return this
    if (visit.id != visitId || (visit.selectedDay == day && selectedDay == day)) {
      return this
    }
    return copy(selectedDay = day, scheduleVisit = visit.copy(selectedDay = day))
  }

  fun daySchedule(day: Int = selectedDay): DayScheduleResult =
    ScheduleDateQuery.daySchedule(visibleSchedule, day, academicCalendar)

  fun weekSchedule(day: Int = selectedDay): ScheduleRangeResult =
    ScheduleDateQuery.weekSchedule(visibleSchedule, day, academicCalendar)

  fun isDayCovered(day: Int = selectedDay): Boolean = daySchedule(day) is DayScheduleResult.Covered

  fun academicWeek(day: Int = selectedDay): ObservedAcademicWeek? =
    visibleSchedule?.academicWeekOn(day, academicCalendar)

  fun isLoadingForDay(day: Int = selectedDay): Boolean {
    if (initialPersonalLoading) {
      return true
    }
    val key = refreshableSchedule?.key ?: return false
    val afterSemester = academicPeriod?.let { period -> day > period.lastDay } == true
    val missingDay = !afterSemester && !isDayCovered(day)
    if (!missingDay) {
      return false
    }
    val target = ScheduleDayRequest(key, mondayOf(day))
    return key in openingSchedules || dayLoads[key] == target || manualRefreshes[key] == target
  }

  fun needsEnsureForDay(day: Int = selectedDay): Boolean {
    if (!hasSession ||
      section != ScheduleSection.OWN ||
      offline ||
      authorization.phase.waitsForUser ||
      cacheClearing ||
      logoutPending
    ) {
      return false
    }
    val key = refreshableSchedule?.key ?: return false
    val afterSemester = academicPeriod?.let { period -> day > period.lastDay } == true
    if (afterSemester || isDayCovered(day)) {
      return false
    }
    val target = ScheduleDayRequest(key, mondayOf(day))
    return target !in dayLoadFailures &&
      key !in openingSchedules &&
      key !in dayLoads &&
      manualRefreshes[key] != target
  }
}

internal fun ScheduleUiState.withScheduleRefreshSlotStarted(
  key: Pair<ScheduleKind, Int>,
  target: ScheduleDayRequest,
  slot: ScheduleRefreshSlot,
  userRequested: Boolean,
): ScheduleUiState = when (slot) {
  ScheduleRefreshSlot.MANUAL -> copy(
    manualRefreshes = if (userRequested) {
      manualRefreshes + (key to target)
    } else {
      manualRefreshes - key
    },
  )

  ScheduleRefreshSlot.DAY -> copy(
    dayLoads = dayLoads + (key to target),
    dayLoadFailures = dayLoadFailures - target,
  )
}

internal fun ScheduleUiState.withScheduleRefreshFinished(
  key: Pair<ScheduleKind, Int>,
  target: ScheduleDayRequest,
  slot: ScheduleRefreshSlot,
): ScheduleUiState = when (slot) {
  ScheduleRefreshSlot.MANUAL -> if (manualRefreshes[key] == target) {
    copy(manualRefreshes = manualRefreshes - key)
  } else {
    this
  }

  ScheduleRefreshSlot.DAY -> if (dayLoads[key] == target) {
    copy(dayLoads = dayLoads - key)
  } else {
    this
  }
}

internal fun ScheduleUiState.withPersonalSyncFinished(owner: Any): ScheduleUiState =
  if (personalSyncOwner !== owner) {
    this
  } else {
    copy(personalSyncActive = false, personalSyncOwner = null)
  }

internal fun ScheduleUiState.withRefreshWarning(
  key: Pair<ScheduleKind, Int>,
  warning: String?,
): ScheduleUiState = if (warning == null) {
  copy(refreshErrors = refreshErrors - key, refreshMessages = refreshMessages - key)
} else {
  copy(refreshErrors = refreshErrors + key, refreshMessages = refreshMessages + (key to warning))
}

internal fun ScheduleUiState.withDayResult(
  target: ScheduleDayRequest,
  warning: String?,
): ScheduleUiState = if (warning == null) {
  copy(
    dayLoadFailures = dayLoadFailures - target,
    dayMessages = dayMessages - target,
    scheduleVisit = if (openedSchedule?.key == target.key) {
      scheduleVisit?.copy(cacheReadWarning = null)
    } else {
      scheduleVisit
    },
  )
} else {
  copy(
    dayLoadFailures = dayLoadFailures + target,
    dayMessages = dayMessages + (target to warning),
  )
}

internal fun ScheduleUiState.withScheduleFailure(
  target: ScheduleDayRequest,
  selectedDay: Int,
  slot: ScheduleRefreshSlot,
  warning: String,
): ScheduleUiState = when {
  refreshableSchedule?.key != target.key -> this

  !ScheduleDateQuery.isDayCovered(visibleSchedule, selectedDay, academicCalendar) ->
    withDayResult(target, warning)

  slot == ScheduleRefreshSlot.MANUAL -> withRefreshWarning(target.key, warning)

  else -> this
}
