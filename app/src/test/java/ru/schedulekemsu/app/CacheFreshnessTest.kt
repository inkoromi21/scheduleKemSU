package ru.schedulekemsu.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

internal class CacheFreshnessTest {
    private val now = 1_000_000_000L
    private val freshness = CacheFreshness(NetworkPolicy())

    @Test
    fun freshWithinTtlAndStaleAtBoundary() {
        assertTrue(freshness.personalSchedule(now - 59.minutes.inWholeMilliseconds, now))
        assertFalse(freshness.personalSchedule(now - 1.hours.inWholeMilliseconds, now))
        assertFalse(freshness.personalSchedule(now - 2.hours.inWholeMilliseconds, now))
    }

    @Test
    fun missingDataOrTimestampRequiresRefresh() {
        assertFalse(freshness.personalSchedule(null, now))
        assertFalse(freshness.relatedSchedule(null, now))
        assertFalse(freshness.profile(null, now))
        assertFalse(freshness.directory(null, now))
        assertTrue(freshness.shouldRefresh(
            force = false,
            hasRequiredData = false,
            lastSuccess = now,
            now = now,
            ttl = 1.hours
        ))
    }

    @Test
    fun manualRefreshBypassesFreshCache() {
        assertFalse(freshness.shouldRefresh(
            force = false,
            hasRequiredData = true,
            lastSuccess = now,
            now = now,
            ttl = 1.hours
        ))
        assertTrue(freshness.shouldRefresh(
            force = true,
            hasRequiredData = true,
            lastSuccess = now,
            now = now,
            ttl = 1.hours
        ))
    }

    @Test
    fun approvedWindowsSeparatePersonalRelatedProfileAndDirectory() {
        assertTrue(freshness.personalSchedule(now - 30.minutes.inWholeMilliseconds, now))
        assertFalse(freshness.personalSchedule(now - 90.minutes.inWholeMilliseconds, now))
        assertTrue(freshness.relatedSchedule(now - 23.hours.inWholeMilliseconds, now))
        assertFalse(freshness.relatedSchedule(now - 24.hours.inWholeMilliseconds, now))
        assertTrue(freshness.profile(now - 23.hours.inWholeMilliseconds, now))
        assertFalse(freshness.profile(now - 24.hours.inWholeMilliseconds, now))
        assertTrue(freshness.directory(now - 23.hours.inWholeMilliseconds, now))
        assertFalse(freshness.directory(now - 24.hours.inWholeMilliseconds, now))
    }

    @Test
    fun negativeClockSkewIsTreatedAsStale() {
        assertFalse(freshness.personalSchedule(now + 1_000L, now))
    }

    @Test
    fun calendarBindingIsReusedOnlyOnSameKemerovoDay() {
        assertTrue(freshness.calendarDay(20_000, 20_000))
        assertFalse(freshness.calendarDay(20_000, 20_001))
        assertFalse(freshness.calendarDay(null, 20_000))
    }

    @Test
    fun customPolicyIntervalsAreUsed() {
        val custom = CacheFreshness(NetworkPolicy(
            scheduleSyncInterval = 5.minutes,
            relatedScheduleSyncInterval = 12.hours,
            profileSyncInterval = 6.hours,
            directorySyncInterval = 2.hours
        ))
        assertTrue(custom.personalSchedule(now - 4.minutes.inWholeMilliseconds, now))
        assertFalse(custom.personalSchedule(now - 6.minutes.inWholeMilliseconds, now))
        assertTrue(custom.relatedSchedule(now - 11.hours.inWholeMilliseconds, now))
        assertFalse(custom.relatedSchedule(now - 12.hours.inWholeMilliseconds, now))
        assertTrue(custom.profile(now - 5.hours.inWholeMilliseconds, now))
        assertFalse(custom.profile(now - 6.hours.inWholeMilliseconds, now))
        assertTrue(custom.directory(now - 1.hours.inWholeMilliseconds, now))
        assertFalse(custom.directory(now - 2.hours.inWholeMilliseconds, now))
    }
}
