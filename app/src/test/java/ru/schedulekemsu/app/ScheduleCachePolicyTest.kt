package ru.schedulekemsu.app

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.hours

internal class ScheduleCachePolicyTest : EiosApiTestSupport() {
    private fun table(kind: ScheduleKind, personal: Boolean, receivedAt: Long?) = TimeTable(
        ScheduleSnapshot(
            id = 1,
            name = "Test",
            kind = kind,
            week = Week.ODD,
            body = JsonObject(emptyMap()),
            savedAt = "",
            personal = personal,
            receivedAt = receivedAt
        ),
        emptyList()
    )

    @Test
    fun repositoryUsesInjectedClockAndPolicyForScheduleFreshness() {
        val clock = FakeNetworkClock(1_000_000L)
        val policy = NetworkPolicy(scheduleSyncInterval = 1.hours, relatedScheduleSyncInterval = 24.hours)
        val repository = ScheduleRepository(testApi { error("No network expected") }, policy = policy, clock = clock)
        val personal = table(ScheduleKind.GROUP, personal = true, receivedAt = clock.epochMillis())
        val related = table(ScheduleKind.TEACHER, personal = false, receivedAt = clock.epochMillis())

        assertFalse(repository.shouldRefreshPersonalSchedule(listOf(personal)))
        assertFalse(repository.shouldRefreshRelatedSchedule(related))

        clock.advanceBy(1.hours)

        assertTrue(repository.shouldRefreshPersonalSchedule(listOf(personal)))
        assertFalse(repository.shouldRefreshRelatedSchedule(related))
        assertTrue(repository.shouldRefreshRelatedSchedule(related, force = true))
    }

    @Test
    fun missingScheduleDataAndMissingTimestampsRequireRefresh() {
        val clock = FakeNetworkClock(1_000_000L)
        val repository = ScheduleRepository(testApi { error("No network expected") }, clock = clock)
        val personalWithoutTimestamp = table(ScheduleKind.GROUP, personal = true, receivedAt = null)
        val relatedWithoutTimestamp = table(ScheduleKind.TEACHER, personal = false, receivedAt = null)

        assertTrue(repository.shouldRefreshPersonalSchedule(emptyList()))
        assertTrue(repository.shouldRefreshPersonalSchedule(listOf(personalWithoutTimestamp)))
        assertTrue(repository.shouldRefreshRelatedSchedule(relatedWithoutTimestamp))
        assertTrue(repository.shouldRefreshPersonalSchedule(listOf(personalWithoutTimestamp), force = true))
    }

    @Test
    fun reopeningUsesTtlOnlyForCoveredDaysAndLeavesGapsToDayLoader() {
        val clock = FakeNetworkClock(1_000_000L)
        val repository = ScheduleRepository(testApi { error("Unexpected request") },
            policy = NetworkPolicy(relatedScheduleSyncInterval = 24.hours), clock = clock)
        val monday = mondayOf(20801)
        val snapshot = table(ScheduleKind.TEACHER, false, clock.epochMillis()).snapshot.copy(
            referenceDay = monday, referenceWeek = 1, storedPeriodKey = "browser:$monday",
            firstDay = monday, lastDay = monday + 6
        )
        val cached = TimeTable(snapshot, listOf(ScheduleDay("Пн", emptyList(), 1)))
        val calendar = LocalAcademicCalendar(null, emptyMap())
        assertFalse(repository.shouldRefreshOnOpen(cached, monday, calendar))
        assertTrue(repository.shouldRefreshRelatedSchedule(cached, force = true))
        clock.advanceBy(25.hours)
        assertTrue(repository.shouldRefreshOnOpen(cached, monday, calendar))
        assertFalse(repository.shouldRefreshOnOpen(cached, monday + 7, calendar))
        assertFalse(repository.shouldRefreshOnOpen(cached, monday + 1, calendar))
    }
}
