package ru.schedulekemsu.app.presentation.schedule

import ru.schedulekemsu.app.Lesson
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.domain.calendar.DayScheduleResult
import ru.schedulekemsu.app.domain.calendar.ScheduleDateQuery
import ru.schedulekemsu.app.domain.calendar.academicWeekOn
import ru.schedulekemsu.app.domain.model.EiosAuthPhase
import ru.schedulekemsu.app.mergeTeacherDayLessons
import ru.schedulekemsu.app.mondayOf

/** One immutable rendering of the selected date, including an explicitly covered empty day. */
internal class ScheduleDayUiState(state: ScheduleDisplay, val day: Int) {
  val schedule = state.visibleSchedule
  val choice = state.refreshableSchedule
  private val key = choice?.key
  private val target = key?.let { ScheduleDayRequest(it, mondayOf(day)) }
  val result = ScheduleDateQuery.daySchedule(schedule, day, state.academicCalendar)
  val data = (result as? DayScheduleResult.Covered)?.data
  val academicWeek = schedule?.academicWeekOn(day, state.academicCalendar, data)
  val lessons: List<Lesson> = run {
    val subgroup = state.personalStudentTimetable?.choice?.id?.let(state.savedSubgroups::get)
    val visible = data?.lessons.orEmpty().filter {
      subgroup == null || it.audience.includesSubgroup(subgroup) != false
    }
    if (schedule?.choice?.kind == ScheduleKind.TEACHER) {
      visible.mergeTeacherDayLessons(data?.weekNumber, data?.parity)
    } else {
      visible
    }
  }

  val afterSemester = state.academicPeriod?.let { day > it.lastDay } == true
  val missing = !afterSemester && key != null && data == null
  private val checkingCache = key in state.openingSchedules
  val refreshing = key in state.manualRefreshes
  val loading = state.isLoadingForDay(day, missing)
  val needsEnsure = state.needsEnsureForDay(day, missing)
  val canRefresh = !afterSemester && state.hasSession && !state.offline && !state.busy &&
    !state.cacheClearing && !state.logoutPending &&
    (
      if (choice != null) {
        !checkingCache
      } else {
        !state.personalSyncActive
      }
      )
  val failed = target in state.dayLoadFailures
  val refreshFailed = key in state.refreshErrors
  val refreshWarning = if (refreshFailed) {
    state.refreshMessages[key] ?: "Не удалось обновить расписание."
  } else {
    null
  }
  val emptyWarning = when {
    lessons.isNotEmpty() -> null
    failed -> "Не удалось загрузить расписание на эту дату."
    refreshFailed -> "В сохранённом расписании занятий нет."
    else -> null
  }
  private val updating = refreshing ||
    (state.personalSyncActive && state.openedSchedule == null && !refreshFailed)
  private val passwordRequired = state.authorization.phase == EiosAuthPhase.PASSWORD_REQUIRED
  val statusWarning = passwordRequired || state.offline
  val status = when {
    state.authorization.phase.canOpenRecovery -> null
    passwordRequired -> "При обновлении расписания потребуется пароль ЭИОС."
    updating -> null
    state.offline && schedule == null -> "Нет интернета. Сохранённого расписания нет."
    state.offline -> "Нет интернета. Показаны сохранённые данные."
    refreshFailed -> refreshWarning
    schedule == null -> "Расписание ещё не загружено."
    else -> null
  }
  val partialUpdate = state.sync.partial && !updating &&
    state.section == ScheduleSection.OWN && state.openedSchedule == null
  val missingMessage = if (state.offline) {
    state.scheduleVisit?.cacheReadWarning ?: "Нет интернета. Расписание на эту дату не сохранено."
  } else {
    state.message ?: state.dayMessages[target] ?: state.scheduleVisit?.cacheReadWarning
      ?: "Не удалось загрузить расписание на выбранную дату."
  }
}
