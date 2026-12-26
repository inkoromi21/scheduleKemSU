package ru.schedulekemsu.app

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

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
      val number = snapshot.referenceWeek?.takeIf { it > 0 }
      val parity = snapshot.week?.takeIf { it == Week.EVEN || it == Week.ODD }
      if (number != null || parity != null) {
        if (day !in this) {
          put(day, ObservedAcademicWeek(day, number, parity))
        }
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
  if (week < 1 || week !in weeks || weeks.any { it < 1 }) {
    return null
  }
    val first = weeks.minOrNull() ?: return null
    val last = weeks.maxOrNull() ?: return null
    return AcademicPeriod(key, mondayOf(day) + 7 * (first - week), mondayOf(day) + 7 * (last - week) + 6, day)
}

private val calendarDatePattern = Regex("^\\d{2}\\.\\d{2}\\.\\d{4}$")
private val russianDayNames = listOf(
    "понедельник", "вторник", "среда", "четверг", "пятница", "суббота", "воскресенье"
)

private fun parseCalendarDate(value: String?): Int? {
    val text = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (!calendarDatePattern.matches(text)) return null
    val format = SimpleDateFormat("dd.MM.yyyy", Locale.ROOT).apply {
        timeZone = utc
        isLenient = false
    }
    val parsed = runCatching { format.parse(text) }.getOrNull() ?: return null
    val day = Math.floorDiv(parsed.time, MILLIS_PER_DAY).toInt()
    return day.takeIf { formatScheduleDay(it, "dd.MM.yyyy") == text }
}

private fun normalizeCalendarText(value: String): String =
    value.trim().lowercase(russian).replace('ё', 'е')

internal fun parseCurrentDayInfo(body: JsonObject): ObservedAcademicWeek? {
    if (body.flag("success") != true) return null
    val currentDay = body["currentDay"] as? JsonObject ?: return null
    val weekNumber = (currentDay["weekNum"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: return null
    val parity = when (normalizeCalendarText(currentDay.text("weekType").orEmpty())) {
        "нечетная" -> Week.ODD
        "четная" -> Week.EVEN
        else -> return null
    }
    if (weekNumber.weekParity() != parity) return null
    val currentDate = parseCalendarDate(currentDay.text("currentDate")) ?: return null
    val startOfWeek = parseCalendarDate(currentDay.text("startOfWeek")) ?: return null
    val endOfWeek = parseCalendarDate(currentDay.text("endOfWeek")) ?: return null
    if (weekdayIndex(startOfWeek) != 0 || endOfWeek != startOfWeek + 6) return null
    val currentDayNum = (currentDay["currentDayNum"] as? JsonPrimitive)?.intOrNull ?: return null
    if (currentDayNum != weekdayIndex(currentDate) + 1) return null
    val dayName = currentDay.text("currentDay")?.let(::normalizeCalendarText) ?: return null
    if (dayName != russianDayNames[currentDayNum - 1]) return null
    if (currentDate in startOfWeek..endOfWeek) {
        return ObservedAcademicWeek(currentDate, weekNumber, parity)
    }
    // On Sunday the service may already return the upcoming week's range. Bind its number to that Monday.
    if (currentDayNum == 7 && currentDate == startOfWeek - 1) {
        return ObservedAcademicWeek(startOfWeek, weekNumber, parity)
    }
    return null
}

internal fun academicWeekForDay(
    day: Int, anchor: ObservedAcademicWeek?, period: AcademicPeriod? = null
): ObservedAcademicWeek? {
    val anchorNumber = anchor?.number?.takeIf { it > 0 } ?: return null
  if (!anchor.validParity()) {
    return null
  }
    if (period != null && (day !in period.firstDay..period.lastDay ||
            anchor.day !in period.firstDay..period.lastDay)) return null
    val offset = (mondayOf(day) - mondayOf(anchor.day)) / 7
    val weekNumber = anchorNumber + offset
    if (weekNumber < 1) return null
    val anchorParity = anchor.parity?.takeIf { it != Week.BOTH } ?: anchorNumber.weekParity()
  val parity = anchorParity.parityAfterWeeks(offset)
  return ObservedAcademicWeek(day, weekNumber, parity)
}

// An empty list is a confirmed day without classes. Null means coverage is unavailable.
internal fun TimeTable.lessonsOn(day: Int, activePeriod: AcademicPeriod? = null): List<Lesson>? =
    tableOn(day, activePeriod)?.dayInPeriod(day)?.lessons

// Browser matrices contain the whole semester, so a confirmed calendar can resolve any date inside its bounds.
// Older explicitly loaded weeks stay available through the legacy snapshot fallback without inventing parity.
internal fun TimeTable.dayDataOn(day: Int, calendar: LocalAcademicCalendar): ScheduleDayData? {
    localDayDataOn(day, calendar)?.let { return it }
    val explicit = tableOn(day, calendar.period) ?: return null
    if (explicit.snapshot.isSavedBrowserMatrix()) {
    // An explicitly loaded week with no number remains readable. A rejected
    // numbered matrix or conflicting calendar must not bypass checks through the legacy path.
    if (
      explicit.snapshot.referenceWeek != null ||
      calendar.hasConflictingObservations() ||
      !explicit.hasBrowserDay(day) ||
      !explicit.snapshot.compatibleWith(calendar.period, null)
    ) {
      return null
    }
    }
    return explicit.dayInPeriod(day)
}

// The browser timetable uses a six-day teaching week. Missing teaching columns
// in a partial matrix are different from columns with no matching lessons.
private fun TimeTable.hasBrowserDay(day: Int): Boolean =
    weekdayIndex(day) == 6 || days.any { it.number == weekdayIndex(day) + 1 }

private fun LocalAcademicCalendar.numberedWeeks() = observedWeeks.values.filter {
    (it.number ?: 0) > 0 && (period == null || it.day in period.firstDay..period.lastDay)
}

private fun ObservedAcademicWeek.origin() = mondayOf(day) - 7 * (checkNotNull(number) - 1)

private fun List<ObservedAcademicWeek>.conflicting(period: AcademicPeriod?): Boolean {
    val latest = maxByOrNull { it.day } ?: return false
    val origin = latest.origin()
    return any {
        (period != null || mondayOf(it.day) >= origin) &&
            (it.origin() != origin || !it.validParity())
    }
}

private fun ObservedAcademicWeek.validParity() =
    parity == null || parity == Week.BOTH || number?.weekParity() == parity

private fun LocalAcademicCalendar.hasConflictingObservations(): Boolean =
  numberedWeeks().conflicting(period)

private fun LocalAcademicCalendar.validObservationsFor(day: Int): List<ObservedAcademicWeek>? {
  if (period != null && day !in period.firstDay..period.lastDay) {
    return null
  }
  val observations = numberedWeeks()
  return observations.takeUnless { it.conflicting(period) }
}

private fun Lesson.matchesScheduleDay(weekNumber: Int?, parity: Week?): Boolean =
  (parity == null || parity == Week.BOTH || week == Week.BOTH || week == parity) &&
    weeks.matchesWeek(weekNumber)

internal fun TimeTable.lessonsOn(day: Int, calendar: LocalAcademicCalendar): List<Lesson>? =
    dayDataOn(day, calendar)?.lessons

internal fun TimeTable.localLessonsOn(day: Int, calendar: LocalAcademicCalendar): List<Lesson>? =
    localDayDataOn(day, calendar)?.lessons

internal fun TimeTable.localDayDataOn(day: Int, calendar: LocalAcademicCalendar): ScheduleDayData? {
    val period = calendar.period
  val observations = calendar.validObservationsFor(day) ?: return null
    val calendarAnchor = observations.maxByOrNull { it.day }
    val calendarWeek = calendarAnchor?.let { academicWeekForDay(day, it, period) }
    if (calendarAnchor != null && calendarWeek == null) return null
    val candidates = (listOf(this) + previousPeriods).filter { table ->
        val snapshot = table.snapshot
        snapshot.isSavedBrowserMatrix() && table.hasBrowserDay(day) &&
            snapshot.compatibleWith(period, calendarAnchor)
    }.sortedWith(
        compareByDescending<TimeTable> { it.snapshot.receivedAt ?: 0L }
            .thenByDescending { it.snapshot.savedAt }
    )
    for (candidate in candidates) {
        val anchor = calendarAnchor ?: candidate.snapshot.calendarAnchor() ?: continue
        if (!anchor.validParity()) continue
        val week = calendarWeek ?: academicWeekForDay(day, anchor, period) ?: continue
        val weekNumber = week.number?.takeIf { it > 0 } ?: continue
        if (period == null) {
            val anchorNumber = anchor.number?.takeIf { it > 0 } ?: continue
            val lastWeek = maxOf(anchorNumber, candidate.explicitLastLessonWeek() ?: anchorNumber)
            val firstDay = mondayOf(anchor.day) + 7 * (1 - anchorNumber)
            val lastDay = mondayOf(anchor.day) + 7 * (lastWeek - anchorNumber) + 6
            if (day !in firstDay..lastDay) continue
        }
        val parity = week.parity?.takeIf { it != Week.BOTH } ?: weekNumber.weekParity()
        val lessons = candidate.lessonsForWeekday(weekdayIndex(day) + 1).filter { lesson ->
      lesson.matchesScheduleDay(weekNumber, parity)
        }
        return ScheduleDayData(candidate.snapshot, lessons, weekNumber, parity)
    }
    return null
}

private fun ScheduleSnapshot.isSavedBrowserMatrix(): Boolean =
    kind != ScheduleKind.ROOM &&
        (storedPeriodKey?.startsWith("browser:") == true || "table" in body) &&
        (personal || kind == ScheduleKind.GROUP || kind == ScheduleKind.TEACHER)

private fun ScheduleSnapshot.compatibleWith(
    period: AcademicPeriod?, calendarAnchor: ObservedAcademicWeek?
): Boolean {
    val anchor = anchorDay()
    if (storedPeriodKey?.startsWith("browser:") == true && anchor != null &&
        storedPeriodKey != "browser:${mondayOf(anchor)}"
    ) return false
    if (period != null) {
        if (anchor != null && anchor !in period.firstDay..period.lastDay) return false
        val periodSemester = period.key
            .takeIf { it.startsWith("semester:") }
            ?.removePrefix("semester:")
            ?.toIntOrNull()
        if (semesterId != null && periodSemester != null && semesterId != periodSemester) return false
        if (anchor == null && semesterId == null) return false
    }
    if (calendarAnchor == null) return true
    if (anchor == null) return false
    val reference = referenceWeek?.takeIf { it > 0 } ?: return false
    val expected = academicWeekForDay(anchor, calendarAnchor, period) ?: return false
    if (expected.number != reference) return false
    val expectedParity = expected.parity?.takeIf { it != Week.BOTH } ?: reference.weekParity()
    if (week != null && week != Week.BOTH && week != expectedParity) return false
    return reference.weekParity() == expectedParity
}

private fun ScheduleSnapshot.calendarAnchor(): ObservedAcademicWeek? {
    val anchor = anchorDay() ?: return null
    val reference = referenceWeek?.takeIf { it > 0 } ?: return null
    return ObservedAcademicWeek(anchor, reference, week)
}

private fun TimeTable.explicitLastLessonWeek(): Int? =
    (listOf(this) + weekTables.values)
        .asSequence()
        .flatMap { it.days.asSequence() }
        .flatMap { it.lessons.asSequence() }
    .mapNotNull { (it.weeks as? WeekRange.Bounded)?.last }
        .maxOrNull()

internal fun TimeTable.tableOn(day: Int, activePeriod: AcademicPeriod?): TimeTable? {
    // A browser key identifies the explicit week independently of the university period ID.
    (listOf(this) + previousPeriods).firstOrNull {
        it.snapshot.compatibleWith(activePeriod, null) &&
            it.snapshot.storedPeriodKey == "browser:${mondayOf(day)}" &&
            it.snapshot.coversDate(day)
    }?.let { return it }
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
  if (referenceWeek != null && referenceWeek < 1) {
    return false
  }
    val anchor = anchorDay() ?: return firstDay != null && lastDay != null
    val weekNumber = referenceWeek?.let { it + (mondayOf(day) - mondayOf(anchor)) / 7 }
    return when {
        semesterWeeks.isNotEmpty() && weekNumber != null -> weekNumber in semesterWeeks
        firstDay != null && lastDay != null -> true
        else -> mondayOf(day) == mondayOf(anchor)
    }
}

// Older cached timetables can contain only occupied slots.
private val standardPeriodTimes = mapOf(
    1 to "8:00–9:35",
    2 to "9:45–11:20",
    3 to "11:45–13:20",
    4 to "13:30–15:05",
    5 to "15:30–17:05",
    6 to "17:15–18:50"
)

internal fun ScheduleDayData.agendaSlotTimes(day: Int, occupiedSlots: Set<Int>): Map<Int, String?> {
    if (occupiedSlots.isEmpty()) return emptyMap()
    val result = snapshot.body["result"] as? JsonObject
    val rawSlots: List<JsonElement>? = when (snapshot.kind) {
        ScheduleKind.GROUP -> (result?.get("CoupleList") ?: snapshot.body["coupleList"]) as? JsonArray
        ScheduleKind.ROOM -> snapshot.body["coupleList"] as? JsonArray
        ScheduleKind.TEACHER -> {
            val days = result?.get("prepScheduleTable") as? JsonArray
            val record = days?.filterIsInstance<JsonObject>()?.firstOrNull {
                val weekday = it["weekDay"] as? JsonObject
                (weekday?.get("DayNum") as? JsonPrimitive)?.intOrNull == weekdayIndex(day) + 1
            }
            val slots = record?.get("ceilList") as? JsonArray
            slots?.filterIsInstance<JsonObject>()?.mapNotNull { it["couple"] as? JsonObject }
        }
    }
    val slotTimes = rawSlots.orEmpty().filterIsInstance<JsonObject>().mapNotNull { slot ->
        val number = (slot["Num"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
        val time = (slot["Description"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        number to time
    }.toMap()
    val first = occupiedSlots.min()
    val last = occupiedSlots.max()
    val missingBefore = if (first in 2..24) (1 until first).toList() else emptyList()
    val missingBetween = if (last.toLong() - first < 24) (first..last).toList() else emptyList()
    val slotNumbers = slotTimes.keys.filter { it <= last }.toSet() + occupiedSlots + missingBefore + missingBetween
    val lessonsBySlot = lessons.groupBy(Lesson::number)
    return slotNumbers.associateWith { number ->
        val actual = lessonsBySlot[number].orEmpty().map(Lesson::time).filter(String::isNotBlank).distinct()
        val scheduledTime = slotTimes[number]
        if (number in occupiedSlots) {
            actual.singleOrNull() ?: scheduledTime.takeIf { actual.isEmpty() }
        } else {
            actual.singleOrNull()?.takeIf(lessonTimeRange::matches)
                ?: scheduledTime?.takeIf(lessonTimeRange::matches)
                ?: standardPeriodTimes[number]
        }
    }.toSortedMap()
}

internal fun TimeTable.academicWeekOn(
    day: Int, activePeriod: AcademicPeriod?, observations: Map<Int, ObservedAcademicWeek>
): ObservedAcademicWeek? = academicWeekOn(day, LocalAcademicCalendar(activePeriod, observations))

internal fun TimeTable.academicWeekOn(day: Int, calendar: LocalAcademicCalendar): ObservedAcademicWeek? {
    val period = calendar.period
  val observations = calendar.validObservationsFor(day) ?: return null
    val panel = confirmedWeekForPanel(mondayOf(day), day, period, calendar.observedWeeks)
    val data = dayDataOn(day, calendar)
    val anchor = observations.maxByOrNull { it.day }
    // Without period bounds only use the observed panel or coverage established
    // by the timetable itself. A bare anchor cannot establish a semester end.
    val derived = when {
        panel?.number != null -> academicWeekForDay(day, panel, period)
        period != null -> academicWeekForDay(day, anchor, period)
        else -> null
    }
    val number = derived?.number ?: data?.weekNumber
    if (number != null) {
        if (number < 1 || (data?.weekNumber != null && data.weekNumber != number)) return null
        val parity = number.weekParity()
        if (listOf(panel?.parity, data?.parity).any { it != null && it != Week.BOTH && it != parity }) return null
        return ObservedAcademicWeek(day, number, parity)
    }
    return panel?.copy(day = day) ?: data?.let { ObservedAcademicWeek(day, null, it.parity) }
}

private fun Int.weekParity(): Week = if (Math.floorMod(this, 2) == 0) Week.EVEN else Week.ODD

private fun Week.parityAfterWeeks(weekOffset: Int): Week = when {
  Math.floorMod(weekOffset, 2) == 0 -> this
  this == Week.ODD -> Week.EVEN
  this == Week.EVEN -> Week.ODD
  else -> this
}

private fun ScheduleSnapshot.parityAt(offset: Int, number: Int?): Week? {
  val baseParity = week?.takeIf { it != Week.BOTH }
  return baseParity?.parityAfterWeeks(offset) ?: number?.weekParity()
}

internal fun TimeTable.lessonsInPeriod(day: Int, selectedWeek: Int? = null): List<Lesson>? =
    dayInPeriod(day, selectedWeek)?.lessons

internal fun TimeTable.dayInPeriod(day: Int, selectedWeek: Int? = null): ScheduleDayData? {
    if (snapshot.firstDay?.let { day < it } == true || snapshot.lastDay?.let { day > it } == true) return null
    val anchor = snapshot.anchorDay()
  val rawReferenceWeek = snapshot.referenceWeek
  if (rawReferenceWeek != null && rawReferenceWeek < 1) {
    return null
  }
  val referenceWeek = rawReferenceWeek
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
  val lessons = lessonsForWeekday(weekdayIndex(day) + 1).filter { lesson ->
    lesson.matchesScheduleDay(weekNumber, parity)
  }
    return ScheduleDayData(snapshot, lessons, weekNumber, parity)
}
