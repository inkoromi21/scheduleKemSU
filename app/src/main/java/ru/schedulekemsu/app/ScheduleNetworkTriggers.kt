package ru.schedulekemsu.app

import ru.schedulekemsu.app.presentation.schedule.ScheduleSection

internal class ScheduleNetworkTriggers(
    private val synchronizeSchedule: () -> Unit,
  private val refreshProfile: (immediate: Boolean) -> Unit = {}
) {
    fun onScreenStarted() {
        synchronizeSchedule()
    }

    fun onScreenStopped() = Unit

    fun onLogin() {
        synchronizeSchedule()
        refreshProfile(false)
    }

    fun onReconnect(online: Boolean, hasSession: Boolean, section: ScheduleSection) {
        if (!online || !hasSession) return
        if (section == ScheduleSection.PROFILE) refreshProfile(true)
        synchronizeSchedule()
    }

    fun onScheduleSynchronized() = Unit

    fun onManualScheduleRefreshFinished() = Unit
}
