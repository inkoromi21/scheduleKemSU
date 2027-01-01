package ru.schedulekemsu.app

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

private const val MILLIS_PER_DAY = 86_400_000L
internal val lessonTimeRange = Regex("^\\s*(\\d{1,2}:\\d{2})\\s*[-–—−]\\s*(\\d{1,2}:\\d{2})\\s*$")
private val kemerovoTime = TimeZone.getTimeZone("Asia/Novokuznetsk")
private val utc = TimeZone.getTimeZone("UTC")
private val russian = Locale.forLanguageTag("ru")

internal fun kemerovoDay(now: Long = System.currentTimeMillis()): Int =
  Math.floorDiv(now + kemerovoTime.getOffset(now), MILLIS_PER_DAY).toInt()

internal fun lessonProgressAt(day: Int, time: String?, now: Long): Float? {
  if (day != kemerovoDay(now)) {
    return null
  }
  val range = time?.let(lessonTimeRange::matchEntire) ?: return null
  fun minuteOfDay(value: String): Int? {
    val (hours, minutes) = value.split(':').map(String::toInt)
    return (hours * 60 + minutes).takeIf { hours in 0..23 && minutes in 0..59 }
  }
  val start = minuteOfDay(range.groupValues[1]) ?: return null
  val end = minuteOfDay(range.groupValues[2]) ?: return null
  val localMinute = Math.floorMod(now + kemerovoTime.getOffset(now), MILLIS_PER_DAY) / 60_000.0
  if (localMinute < start || localMinute >= end) {
    return null
  }
  return ((localMinute - start) / (end - start)).toFloat()
}

internal fun weekdayIndex(day: Int): Int = Math.floorMod(day.toLong() + 3L, 7L).toInt()

internal fun mondayOf(day: Int): Int = day - weekdayIndex(day)

internal fun formatScheduleDay(day: Int, pattern: String): String =
  SimpleDateFormat(pattern, russian).apply { timeZone = utc }.format(Date(day * MILLIS_PER_DAY))

internal fun confirmedWeekForPanel(
  monday: Int,
  selectedDay: Int,
  period: AcademicPeriod?,
  observations: Map<Int, ObservedAcademicWeek>
): ObservedAcademicWeek? {
  val days = monday..(monday + 6)
  val selected = selectedDay.takeIf { it in days }
  selected?.let(observations::get)?.let { return it }

  // A panel can straddle a calendar boundary. Only reuse observations from the selected side.
  val boundaries = listOfNotNull(period?.firstDay, period?.lastDay?.plus(1)).filter {
    it in days &&
      it != monday
  }
  if (selected == null && boundaries.isNotEmpty()) {
    return null
  }
  val recorded = days.mapNotNull(observations::get).filter { observation ->
    boundaries.all { boundary ->
      selected != null &&
        (observation.day < boundary) == (selected < boundary)
    }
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

internal fun academicPeriod(
  key: String,
  day: Int,
  week: Int,
  weeks: Collection<Int>
): AcademicPeriod? {
  if (week < 1 || week !in weeks || weeks.any { it < 1 }) {
    return null
  }
  val first = weeks.minOrNull() ?: return null
  val last = weeks.maxOrNull() ?: return null
  return AcademicPeriod(
    key,
    mondayOf(day) + 7 * (first - week),
    mondayOf(day) + 7 * (last - week) + 6,
    day
  )
}

private val calendarDatePattern = Regex("^\\d{2}\\.\\d{2}\\.\\d{4}$")
private val russianDayNames = listOf(
  "понедельник",
  "вторник",
  "среда",
  "четверг",
  "пятница",
  "суббота",
  "воскресенье"
)

private fun parseCalendarDate(value: String?): Int? {
  val text = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
  if (!calendarDatePattern.matches(text)) {
    return null
  }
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
  if (body.flag("success") != true) {
    return null
  }
  val currentDay = body["currentDay"] as? JsonObject ?: return null
  val weekNumber =
    (currentDay["weekNum"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: return null
  val parity = when (normalizeCalendarText(currentDay.text("weekType").orEmpty())) {
    "нечетная" -> Week.ODD
    "четная" -> Week.EVEN
    else -> return null
  }
  if (weekNumber.weekParity() != parity) {
    return null
  }
  val currentDate = parseCalendarDate(currentDay.text("currentDate")) ?: return null
  val startOfWeek = parseCalendarDate(currentDay.text("startOfWeek")) ?: return null
  val endOfWeek = parseCalendarDate(currentDay.text("endOfWeek")) ?: return null
  if (weekdayIndex(startOfWeek) != 0 || endOfWeek != startOfWeek + 6) {
    return null
  }
  val currentDayNum = (currentDay["currentDayNum"] as? JsonPrimitive)?.intOrNull ?: return null
  if (currentDayNum != weekdayIndex(currentDate) + 1) {
    return null
  }
  val dayName = currentDay.text("currentDay")?.let(::normalizeCalendarText) ?: return null
  if (dayName != russianDayNames[currentDayNum - 1]) {
    return null
  }
  if (currentDate in startOfWeek..endOfWeek) {
    return ObservedAcademicWeek(currentDate, weekNumber, parity)
  }
  // On Sunday the service may already return the upcoming week's range. Bind its number to that Monday.
  if (currentDayNum == 7 && currentDate == startOfWeek - 1) {
    return ObservedAcademicWeek(startOfWeek, weekNumber, parity)
  }
  return null
}

// The browser timetable uses a six-day teaching week. Missing teaching columns
// in a partial matrix are different from columns with no matching lessons.
internal fun TimeTable.hasBrowserDay(day: Int): Boolean =
  weekdayIndex(day) == 6 || days.any { it.number == weekdayIndex(day) + 1 }

internal fun LocalAcademicCalendar.numberedWeeks() = observedWeeks.values.filter {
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

internal fun ObservedAcademicWeek.validParity() =
  parity == null || parity == Week.BOTH || number?.weekParity() == parity

internal fun LocalAcademicCalendar.hasConflictingObservations(): Boolean =
  numberedWeeks().conflicting(period)

internal fun LocalAcademicCalendar.validObservationsFor(day: Int): List<ObservedAcademicWeek>? {
  if (period != null && day !in period.firstDay..period.lastDay) {
    return null
  }
  val observations = numberedWeeks()
  return observations.takeUnless { it.conflicting(period) }
}

internal fun ScheduleSnapshot.isSavedBrowserMatrix(): Boolean = kind != ScheduleKind.ROOM &&
  (storedPeriodKey?.startsWith("browser:") == true || "table" in body) &&
  (personal || kind == ScheduleKind.GROUP || kind == ScheduleKind.TEACHER)

internal fun TimeTable.explicitLastLessonWeek(): Int? = (listOf(this) + weekTables.values)
  .asSequence()
  .flatMap { it.days.asSequence() }
  .flatMap { it.lessons.asSequence() }
  .mapNotNull { (it.weeks as? WeekRange.Bounded)?.last }
  .maxOrNull()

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
  if (occupiedSlots.isEmpty()) {
    return emptyMap()
  }
  val result = snapshot.body["result"] as? JsonObject
  val rawSlots: List<JsonElement>? = when (snapshot.kind) {
    ScheduleKind.GROUP -> (
      result?.get(
        "CoupleList"
      ) ?: snapshot.body["coupleList"]
      ) as? JsonArray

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
    val time = (slot["Description"] as? JsonPrimitive)?.contentOrNull?.takeIf(
      String::isNotBlank
    )
    number to time
  }.toMap()
  val first = occupiedSlots.min()
  val last = occupiedSlots.max()
  val missingBefore = if (first in 2..24) {
    (1 until first).toList()
  } else {
    emptyList()
  }
  val missingBetween = if (last.toLong() - first < 24) {
    (first..last).toList()
  } else {
    emptyList()
  }
  val slotNumbers =
    slotTimes.keys.filter { it <= last }.toSet() + occupiedSlots + missingBefore + missingBetween
  val lessonsBySlot = lessons.groupBy(Lesson::number)
  return slotNumbers.associateWith { number ->
    val actual = lessonsBySlot[number].orEmpty().map(
      Lesson::time
    ).filter(String::isNotBlank).distinct()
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

internal fun Int.weekParity(): Week = if (Math.floorMod(this, 2) == 0) {
  Week.EVEN
} else {
  Week.ODD
}
