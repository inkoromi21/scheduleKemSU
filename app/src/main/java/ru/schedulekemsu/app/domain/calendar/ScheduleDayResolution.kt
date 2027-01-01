package ru.schedulekemsu.app.domain.calendar

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import ru.schedulekemsu.app.AcademicPeriod
import ru.schedulekemsu.app.Lesson
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.ObservedAcademicWeek
import ru.schedulekemsu.app.ScheduleDayData
import ru.schedulekemsu.app.ScheduleSnapshot
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.Week
import ru.schedulekemsu.app.confirmedWeekForPanel
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.validObservationsFor
import ru.schedulekemsu.app.validParity
import ru.schedulekemsu.app.weekParity
import ru.schedulekemsu.app.weekdayIndex

// Older snapshots only store the date they were fetched.
private fun ScheduleSnapshot.anchorDay(): Int? {
  referenceDay?.let { return it }
  val format = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
    timeZone = TimeZone.getTimeZone("UTC")
    isLenient = false
  }
  return runCatching { format.parse(savedAt.take(10)) }
    .getOrNull()?.let { Math.floorDiv(it.time, TimeUnit.DAYS.toMillis(1)).toInt() }
}

internal fun academicWeekForDay(
  day: Int,
  anchor: ObservedAcademicWeek?,
  period: AcademicPeriod? = null
): ObservedAcademicWeek? {
  val anchorNumber = anchor?.number?.takeIf { it > 0 } ?: return null
  if (!anchor.validParity()) {
    return null
  }
  if (period != null && (
      day !in period.firstDay..period.lastDay ||
        anchor.day !in period.firstDay..period.lastDay
      )
  ) {
    return null
  }
  val offset = (mondayOf(day) - mondayOf(anchor.day)) / 7
  val weekNumber = anchorNumber + offset
  if (weekNumber < 1) {
    return null
  }
  val anchorParity = anchor.parity?.takeIf { it != Week.BOTH } ?: anchorNumber.weekParity()
  val parity = anchorParity.parityAfterWeeks(offset)
  return ObservedAcademicWeek(day, weekNumber, parity)
}

// An empty list is a confirmed day without classes. Null means coverage is unavailable.
internal fun TimeTable.lessonsOn(day: Int, activePeriod: AcademicPeriod? = null): List<Lesson>? =
  tableOn(day, activePeriod)?.dayInPeriod(day)?.lessons

// Browser matrices contain the whole semester, so a confirmed calendar can resolve any date inside its bounds.
// Older explicitly loaded weeks stay available through the legacy snapshot fallback without inventing parity.
internal fun TimeTable.dayDataOn(day: Int, calendar: LocalAcademicCalendar): ScheduleDayData? =
  (ScheduleDateQuery.daySchedule(this, day, calendar) as? DayScheduleResult.Covered)?.data

internal fun TimeTable.lessonsOn(day: Int, calendar: LocalAcademicCalendar): List<Lesson>? =
  dayDataOn(day, calendar)?.lessons

internal fun TimeTable.localLessonsOn(day: Int, calendar: LocalAcademicCalendar): List<Lesson>? =
  localDayDataOn(day, calendar)?.lessons

internal fun TimeTable.localDayDataOn(day: Int, calendar: LocalAcademicCalendar): ScheduleDayData? =
  (ScheduleDateQuery.resolveLocalBrowserDay(this, day, calendar) as? DayScheduleResult.Covered)
    ?.data

private fun ScheduleSnapshot.matchesPeriod(period: AcademicPeriod, anchor: Int?): Boolean {
  if (anchor != null && anchor !in period.firstDay..period.lastDay) {
    return false
  }
  val periodSemester = period.key
    .takeIf { key -> key.startsWith("semester:") }
    ?.removePrefix("semester:")
    ?.toIntOrNull()
  if (semesterId != null && periodSemester != null && semesterId != periodSemester) {
    return false
  }
  return anchor != null || semesterId != null
}

internal fun ScheduleSnapshot.compatibleWith(
  period: AcademicPeriod?,
  calendarAnchor: ObservedAcademicWeek?
): Boolean {
  val anchor = anchorDay()
  if (storedPeriodKey?.startsWith("browser:") == true && anchor != null &&
    storedPeriodKey != "browser:${mondayOf(anchor)}"
  ) {
    return false
  }
  if (period != null && !matchesPeriod(period, anchor)) {
    return false
  }
  if (calendarAnchor == null) {
    return true
  }
  if (anchor == null) {
    return false
  }
  val reference = referenceWeek?.takeIf { it > 0 } ?: return false
  val expected = academicWeekForDay(anchor, calendarAnchor, period) ?: return false
  if (expected.number != reference) {
    return false
  }
  val expectedParity = expected.parity?.takeIf { it != Week.BOTH } ?: reference.weekParity()
  if (week != null && week != Week.BOTH && week != expectedParity) {
    return false
  }
  return reference.weekParity() == expectedParity
}

internal fun ScheduleSnapshot.calendarAnchor(): ObservedAcademicWeek? {
  val anchor = anchorDay() ?: return null
  val reference = referenceWeek?.takeIf { it > 0 } ?: return null
  return ObservedAcademicWeek(anchor, reference, week)
}

internal fun TimeTable.tableOn(day: Int, activePeriod: AcademicPeriod?): TimeTable? {
  // A browser key identifies the explicit week independently of the university period ID.
  (listOf(this) + previousPeriods).firstOrNull {
    it.snapshot.compatibleWith(activePeriod, null) &&
      it.snapshot.storedPeriodKey == "browser:${mondayOf(day)}" &&
      it.snapshot.coversDate(day)
  }?.let { return it }
  val relevant = if (activePeriod != null && day >= activePeriod.firstDay) {
    if (day > activePeriod.lastDay) {
      return null
    }
    (listOf(this) + previousPeriods).filter { it.snapshot.periodKey == activePeriod.key }
  } else {
    (listOf(this) + previousPeriods).filter {
      activePeriod == null ||
        it.snapshot.periodKey != activePeriod.key
    }
  }
  return relevant.firstOrNull { it.snapshot.coversDate(day) }
}

private fun ScheduleSnapshot.coversDate(day: Int): Boolean {
  if (firstDay?.let { day < it } == true || lastDay?.let { day > it } == true) {
    return false
  }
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

internal fun TimeTable.academicWeekOn(
  day: Int,
  activePeriod: AcademicPeriod?,
  observations: Map<Int, ObservedAcademicWeek>
): ObservedAcademicWeek? = academicWeekOn(day, LocalAcademicCalendar(activePeriod, observations))

internal fun TimeTable.academicWeekOn(
  day: Int,
  calendar: LocalAcademicCalendar,
  data: ScheduleDayData? = dayDataOn(day, calendar),
): ObservedAcademicWeek? {
  val period = calendar.period
  val observations = calendar.validObservationsFor(day) ?: return null
  val panel = confirmedWeekForPanel(mondayOf(day), day, period, calendar.observedWeeks)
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
    if (number < 1 || (data?.weekNumber != null && data.weekNumber != number)) {
      return null
    }
    val parity = number.weekParity()
    if (listOf(panel?.parity, data?.parity).any {
        it != null && it != Week.BOTH && it != parity
      }
    ) {
      return null
    }
    return ObservedAcademicWeek(day, number, parity)
  }
  return panel?.copy(day = day) ?: data?.let { ObservedAcademicWeek(day, null, it.parity) }
}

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

internal fun TimeTable.dayInPeriod(day: Int, selectedWeek: Int? = null): ScheduleDayData? =
  (resolveDayInPeriod(day, selectedWeek) as? DayScheduleResult.Covered)?.data

private fun ScheduleSnapshot.isWithinPeriodCoverage(
  day: Int,
  anchor: Int?,
  weekNumber: Int?,
): Boolean {
  val beforeFirst = firstDay != null && day < firstDay
  val afterLast = lastDay != null && day > lastDay
  if (beforeFirst || afterLast) {
    return false
  }
  if (
    weekNumber != null &&
    (weekNumber < 1 || (semesterWeeks.isNotEmpty() && weekNumber !in semesterWeeks))
  ) {
    return false
  }
  if (semesterWeeks.isEmpty() && firstDay == null && lastDay == null) {
    return anchor != null && mondayOf(day) == mondayOf(anchor)
  }
  return true
}

internal fun TimeTable.resolveDayInPeriod(day: Int, selectedWeek: Int? = null): DayScheduleResult {
  val anchor = snapshot.anchorDay()
  val rawReferenceWeek = snapshot.referenceWeek
  if (rawReferenceWeek != null && rawReferenceWeek < 1) {
    return DayScheduleResult.Uncovered(day, ScheduleUncoveredReason.INCOMPATIBLE_CALENDAR)
  }
  val offset = if (selectedWeek != null && rawReferenceWeek != null) {
    selectedWeek - rawReferenceWeek
  } else {
    anchor?.let { anchorDay -> (mondayOf(day) - mondayOf(anchorDay)) / 7 } ?: 0
  }
  val weekNumber = selectedWeek ?: rawReferenceWeek?.let { reference -> reference + offset }
  if (!snapshot.isWithinPeriodCoverage(day, anchor, weekNumber)) {
    return DayScheduleResult.Uncovered(day, ScheduleUncoveredReason.OUTSIDE_COVERAGE)
  }
  val storedWeek = weekNumber?.let { number -> weekTables[number] }
  if (storedWeek != null) {
    return storedWeek.resolveDayInPeriod(day, selectedWeek = weekNumber)
  }
  if (
    snapshot.sourceWeekId != null &&
    snapshot.weekIds.isNotEmpty() &&
    weekNumber?.let(snapshot.weekIds::get) != snapshot.sourceWeekId
  ) {
    return DayScheduleResult.Uncovered(day, ScheduleUncoveredReason.MISSING_SCHEDULE_DATA)
  }
  return ScheduleDateQuery.evaluateDayLessons(
    day = day,
    snapshot = snapshot,
    weekdayLessons = lessonsForWeekday(weekdayIndex(day) + 1),
    weekNumber = weekNumber,
    parity = snapshot.parityAt(offset, weekNumber),
  )
}
