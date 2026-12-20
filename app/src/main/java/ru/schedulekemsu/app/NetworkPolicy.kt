package ru.schedulekemsu.app

import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// Client defaults only. Server Retry-After is independent of maxClientBackoff.
internal data class NetworkPolicy(
    val maxConcurrentRequests: Int = 2,
    val maxBackgroundRequests: Int = 1,
    val scheduleSyncInterval: Duration = 1.hours,
    val relatedScheduleSyncInterval: Duration = 24.hours,
    val profileSyncInterval: Duration = 24.hours,
    val directorySyncInterval: Duration = 24.hours,
    val backgroundStartSpacing: Duration = 1.seconds,
    val prefetchCycleInterval: Duration = 15.minutes,
    val prefetchRequestsPerCycle: Int = 10,
    val prefetchRequestsPerDay: Int = 50,
    val maxSafeGetRetries: Int = 1,
    val rateLimitFallback: Duration = 60.seconds,
    val initialServerBackoff: Duration = 30.seconds,
    val maxClientBackoff: Duration = 15.minutes,
    val transportFailureThreshold: Int = 3,
    val transportFailureWindow: Duration = 60.seconds,
    val localLogCapacity: Int = 500,
    val localLogRetention: Duration = 7.days
) {
    // POST and token renewal must never be replayed automatically.
    val maxPostRetries: Int = 0
    val maxRefreshRetries: Int = 0

    init {
        require(maxConcurrentRequests > 0 && maxBackgroundRequests in 1..maxConcurrentRequests)
        require(prefetchRequestsPerCycle in 1..prefetchRequestsPerDay)
        require(maxSafeGetRetries >= 0 && transportFailureThreshold > 0 && localLogCapacity > 0)
        require(initialServerBackoff <= maxClientBackoff)
        require(listOf(
            scheduleSyncInterval, relatedScheduleSyncInterval, profileSyncInterval, directorySyncInterval,
            backgroundStartSpacing,
            prefetchCycleInterval, rateLimitFallback, initialServerBackoff, maxClientBackoff,
            transportFailureWindow, localLogRetention
        ).all { it.isFinite() && it.isPositive() })
    }
}

// Lower ranks go first. Personal sync outranks optional related schedule downloads.
internal enum class NetworkPriority(val rank: Int) {
    AUTH(0), INTERACTIVE(1), SYNC(2), PREFETCH(3)
}

// Independent of priority. A refresh can serve either an interactive or a background read.
internal enum class NetworkOperation {
    LOGIN, TWO_FACTOR, TOKEN_REFRESH, PROFILE, PHOTO, OWN_GROUPS, DIRECTORY, CALENDAR,
    PERSONAL_SCHEDULE, GROUP_SCHEDULE, TEACHER_SCHEDULE, ROOM_SCHEDULE, RELATED_SCHEDULE, OTHER
}
