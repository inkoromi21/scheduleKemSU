package ru.schedulekemsu.app

import kotlin.time.Duration
import kotlin.time.TestTimeSource

internal class FakeNetworkClock(var wallTimeMillis: Long = 0L) : NetworkClock {
    override val monotonic = TestTimeSource()
    private val start = monotonic.markNow()
    override fun epochMillis(): Long = wallTimeMillis

    fun advanceBy(duration: Duration) {
        require(duration.isFinite() && !duration.isNegative())
        val elapsed = start.elapsedNow()
        val deltaMillis = (elapsed + duration).inWholeMilliseconds - elapsed.inWholeMilliseconds
        val next = Math.addExact(wallTimeMillis, deltaMillis)
        monotonic += duration
        wallTimeMillis = next
    }
}
