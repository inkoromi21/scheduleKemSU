package ru.schedulekemsu.app.ui.state

import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.TimeTable

internal fun ScreenState.withClosedSchedule(cachedSchedules: List<TimeTable>): ScreenState {
    val previous = scheduleHistory.lastOrNull()
    val restored = withRestoredSchedule(previous, scheduleHistory.dropLast(1))
    return if (previous == null || (previous.choice == null && previous.table == null)) {
        restored.withSavedSchedules(if (restored.personalSchedules.isEmpty()) cachedSchedules else restored.saved)
    } else restored
}

internal fun ScreenState.withOwnScheduleRestored(cachedSchedules: List<TimeTable>): ScreenState {
    val previousOwn = scheduleHistory.firstOrNull { previous -> previous.choice == null }
    val own = withRestoredSchedule(previousOwn, emptyList())
    return if (previousOwn?.table != null) own
    else own.withSavedSchedules(if (own.personalSchedules.isEmpty()) cachedSchedules else own.saved)
}

internal fun ScreenState.scheduleHistoryForVisit(day: Int?): List<PreviousSchedule> =
    if (day == null) emptyList()
    else scheduleHistory + PreviousSchedule(openedSchedule, visibleSchedule, scheduleVisit)

internal fun ScreenState.withOpenedSchedule(
    choice: Choice,
    snapshot: TimeTable?,
    visit: ScheduleVisit,
    history: List<PreviousSchedule>
): ScreenState = copy(
    openedSchedule = choice,
    schedule = snapshot,
    message = null,
  selectedDay = visit.selectedDay ?: selectedDay,
    scheduleVisit = visit,
    scheduleHistory = history,
    scheduleSearchVisible = false,
    dayMessages = dayMessages.filterKeys { it.key != choice.key },
    dayLoadFailures = dayLoadFailures.filterNot { failure -> failure.key == choice.key }.toSet()
)
