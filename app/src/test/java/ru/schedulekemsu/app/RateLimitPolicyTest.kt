package ru.schedulekemsu.app

import org.junit.Assert.*
import org.junit.Test
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

internal class RateLimitPolicyTest {
    private val date = "Sun, 06 Nov 1994 08:49:37 GMT"
    private val epoch = 784111777000L

    @Test
    fun supportsThreeHttpDateFormsAndUsesServerClockEvenWithWrongDeviceTime() {
        val dates = listOf(
            "Sun, 06 Nov 1994 08:50:07 GMT",
            "Sunday, 06-Nov-94 08:50:07 GMT",
            "Sun Nov  6 08:50:07 1994"
        )
        for (value in dates) {
            assertEquals(30_000L, RetryAfter.millis(NetworkHttpInfo(429, value, date), epoch + 999_000))
            assertEquals(30_000L, RetryAfter.millis(NetworkHttpInfo(503, value, "bad"), epoch))
            assertEquals(0L, RetryAfter.millis(NetworkHttpInfo(429, date, value), epoch))
        }
    }

    @Test
    fun invalidSecondsDatesZeroAndOverflowAreSafe() {
        for (value in listOf(null, "", " ", "12.5", "+50", "-1", "12 seconds", "bad", "$date trailing",
            "Sun, 31 Feb 1994 08:50:07 GMT")) {
            assertNull(value, RetryAfter.millis(NetworkHttpInfo(429, value), epoch))
        }
        assertEquals(0L, RetryAfter.millis(NetworkHttpInfo(429, " 000 "), epoch))
        assertEquals(30_000L, RetryAfter.millis(NetworkHttpInfo(429, " 030 "), epoch))
        for (value in listOf(Long.MAX_VALUE.toString(), "9".repeat(90))) {
            assertEquals(Long.MAX_VALUE, RetryAfter.millis(NetworkHttpInfo(429, value), epoch))
        }
        assertEquals(Long.MAX_VALUE, addMillis(500, Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, remainingMillis(Long.MAX_VALUE, -1))
    }

    @Test
    fun zeroAndInvalidHeadersStillProtectApiAndOnlyClientDelayGetsJitter() {
        val clock = FakeNetworkClock()
        for ((value, seconds) in listOf(null to 60, "bad" to 60, "0" to 30, "30" to 30,
            "3600" to 3600, "86400" to 86400)) {
            val policy = RateLimitPolicy(NetworkPolicy(), clock, null) { 0 }
            val info = NetworkHttpInfo(429, value)
            policy.headers(NetworkTarget.API, info, RetryAfter.millis(info, 0))
            assertEquals(seconds * 1000L, policy.blocked(NetworkTarget.API)?.remainingMillis)
        }
        for (offset in listOf(-500L, 500L, Long.MAX_VALUE)) {
            val policy = RateLimitPolicy(NetworkPolicy(), clock, null) { offset }
            policy.headers(NetworkTarget.API, NetworkHttpInfo(503), null)
            assertTrue(policy.blocked(NetworkTarget.API)!!.remainingMillis in 30_000L..33_000L)
            policy.headers(NetworkTarget.API, NetworkHttpInfo(503), 86_400_000)
            assertEquals(86_400_000L, policy.blocked(NetworkTarget.API)?.remainingMillis)
        }
    }

    @Test
    fun monotonicDeadlineSurvivesWallClockChangesAndSaturatesOnDisk() {
        val clock = FakeNetworkClock(epoch)
        val policy = RateLimitPolicy(NetworkPolicy(), clock, null) { 0 }
        policy.headers(NetworkTarget.API, NetworkHttpInfo(429), 86_400_000)
        clock.wallTimeMillis += 2.days.inWholeMilliseconds
        clock.advanceBy(30.seconds)
        assertEquals(86_370_000L, policy.blocked(NetworkTarget.API)?.remainingMillis)
        policy.headers(NetworkTarget.API, NetworkHttpInfo(429), Long.MAX_VALUE)
        assertEquals(Long.MAX_VALUE, policy.takeChanges()[NetworkTarget.API]?.untilEpochMillis)
    }
}
