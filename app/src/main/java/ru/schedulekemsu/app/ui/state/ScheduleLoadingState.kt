package ru.schedulekemsu.app.ui.state

import ru.schedulekemsu.app.presentation.schedule.ScheduleUiState

internal fun ScheduleUiState.isScheduleLoading(selectedDay: Int): Boolean =
  isLoadingForDay(selectedDay)

internal fun ScheduleUiState.shouldEnsureScheduleDay(selectedDay: Int): Boolean =
  needsEnsureForDay(selectedDay)
