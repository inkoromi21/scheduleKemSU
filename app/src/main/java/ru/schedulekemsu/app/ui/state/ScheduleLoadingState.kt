package ru.schedulekemsu.app.ui.state

import ru.schedulekemsu.app.lessonsOn
import ru.schedulekemsu.app.mondayOf

internal fun ScheduleUiState.isScheduleLoading(selectedDay: Int): Boolean {
    if (initialPersonalLoading) return true
    val key = refreshableSchedule?.key ?: return false
    val afterSemester = academicPeriod?.let { selectedDay > it.lastDay } == true
    val missingDay = !afterSemester && visibleSchedule?.lessonsOn(selectedDay, academicPeriod) == null
    if (!missingDay) return false
    val target = ScheduleDayRequest(key, mondayOf(selectedDay))
    return key in openingSchedules || dayLoads[key] == target || manualRefreshes[key] == target
}

internal fun ScheduleUiState.shouldEnsureScheduleDay(selectedDay: Int): Boolean {
    if (!hasSession || section != ScheduleSection.OWN || scheduleSearchVisible || offline ||
        authorization.phase.waitsForUser || cacheClearing || logoutPending
    ) return false
    val key = refreshableSchedule?.key ?: return false
    if (academicPeriod?.let { selectedDay > it.lastDay } == true ||
        visibleSchedule?.lessonsOn(selectedDay, academicPeriod) != null
    ) return false
    val target = ScheduleDayRequest(key, mondayOf(selectedDay))
    return target !in dayLoadFailures && key !in openingSchedules && key !in dayLoads && key !in manualRefreshes
}
