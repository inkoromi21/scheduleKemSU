package ru.schedulekemsu.app

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private const val MILLIS_PER_DAY = 86_400_000L
internal val lessonTimeRange = Regex("^\\s*(\\d{1,2}:\\d{2})\\s*[-–—−]\\s*(\\d{1,2}:\\d{2})\\s*$")
private val kemerovoTime = TimeZone.getTimeZone("Asia/Novokuznetsk")
private val utc = TimeZone.getTimeZone("UTC")
private val russian = Locale.forLanguageTag("ru")

internal fun kemerovoDay(now: Long = System.currentTimeMillis()): Int =
    Math.floorDiv(now + kemerovoTime.getOffset(now), MILLIS_PER_DAY).toInt()

internal fun lessonProgressAt(day: Int, time: String?, now: Long): Float? {
    if (day != kemerovoDay(now)) return null
    val range = time?.let(lessonTimeRange::matchEntire) ?: return null
    fun minuteOfDay(value: String): Int? {
        val (hours, minutes) = value.split(':').map(String::toInt)
        return (hours * 60 + minutes).takeIf { hours in 0..23 && minutes in 0..59 }
    }
    val start = minuteOfDay(range.groupValues[1]) ?: return null
    val end = minuteOfDay(range.groupValues[2]) ?: return null
    val localMinute = Math.floorMod(now + kemerovoTime.getOffset(now), MILLIS_PER_DAY) / 60_000.0
    if (localMinute < start || localMinute >= end) return null
    return ((localMinute - start) / (end - start)).toFloat()
}

internal fun weekdayIndex(day: Int): Int = Math.floorMod(day + 3, 7)

internal fun mondayOf(day: Int): Int = day - weekdayIndex(day)

internal fun formatScheduleDay(day: Int, pattern: String): String =
    SimpleDateFormat(pattern, russian).apply { timeZone = utc }.format(Date(day * MILLIS_PER_DAY))

internal data class ObservedAcademicWeek(val day: Int, val number: Int?, val parity: Week?)

internal fun confirmedWeekForPanel(
    monday: Int, selectedDay: Int, period: AcademicPeriod?, observations: Map<Int, ObservedAcademicWeek>
): ObservedAcademicWeek? {
    val days = monday..(monday + 6)
    val selected = selectedDay.takeIf { it in days }
    selected?.let(observations::get)?.let { return it }

    // A panel can straddle a calendar boundary. Only reuse observations from the selected side.
    val boundaries = listOfNotNull(period?.firstDay, period?.lastDay?.plus(1)).filter { it in days && it != monday }
    if (selected == null && boundaries.isNotEmpty()) return null
    val recorded = days.mapNotNull(observations::get).filter { observation ->
        boundaries.all { boundary -> selected != null && (observation.day < boundary) == (selected < boundary) }
    }
    val first = recorded.firstOrNull() ?: return null
    return first.takeIf { recorded.all { it.number == first.number && it.parity == first.parity } }
}

internal fun TimeTable.observedWeeks(): Map<Int, ObservedAcademicWeek> = buildMap {
    // Timetable snapshots from earlier versions already contain responses for the request date.
    for (table in listOf(this@observedWeeks) + previousPeriods) {
        for (entry in listOf(table) + table.weekTables.values) {
            val snapshot = entry.snapshot
            val day = snapshot.referenceDay ?: continue
            if (snapshot.referenceWeek != null || snapshot.week == Week.EVEN || snapshot.week == Week.ODD) {
                if (day !in this) put(day, ObservedAcademicWeek(day, snapshot.referenceWeek?.takeIf { it > 0 }, snapshot.week))
            }
        }
    }
}

// Older snapshots only store the date they were fetched.
private fun ScheduleSnapshot.anchorDay(): Int? {
    referenceDay?.let { return it }
    val format = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
        timeZone = utc
        isLenient = false
    }
    return runCatching { format.parse(savedAt.take(10)) }
        .getOrNull()?.let { Math.floorDiv(it.time, MILLIS_PER_DAY).toInt() }
}

internal fun academicPeriod(
    key: String, day: Int, week: Int, weeks: Collection<Int>
): AcademicPeriod? {
    if (week !in weeks) return null
    val first = weeks.minOrNull() ?: return null
    val last = weeks.maxOrNull() ?: return null
    return AcademicPeriod(key, mondayOf(day) + 7 * (first - week), mondayOf(day) + 7 * (last - week) + 6, day)
}

// An empty list is a confirmed day without classes. Null means coverage is unavailable.
internal fun TimeTable.lessonsOn(day: Int, activePeriod: AcademicPeriod? = null): List<Lesson>? =
    tableOn(day, activePeriod)?.dayInPeriod(day)?.lessons

internal fun TimeTable.tableOn(day: Int, activePeriod: AcademicPeriod?): TimeTable? {
    val relevant = if (activePeriod != null && day >= activePeriod.firstDay) {
        if (day > activePeriod.lastDay) return null
        (listOf(this) + previousPeriods).filter { it.snapshot.periodKey == activePeriod.key }
    } else {
        (listOf(this) + previousPeriods).filter { activePeriod == null || it.snapshot.periodKey != activePeriod.key }
    }
    return relevant.firstOrNull { it.snapshot.coversDate(day) }
}

private fun ScheduleSnapshot.coversDate(day: Int): Boolean {
    if (firstDay?.let { day < it } == true || lastDay?.let { day > it } == true) return false
    val anchor = anchorDay() ?: return firstDay != null && lastDay != null
    val weekNumber = referenceWeek?.let { it + (mondayOf(day) - mondayOf(anchor)) / 7 }
    return when {
        semesterWeeks.isNotEmpty() && weekNumber != null -> weekNumber in semesterWeeks
        firstDay != null && lastDay != null -> true
        else -> mondayOf(day) == mondayOf(anchor)
    }
}

internal data class ScheduleDayData(
    val snapshot: ScheduleSnapshot,
    val lessons: List<Lesson>,
    val weekNumber: Int?,
    val parity: Week?
)

internal fun TimeTable.academicWeekOn(
    day: Int, activePeriod: AcademicPeriod?, observations: Map<Int, ObservedAcademicWeek>
): ObservedAcademicWeek? {
    confirmedWeekForPanel(mondayOf(day), day, activePeriod, observations)?.let { observed ->
        return observed.copy(parity = observed.parity ?: observed.number?.weekParity())
    }
    val snapshot = tableOn(day, activePeriod)?.snapshot ?: return null
    val anchor = snapshot.anchorDay() ?: return null
    val offset = (mondayOf(day) - mondayOf(anchor)) / 7
    val number = snapshot.referenceWeek?.plus(offset)
    if (number != null && number < 1) return null
    val parity = snapshot.parityAt(offset, number)
    return ObservedAcademicWeek(day, number, parity)
}

private fun Int.weekParity(): Week = if (this % 2 == 0) Week.EVEN else Week.ODD

private fun ScheduleSnapshot.parityAt(offset: Int, number: Int?): Week? = when {
    week == null -> number?.weekParity()
    offset % 2 == 0 -> week
    week == Week.ODD -> Week.EVEN
    week == Week.EVEN -> Week.ODD
    else -> week
}

internal fun TimeTable.lessonsInPeriod(day: Int, selectedWeek: Int? = null): List<Lesson>? =
    dayInPeriod(day, selectedWeek)?.lessons

internal fun TimeTable.dayInPeriod(day: Int, selectedWeek: Int? = null): ScheduleDayData? {
    if (snapshot.firstDay?.let { day < it } == true || snapshot.lastDay?.let { day > it } == true) return null
    val anchor = snapshot.anchorDay()
    val referenceWeek = snapshot.referenceWeek
    val offset = if (selectedWeek != null && referenceWeek != null) selectedWeek - referenceWeek
        else anchor?.let { (mondayOf(day) - mondayOf(it)) / 7 } ?: 0
    val weekNumber = selectedWeek ?: referenceWeek?.let { it + offset }
    if (weekNumber != null &&
        (weekNumber < 1 || (snapshot.semesterWeeks.isNotEmpty() && weekNumber !in snapshot.semesterWeeks))
    ) return null
    if (snapshot.semesterWeeks.isEmpty() && snapshot.firstDay == null && snapshot.lastDay == null &&
        (anchor == null || mondayOf(day) != mondayOf(anchor))
    ) return null
    val storedWeek = weekNumber?.let { weekTables[it] }
    if (storedWeek != null) return storedWeek.dayInPeriod(day, selectedWeek = weekNumber)
    if (snapshot.sourceWeekId != null && snapshot.weekIds.isNotEmpty() &&
        weekNumber?.let(snapshot.weekIds::get) != snapshot.sourceWeekId
    ) return null
    val parity = snapshot.parityAt(offset, weekNumber)
    val lessons = lessonsForWeekday(weekdayIndex(day) + 1).filter {
        (parity == null || it.week == Week.BOTH || it.week == parity) &&
            (weekNumber == null || it.weeks == null || weekNumber in it.weeks)
    }
    return ScheduleDayData(snapshot, lessons, weekNumber, parity)
}
