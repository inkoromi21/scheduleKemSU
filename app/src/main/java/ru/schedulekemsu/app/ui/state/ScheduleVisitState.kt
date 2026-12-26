package ru.schedulekemsu.app.ui.state

import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.presentation.schedule.ScheduleUiState

internal fun ScheduleUiState.withOwnScheduleRestored(
  cachedSchedules: List<TimeTable>,
): ScheduleUiState {
  val own = copy(
    schedule = null,
    openedSchedule = null,
    message = null,
    scheduleVisit = null,
  )
  return own.withSavedSchedules(if (own.personalSchedules.isEmpty()) cachedSchedules else own.saved)
}

internal fun ScheduleUiState.withOpenedSchedule(
  choice: Choice,
  snapshot: TimeTable?,
  visit: ScheduleVisit,
): ScheduleUiState = copy(
  openedSchedule = choice,
  schedule = snapshot,
  message = null,
  selectedDay = visit.selectedDay ?: selectedDay,
  scheduleVisit = visit,
  dayMessages = dayMessages.filterKeys { it.key != choice.key },
  dayLoadFailures = dayLoadFailures.filterNot { failure -> failure.key == choice.key }.toSet(),
)
