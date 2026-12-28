package ru.schedulekemsu.app.presentation.schedule

import ru.schedulekemsu.app.TimeTable

internal fun ScheduleDisplay.withOpenedSchedule(
  snapshot: TimeTable?,
  visit: ScheduleVisit,
): ScheduleDisplay = copy(
  saved = listOfNotNull(snapshot),
  sync = PersonalSyncState(),
  schedule = snapshot,
  message = null,
  selectedDay = visit.selectedDay ?: selectedDay,
  scheduleVisit = visit,
  dayMessages = dayMessages.filterKeys { it.key != visit.choice.key },
  dayLoadFailures = dayLoadFailures.filterNot { failure ->
    failure.key == visit.choice.key
  }.toSet(),
)
