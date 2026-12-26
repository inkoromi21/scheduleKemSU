package ru.schedulekemsu.app.ui.state

import ru.schedulekemsu.app.presentation.schedule.ScheduleUiState

internal data class AppUiState(
  val ready: Boolean,
  val hasSession: Boolean,
  val logoutPending: Boolean,
  val preparingSchedule: Boolean,
  val authStorageUnavailable: Boolean,
  val sessionBusy: Boolean = false,
  val sessionMessage: String? = null,
)

internal fun ScreenState.toAppUiState() = AppUiState(
  ready = ready,
  hasSession = hasSession,
  logoutPending = logoutPending,
  preparingSchedule = preparingSchedule,
  authStorageUnavailable = authStorageUnavailable,
  sessionBusy = busy,
  sessionMessage = message,
)

internal fun ScreenState.toScheduleUiState() = ScheduleUiState(
    hasSession = hasSession,
    busy = busy,
    logoutPending = logoutPending,
    cacheClearing = cacheClearing,
    accountType = accountType,
    teacherName = teacherName,
    section = section,
    message = message,
  selectedDay = selectedDay,
    schedule = schedule,
    saved = saved,
    authorization = authorization,
    preparingSchedule = preparingSchedule,
    personalSyncActive = personalSyncActive,
    personalScheduleError = personalScheduleError,
    openedSchedule = openedSchedule,
    scheduleVisit = scheduleVisit,
    scheduleHistory = scheduleHistory,
    academicPeriod = academicPeriod,
    observedWeeks = observedWeeks,
    refreshMessages = refreshMessages, dayMessages = dayMessages,
    refreshErrors = refreshErrors,
    manualRefreshes = manualRefreshes,
    openingSchedules = openingSchedules,
    dayLoadFailures = dayLoadFailures,
    dayLoads = dayLoads,
    offline = offline,
    partialScheduleUpdate = partialScheduleUpdate,
    savedSubgroups = savedSubgroups
)
