package ru.schedulekemsu.app

import org.junit.Assert.*
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal class NetworkPolicyTest {
    @Test
    fun clientDefaultsMatchTheApprovedLimits() {
        val policy = NetworkPolicy()
        assertEquals(2, policy.maxConcurrentRequests)
        assertEquals(1, policy.maxBackgroundRequests)
        assertEquals(1.hours, policy.scheduleSyncInterval)
        assertEquals(24.hours, policy.relatedScheduleSyncInterval)
        assertEquals(24.hours, policy.profileSyncInterval)
        assertEquals(24.hours, policy.directorySyncInterval)
        assertEquals(1.seconds, policy.backgroundStartSpacing)
        assertEquals(15.minutes, policy.prefetchCycleInterval)
        assertEquals(10, policy.prefetchRequestsPerCycle)
        assertEquals(50, policy.prefetchRequestsPerDay)
        assertEquals(500, policy.localLogCapacity)
        assertEquals(7.days, policy.localLogRetention)
    }

    @Test
    fun retryDefaultsKeepPostAndRefreshSeparateFromSafeReads() {
        val policy = NetworkPolicy()
        assertEquals(1, policy.maxSafeGetRetries)
        assertEquals(0, policy.maxPostRetries)
        assertEquals(0, policy.maxRefreshRetries)
        assertEquals(60.seconds, policy.rateLimitFallback)
        assertEquals(30.seconds, policy.initialServerBackoff)
        assertEquals(15.minutes, policy.maxClientBackoff)
        assertEquals(3, policy.transportFailureThreshold)
        assertEquals(60.seconds, policy.transportFailureWindow)
    }

    @Test
    fun invalidConfigurationsFailAtConstruction() {
        assertThrows(IllegalArgumentException::class.java) { NetworkPolicy(maxConcurrentRequests = 0) }
        assertThrows(IllegalArgumentException::class.java) { NetworkPolicy(maxBackgroundRequests = 3) }
        assertThrows(IllegalArgumentException::class.java) { NetworkPolicy(prefetchRequestsPerDay = 9) }
        assertThrows(IllegalArgumentException::class.java) { NetworkPolicy(maxSafeGetRetries = -1) }
        assertThrows(IllegalArgumentException::class.java) { NetworkPolicy(rateLimitFallback = Duration.INFINITE) }
        assertThrows(IllegalArgumentException::class.java) { NetworkPolicy(profileSyncInterval = Duration.ZERO) }
        assertThrows(IllegalArgumentException::class.java) { NetworkPolicy(relatedScheduleSyncInterval = Duration.ZERO) }
        assertThrows(IllegalArgumentException::class.java) { NetworkPolicy(initialServerBackoff = 16.minutes) }
    }

    @Test
    fun interactiveReadsAndSyncOutrankOptionalPrefetch() {
        assertTrue(NetworkPriority.AUTH.rank < NetworkPriority.INTERACTIVE.rank)
        assertTrue(NetworkPriority.INTERACTIVE.rank < NetworkPriority.SYNC.rank)
        assertTrue(NetworkPriority.SYNC.rank < NetworkPriority.PREFETCH.rank)
    }

    @Test
    fun fractionalAdvancesAccumulateWithoutLosingMilliseconds() {
        val clock = FakeNetworkClock()
        repeat(4) { clock.advanceBy(250.microseconds) }
        assertEquals(1L, clock.epochMillis())
    }

    @Test
    fun wallClockChangesDoNotAffectElapsedTime() {
        val clock = FakeNetworkClock(1_000L)
        val start = clock.monotonic.markNow()
        clock.advanceBy(15.minutes)
        assertEquals(901_000L, clock.epochMillis())
        clock.wallTimeMillis = 100L
        assertEquals(15.minutes, start.elapsedNow())
        clock.advanceBy(1.seconds)
        assertEquals(1_100L, clock.epochMillis())
        assertEquals(15.minutes + 1.seconds, start.elapsedNow())
        assertThrows(IllegalArgumentException::class.java) { clock.advanceBy((-1).seconds) }
        assertEquals(1_100L, clock.epochMillis())
    }
}
