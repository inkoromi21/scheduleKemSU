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
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.matchesTeacher
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.ui.state.PreviousSchedule
import ru.schedulekemsu.app.ui.state.ScheduleDayRequest
import ru.schedulekemsu.app.ui.state.ScheduleSection
import ru.schedulekemsu.app.ui.state.ScheduleVisit

/**
 * Independent immutable UI state for schedule display, date/week selection, loading indicators,
 * and refresh errors. Calendar coverage queries delegate exclusively to [ScheduleDateQuery].
 */
internal data class ScheduleUiState(
  val hasSession: Boolean = false,
  val busy: Boolean = false,
  val logoutPending: Boolean = false,
  val cacheClearing: Boolean = false,
  val accountType: AccountType? = null,
  val teacherName: String? = null,
  val section: ScheduleSection = ScheduleSection.OWN,
  val message: String? = null,
  val scheduleSearchVisible: Boolean = false,
  val selectedDay: Int = kemerovoDay(),
  val schedule: TimeTable? = null,
  val saved: List<TimeTable> = emptyList(),
  val authorization: EiosAuthState = EiosAuthState(),
  val preparingSchedule: Boolean = false,
  val personalSyncActive: Boolean = false,
  val personalScheduleError: String? = null,
  val openedSchedule: Choice? = null,
  val scheduleVisit: ScheduleVisit? = null,
  val scheduleHistory: List<PreviousSchedule> = emptyList(),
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
  val subgroupWrites: Set<Int> = emptySet(),
  val subgroupMessage: String? = null,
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
    get() = when (accountType) {
      AccountType.TEACHER -> {
        val personal = saved.firstOrNull { table ->
          table.snapshot.personal &&
            table.choice.kind == ScheduleKind.TEACHER &&
            teacherName?.let { name -> table.choice.name.matchesTeacher(name) } == true
        }
        listOfNotNull(personal)
      }

      else -> saved.filter { table ->
        table.choice.kind == ScheduleKind.GROUP && table.snapshot.personal
      }
    }

  val showScheduleSearch: Boolean
    get() = section == ScheduleSection.OWN && scheduleSearchVisible

  val visibleSchedule: TimeTable?
    get() = schedule.takeIf { section == ScheduleSection.OWN }

  val refreshableSchedule: Choice?
    get() = openedSchedule ?: schedule?.choice

  val academicCalendar: LocalAcademicCalendar
    get() = LocalAcademicCalendar(academicPeriod, observedWeeks)

  val personalStudentTimetable: TimeTable?
    get() = schedule?.takeIf { table ->
      accountType == AccountType.STUDENT &&
        section == ScheduleSection.OWN &&
        openedSchedule == null &&
        table.snapshot.personal &&
        table.choice.kind == ScheduleKind.GROUP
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
      scheduleSearchVisible ||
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
