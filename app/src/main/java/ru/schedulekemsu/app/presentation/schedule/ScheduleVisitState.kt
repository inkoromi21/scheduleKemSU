package ru.schedulekemsu.app.presentation.schedule

import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.TimeTable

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
