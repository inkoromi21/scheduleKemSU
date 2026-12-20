package ru.schedulekemsu.app

import kotlin.time.Duration

internal class CacheFreshness(private val policy: NetworkPolicy) {
    fun isFresh(lastSuccess: Long?, now: Long, ttl: Duration): Boolean {
        if (lastSuccess == null) return false
        val elapsed = now - lastSuccess
        return elapsed >= 0 && elapsed < ttl.inWholeMilliseconds
    }

    fun shouldRefresh(
        force: Boolean,
        hasRequiredData: Boolean,
        lastSuccess: Long?,
        now: Long,
        ttl: Duration
    ): Boolean = force || !hasRequiredData || !isFresh(lastSuccess, now, ttl)

    fun personalSchedule(lastSuccess: Long?, now: Long): Boolean =
        isFresh(lastSuccess, now, policy.scheduleSyncInterval)

    fun relatedSchedule(lastSuccess: Long?, now: Long): Boolean =
        isFresh(lastSuccess, now, policy.relatedScheduleSyncInterval)

    fun profile(lastSuccess: Long?, now: Long): Boolean =
        isFresh(lastSuccess, now, policy.profileSyncInterval)

    fun directory(lastSuccess: Long?, now: Long): Boolean =
        isFresh(lastSuccess, now, policy.directorySyncInterval)

    fun calendarDay(confirmedDay: Int?, today: Int): Boolean = confirmedDay == today
}
