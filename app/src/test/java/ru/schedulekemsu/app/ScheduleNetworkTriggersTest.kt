package ru.schedulekemsu.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.presentation.schedule.ScheduleSection

internal class ScheduleNetworkTriggersTest {
    private class Recorder {
        val events = mutableListOf<String>()
        var scheduleSyncs = 0
        var profileRefreshes = 0
        var immediateProfileRefreshes = 0

        val triggers = ScheduleNetworkTriggers(
            synchronizeSchedule = {
                scheduleSyncs++
                events += "schedule"
            },
            refreshProfile = { immediate ->
                profileRefreshes++
                if (immediate) immediateProfileRefreshes++
                events += if (immediate) "profile:immediate" else "profile"
            }
        )
    }

    @Test
    fun screenStoppedStartsNoNetworkWork() {
        val recorder = Recorder()

        recorder.triggers.onScreenStopped()

        assertTrue(recorder.events.isEmpty())
        assertEquals(0, recorder.scheduleSyncs)
        assertEquals(0, recorder.profileRefreshes)
    }

    @Test
    fun screenStartedSyncsOnlyPersonalScheduleWithoutDirectoryWarmupOrProfileRefresh() {
        val recorder = Recorder()

        recorder.triggers.onScreenStarted()

        assertEquals(listOf("schedule"), recorder.events)
        assertEquals(0, recorder.profileRefreshes)
    }

    @Test
    fun loginLoadsScheduleAndProfileWithoutDirectoryWarmup() {
        val recorder = Recorder()

        recorder.triggers.onLogin()

        assertEquals(listOf("schedule", "profile"), recorder.events)
        assertEquals(1, recorder.scheduleSyncs)
        assertEquals(1, recorder.profileRefreshes)
        assertEquals(0, recorder.immediateProfileRefreshes)
    }

    @Test
    fun scheduleSynchronizationDoesNotPrefetchRelatedSchedules() {
        val recorder = Recorder()

        recorder.triggers.onScheduleSynchronized()

        assertTrue(recorder.events.isEmpty())
        assertEquals(0, recorder.profileRefreshes)
    }

    @Test
    fun manualScheduleRefreshDoesNotRefreshProfile() {
        val recorder = Recorder()

        recorder.triggers.onManualScheduleRefreshFinished()

        assertTrue(recorder.events.isEmpty())
        assertEquals(0, recorder.profileRefreshes)
    }

    @Test
    fun reconnectInProfileRefreshesProfileOnceAndSyncsOnce() {
        val recorder = Recorder()

        recorder.triggers.onReconnect(
            online = true,
            hasSession = true,
            section = ScheduleSection.PROFILE
        )

        assertEquals(listOf("profile:immediate", "schedule"), recorder.events)
        assertEquals(1, recorder.profileRefreshes)
        assertEquals(1, recorder.scheduleSyncs)
    }

    @Test
    fun reconnectOutsideProfileRefreshesScheduleWithoutProfileRefresh() {
        val recorder = Recorder()

        recorder.triggers.onReconnect(
            online = true,
            hasSession = true,
            section = ScheduleSection.OWN
        )

        assertEquals(listOf("schedule"), recorder.events)
        assertEquals(0, recorder.profileRefreshes)
        assertEquals(1, recorder.scheduleSyncs)
    }

    @Test
    fun reconnectDoesNothingWhenOfflineOrWithoutSession() {
        val offline = Recorder()
        offline.triggers.onReconnect(
            online = false,
            hasSession = true,
            section = ScheduleSection.PROFILE
        )
        assertTrue(offline.events.isEmpty())

        val signedOut = Recorder()
        signedOut.triggers.onReconnect(
            online = true,
            hasSession = false,
            section = ScheduleSection.PROFILE
        )
        assertTrue(signedOut.events.isEmpty())
    }
}
