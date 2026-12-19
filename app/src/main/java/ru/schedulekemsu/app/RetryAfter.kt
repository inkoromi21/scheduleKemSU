package ru.schedulekemsu.app

import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

internal fun addMillis(start: Long, delay: Long): Long =
    if (start > Long.MAX_VALUE - delay) Long.MAX_VALUE else start + delay

internal fun remainingMillis(end: Long, start: Long): Long = when {
    end <= start -> 0
    start < 0 && end > Long.MAX_VALUE + start -> Long.MAX_VALUE
    else -> end - start
}

// HTTP-date includes the two obsolete wire formats. Use GMT even for asctime (no zone).
internal object RetryAfter {
    private val standard = Regex("[A-Za-z]{3}, [0-9]{2} [A-Za-z]{3} [0-9]{4} [0-9]{2}:[0-9]{2}:[0-9]{2} GMT")
    private val obsolete = Regex("[A-Za-z]+, [0-9]{2}-[A-Za-z]{3}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2} GMT")
    private val asctime = Regex("[A-Za-z]{3} [A-Za-z]{3} [ 0-9][0-9] [0-9]{2}:[0-9]{2}:[0-9]{2} [0-9]{4}")

    fun millis(http: NetworkHttpInfo, now: Long): Long? {
        val value = http.retryAfter?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (value.all { it in '0'..'9' }) {
            val seconds = value.toLongOrNull() ?: return Long.MAX_VALUE
            return if (seconds > Long.MAX_VALUE / 1000) Long.MAX_VALUE else seconds * 1000
        }
        val origin = http.serverDate?.trim()?.let { date(it, now) } ?: now
        return remainingMillis(date(value, origin) ?: return null, origin)
    }

    private fun date(value: String, reference: Long): Long? {
        val pattern = when {
            standard.matches(value) -> "EEE, dd MMM yyyy HH:mm:ss 'GMT'"
            obsolete.matches(value) -> "EEEE, dd-MMM-yy HH:mm:ss 'GMT'"
            asctime.matches(value) -> "EEE MMM d HH:mm:ss yyyy"
            else -> return null
        }
        val parser = SimpleDateFormat(pattern, Locale.US).apply {
            isLenient = false
            timeZone = TimeZone.getTimeZone("GMT")
            if ("-yy " in pattern) {
                val pivot = Calendar.getInstance(timeZone, Locale.US)
                pivot.timeInMillis = reference
                pivot.add(Calendar.YEAR, -50)
                set2DigitYearStart(pivot.time)
            }
        }
        val position = ParsePosition(0)
        return parser.parse(value, position)?.time?.takeIf { position.index == value.length }
    }
}
