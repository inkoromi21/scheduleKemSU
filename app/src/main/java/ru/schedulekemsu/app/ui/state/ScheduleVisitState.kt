package ru.schedulekemsu.app.ui.state

import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.presentation.schedule.ScheduleUiState

internal fun ScheduleUiState.withClosedSchedule(cachedSchedules: List<TimeTable>): ScheduleUiState {
    val previous = scheduleHistory.lastOrNull()
    val restored = withRestoredSchedule(previous, scheduleHistory.dropLast(1))
    return if (previous == null || (previous.choice == null && previous.table == null)) {
        restored.withSavedSchedules(if (restored.personalSchedules.isEmpty()) cachedSchedules else restored.saved)
    } else restored
}

internal fun ScheduleUiState.withOwnScheduleRestored(
  cachedSchedules: List<TimeTable>,
): ScheduleUiState {
    val previousOwn = scheduleHistory.firstOrNull { previous -> previous.choice == null }
    val own = withRestoredSchedule(previousOwn, emptyList())
    return if (previousOwn?.table != null) own
    else own.withSavedSchedules(if (own.personalSchedules.isEmpty()) cachedSchedules else own.saved)
}

internal fun ScheduleUiState.scheduleHistoryForVisit(day: Int?): List<PreviousSchedule> =
    if (day == null) emptyList()
    else scheduleHistory + PreviousSchedule(openedSchedule, visibleSchedule, scheduleVisit)

internal fun ScheduleUiState.withOpenedSchedule(
    choice: Choice,
    snapshot: TimeTable?,
    visit: ScheduleVisit,
    history: List<PreviousSchedule>
): ScheduleUiState = copy(
    openedSchedule = choice,
    schedule = snapshot,
    message = null,
  selectedDay = visit.selectedDay ?: selectedDay,
    scheduleVisit = visit,
    scheduleHistory = history,
    dayMessages = dayMessages.filterKeys { it.key != choice.key },
    dayLoadFailures = dayLoadFailures.filterNot { failure -> failure.key == choice.key }.toSet()
)
