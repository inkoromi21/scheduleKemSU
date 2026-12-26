package ru.schedulekemsu.app.domain.calendar

import ru.schedulekemsu.app.AcademicPeriod
import ru.schedulekemsu.app.Lesson
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.ObservedAcademicWeek
import ru.schedulekemsu.app.ScheduleDayData
import ru.schedulekemsu.app.ScheduleSnapshot
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.Week
import ru.schedulekemsu.app.WeekRange
import ru.schedulekemsu.app.academicWeekForDay
import ru.schedulekemsu.app.calendarAnchor
import ru.schedulekemsu.app.compatibleWith
import ru.schedulekemsu.app.explicitLastLessonWeek
import ru.schedulekemsu.app.hasBrowserDay
import ru.schedulekemsu.app.hasConflictingObservations
import ru.schedulekemsu.app.isSavedBrowserMatrix
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.resolveDayInPeriod
import ru.schedulekemsu.app.tableOn
import ru.schedulekemsu.app.validObservationsFor
import ru.schedulekemsu.app.validParity
import ru.schedulekemsu.app.weekParity
import ru.schedulekemsu.app.weekdayIndex

internal enum class ScheduleUncoveredReason {
  NO_SCHEDULE,
  OUTSIDE_COVERAGE,
  MISSING_CALENDAR_ANCHOR,
  CONFLICTING_CALENDAR,
  INCOMPATIBLE_CALENDAR,
  MISSING_SCHEDULE_DATA,
  INDETERMINATE_DATA,
  CORRUPTED_DATA,
}

internal sealed interface DayScheduleResult {
  val day: Int

  data class Covered(
    override val day: Int,
    val data: ScheduleDayData,
    val hasCorruptedLessons: Boolean = false,
  ) : DayScheduleResult {
    val lessons: List<Lesson>
      get() = data.lessons
    val weekNumber: Int?
      get() = data.weekNumber
    val parity: Week?
      get() = data.parity
    val isEmpty: Boolean
      get() = data.lessons.isEmpty()
  }

  data class Uncovered(override val day: Int, val reason: ScheduleUncoveredReason) :
    DayScheduleResult
}

internal data class ScheduleRangeResult(
  val fromDay: Int,
  val toDay: Int,
  val days: List<DayScheduleResult>,
  val isValidRange: Boolean = true,
) {
  val isEmpty: Boolean
    get() = days.isEmpty()
  val coveredDays: List<DayScheduleResult.Covered>
    get() = days.filterIsInstance<DayScheduleResult.Covered>()
  val uncoveredDays: List<DayScheduleResult.Uncovered>
    get() = days.filterIsInstance<DayScheduleResult.Uncovered>()
  val isFullyCovered: Boolean
    get() = isValidRange &&
      days.isNotEmpty() &&
      days.all { result -> result is DayScheduleResult.Covered }
}

/**
 * Pure local query contract for resolving a cached [TimeTable] over a single day,
 * an academic week, or an arbitrary inclusive date range without network or Android dependencies.
 */
internal object ScheduleDateQuery {
  private const val DAYS_IN_WEEK = 7
  private const val LAST_DAY_OFFSET_IN_WEEK = 6
  const val MAX_RANGE_DAYS = 400

  fun daySchedule(
    table: TimeTable?,
    day: Int,
    calendar: LocalAcademicCalendar,
  ): DayScheduleResult {
    if (table == null) {
      return DayScheduleResult.Uncovered(day, ScheduleUncoveredReason.NO_SCHEDULE)
    }
    if (calendar.hasConflictingObservations()) {
      return DayScheduleResult.Uncovered(day, ScheduleUncoveredReason.CONFLICTING_CALENDAR)
    }

    val localResult = resolveLocalBrowserDay(table, day, calendar)
    if (localResult is DayScheduleResult.Covered) {
      return localResult
    }

    val explicitResult = resolveExplicitFallbackDay(table, day, calendar)
    if (explicitResult != null) {
      return explicitResult
    }

    return localResult
  }

  fun weekSchedule(
    table: TimeTable?,
    day: Int,
    calendar: LocalAcademicCalendar,
  ): ScheduleRangeResult {
    val mondayLong = day.toLong() - weekdayIndex(day).toLong()
    val sundayLong = mondayLong + LAST_DAY_OFFSET_IN_WEEK.toLong()
    if (mondayLong < Int.MIN_VALUE.toLong() || sundayLong > Int.MAX_VALUE.toLong()) {
      return ScheduleRangeResult(
        fromDay = day,
        toDay = day,
        days = emptyList(),
        isValidRange = false,
      )
    }
    return rangeSchedule(
      table = table,
      fromDay = mondayLong.toInt(),
      toDay = sundayLong.toInt(),
      calendar = calendar,
    )
  }

  fun rangeSchedule(
    table: TimeTable?,
    fromDay: Int,
    toDay: Int,
    calendar: LocalAcademicCalendar,
  ): ScheduleRangeResult {
    if (fromDay > toDay) {
      return ScheduleRangeResult(
        fromDay = fromDay,
        toDay = toDay,
        days = emptyList(),
        isValidRange = false,
      )
    }
    val spanDays = toDay.toLong() - fromDay.toLong() + 1L
    if (spanDays > MAX_RANGE_DAYS.toLong()) {
      return ScheduleRangeResult(
        fromDay = fromDay,
        toDay = toDay,
        days = emptyList(),
        isValidRange = false,
      )
    }
    val count = spanDays.toInt()
    val resolvedDays = ArrayList<DayScheduleResult>(count)
    for (offset in 0 until count) {
      resolvedDays += daySchedule(table, fromDay + offset, calendar)
    }
    return ScheduleRangeResult(
      fromDay = fromDay,
      toDay = toDay,
      days = resolvedDays,
      isValidRange = true,
    )
  }

  fun isDayCovered(table: TimeTable?, day: Int, calendar: LocalAcademicCalendar): Boolean =
    daySchedule(table, day, calendar) is DayScheduleResult.Covered

  internal fun resolveLocalBrowserDay(
    table: TimeTable,
    day: Int,
    calendar: LocalAcademicCalendar,
  ): DayScheduleResult {
    val period = calendar.period
    if (period != null && day !in period.firstDay..period.lastDay) {
      return DayScheduleResult.Uncovered(day, ScheduleUncoveredReason.OUTSIDE_COVERAGE)
    }
    val observations = calendar.validObservationsFor(day)
      ?: return DayScheduleResult.Uncovered(day, ScheduleUncoveredReason.CONFLICTING_CALENDAR)
    val calendarAnchor = observations.maxByOrNull { observation -> observation.day }
    val calendarWeek = calendarAnchor?.let { anchor -> academicWeekForDay(day, anchor, period) }
    if (calendarAnchor != null && calendarWeek == null) {
      return DayScheduleResult.Uncovered(day, ScheduleUncoveredReason.OUTSIDE_COVERAGE)
    }

    val browserTables = (listOf(table) + table.previousPeriods)
      .filter { candidate -> candidate.snapshot.isSavedBrowserMatrix() }
      .sortedWith(
        compareByDescending<TimeTable> { candidate -> candidate.snapshot.receivedAt ?: 0L }
          .thenByDescending { candidate -> candidate.snapshot.savedAt },
      )
    if (browserTables.isEmpty()) {
      return DayScheduleResult.Uncovered(day, ScheduleUncoveredReason.OUTSIDE_COVERAGE)
    }

    var fallbackReason = ScheduleUncoveredReason.OUTSIDE_COVERAGE
    for (candidate in browserTables) {
      val result = evaluateBrowserCandidate(
        candidate = candidate,
        day = day,
        period = period,
        calendarAnchor = calendarAnchor,
        calendarWeek = calendarWeek,
      )
      if (result is DayScheduleResult.Covered) {
        return result
      }
      if (result is DayScheduleResult.Uncovered) {
        if (result.reason.isTerminalForSelectedCandidate()) {
          return result
        }
        fallbackReason = pickMoreSpecificReason(fallbackReason, result.reason)
      }
    }
    return DayScheduleResult.Uncovered(day, fallbackReason)
  }

  private enum class LessonMatch {
    MATCHED,
    EXCLUDED,
    INDETERMINATE,
    CORRUPTED,
  }

  internal fun evaluateDayLessons(
    day: Int,
    snapshot: ScheduleSnapshot,
    weekdayLessons: List<Lesson>,
    weekNumber: Int?,
    parity: Week?,
  ): DayScheduleResult {
    val validLessons = mutableListOf<Lesson>()
    var hasIndeterminateLessons = false
    var hasCorruptedLessons = false

    for (lesson in weekdayLessons) {
      when (classifyLesson(lesson, weekNumber, parity)) {
        LessonMatch.MATCHED -> validLessons += lesson
        LessonMatch.EXCLUDED -> Unit
        LessonMatch.INDETERMINATE -> hasIndeterminateLessons = true
        LessonMatch.CORRUPTED -> hasCorruptedLessons = true
      }
    }

    if (hasIndeterminateLessons) {
      return DayScheduleResult.Uncovered(day, ScheduleUncoveredReason.INDETERMINATE_DATA)
    }
    if (validLessons.isEmpty() && hasCorruptedLessons) {
      return DayScheduleResult.Uncovered(day, ScheduleUncoveredReason.CORRUPTED_DATA)
    }
    return DayScheduleResult.Covered(
      day = day,
      data = ScheduleDayData(snapshot, validLessons, weekNumber, parity),
      hasCorruptedLessons = hasCorruptedLessons,
    )
  }

  private fun classifyLesson(lesson: Lesson, weekNumber: Int?, parity: Week?): LessonMatch {
    val parityKnown = parity != null && parity != Week.BOTH
    if (parityKnown && lesson.week != Week.BOTH && lesson.week != parity) {
      return LessonMatch.EXCLUDED
    }
    if (!parityKnown && lesson.week != Week.BOTH) {
      return LessonMatch.INDETERMINATE
    }
    return when (val weeks = lesson.weeks) {
      WeekRange.AllWeeks ->
        if (weekNumber == null || weekNumber > 0) LessonMatch.MATCHED else LessonMatch.EXCLUDED

      is WeekRange.Bounded -> when {
        weekNumber == null -> LessonMatch.INDETERMINATE
        weekNumber in weeks.first..weeks.last -> LessonMatch.MATCHED
        else -> LessonMatch.EXCLUDED
      }

      WeekRange.Invalid -> LessonMatch.CORRUPTED
    }
  }

  private fun evaluateBrowserCandidate(
    candidate: TimeTable,
    day: Int,
    period: AcademicPeriod?,
    calendarAnchor: ObservedAcademicWeek?,
    calendarWeek: ObservedAcademicWeek?,
  ): DayScheduleResult {
    if (!candidate.hasBrowserDay(day)) {
      return DayScheduleResult.Uncovered(day, ScheduleUncoveredReason.MISSING_SCHEDULE_DATA)
    }
    if (!candidate.snapshot.compatibleWith(period, calendarAnchor)) {
      return DayScheduleResult.Uncovered(day, ScheduleUncoveredReason.INCOMPATIBLE_CALENDAR)
    }
    val anchor = calendarAnchor ?: candidate.snapshot.calendarAnchor()
      ?: return DayScheduleResult.Uncovered(day, ScheduleUncoveredReason.MISSING_CALENDAR_ANCHOR)
    if (!anchor.validParity()) {
      return DayScheduleResult.Uncovered(day, ScheduleUncoveredReason.CONFLICTING_CALENDAR)
    }
    val week = calendarWeek ?: academicWeekForDay(day, anchor, period)
      ?: return DayScheduleResult.Uncovered(day, ScheduleUncoveredReason.OUTSIDE_COVERAGE)
    val weekNumber = week.number?.takeIf { number -> number > 0 }
      ?: return DayScheduleResult.Uncovered(day, ScheduleUncoveredReason.OUTSIDE_COVERAGE)
    if (period == null && !isWithinHeuristicBounds(day, anchor, candidate)) {
      return DayScheduleResult.Uncovered(day, ScheduleUncoveredReason.OUTSIDE_COVERAGE)
    }
    val parity = week.parity?.takeIf { value -> value != Week.BOTH } ?: weekNumber.weekParity()
    return evaluateDayLessons(
      day = day,
      snapshot = candidate.snapshot,
      weekdayLessons = candidate.lessonsForWeekday(weekdayIndex(day) + 1),
      weekNumber = weekNumber,
      parity = parity,
    )
  }

  private fun isWithinHeuristicBounds(
    day: Int,
    anchor: ObservedAcademicWeek,
    candidate: TimeTable,
  ): Boolean {
    val anchorNumber = anchor.number?.takeIf { number -> number > 0 } ?: return false
    val lastWeek = maxOf(anchorNumber, candidate.explicitLastLessonWeek() ?: anchorNumber)
    val anchorMonday = mondayOf(anchor.day)
    val firstDay = anchorMonday + DAYS_IN_WEEK * (1 - anchorNumber)
    val lastDay = anchorMonday + DAYS_IN_WEEK * (lastWeek - anchorNumber) + LAST_DAY_OFFSET_IN_WEEK
    return day in firstDay..lastDay
  }

  private fun resolveExplicitFallbackDay(
    table: TimeTable,
    day: Int,
    calendar: LocalAcademicCalendar,
  ): DayScheduleResult? {
    val explicit = table.tableOn(day, calendar.period) ?: return null
    if (explicit.snapshot.isSavedBrowserMatrix()) {
      // An explicitly loaded week with no number may only serve deterministic lessons.
      // A rejected numbered matrix must not bypass calendar checks through the legacy path.
      if (
        explicit.snapshot.referenceWeek != null ||
        !explicit.hasBrowserDay(day) ||
        !explicit.snapshot.compatibleWith(calendar.period, null)
      ) {
        return null
      }
    }
    return explicit.resolveDayInPeriod(day)
  }

  private fun ScheduleUncoveredReason.isTerminalForSelectedCandidate(): Boolean =
    this == ScheduleUncoveredReason.INDETERMINATE_DATA ||
      this == ScheduleUncoveredReason.CORRUPTED_DATA

  private fun pickMoreSpecificReason(
    current: ScheduleUncoveredReason,
    candidate: ScheduleUncoveredReason,
  ): ScheduleUncoveredReason =
    if (candidate.specificityRank() > current.specificityRank()) candidate else current

  private fun ScheduleUncoveredReason.specificityRank(): Int = when (this) {
    ScheduleUncoveredReason.NO_SCHEDULE -> 0
    ScheduleUncoveredReason.OUTSIDE_COVERAGE -> 1
    ScheduleUncoveredReason.MISSING_CALENDAR_ANCHOR -> 2
    ScheduleUncoveredReason.INCOMPATIBLE_CALENDAR -> 3
    ScheduleUncoveredReason.MISSING_SCHEDULE_DATA -> 4
    ScheduleUncoveredReason.CONFLICTING_CALENDAR -> 5
    ScheduleUncoveredReason.INDETERMINATE_DATA -> 6
    ScheduleUncoveredReason.CORRUPTED_DATA -> 7
  }
}
