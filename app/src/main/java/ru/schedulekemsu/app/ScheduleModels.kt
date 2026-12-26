package ru.schedulekemsu.app

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal enum class ScheduleKind(val title: String) {
    @SerialName("group") GROUP("Группа"),
    @SerialName("teacher") TEACHER("Преподаватель"),
    @SerialName("room") ROOM("Аудитория")
}

@Serializable
internal data class Choice(val id: Int, val name: String, val kind: ScheduleKind?) {
    val key get() = checkNotNull(kind) to id
    val title get() = "${kind?.title ?: "Факультет"}: $name"
}

@Serializable
internal enum class Week {
    @SerialName("odd") ODD,
    @SerialName("even") EVEN,
    @SerialName("both") BOTH
}

@Serializable
internal sealed interface LessonAudience {
    @Serializable
    @SerialName("unknown")
    data object Unknown : LessonAudience

    @Serializable
    @SerialName("wholeGroup")
    data object WholeGroup : LessonAudience

    @Serializable
    @SerialName("subgroups")
    data class Subgroups(val namesById: Map<Int, String?>) : LessonAudience {
        init {
            require(namesById.isNotEmpty())
        }
    }

    fun includesSubgroup(id: Int): Boolean? = when (this) {
        Unknown -> null
        WholeGroup -> true
        is Subgroups -> id in namesById
    }
}

internal sealed interface WeekRange {
  data object AllWeeks : WeekRange

  data class Bounded(val first: Int, val last: Int) : WeekRange {
    init {
      require(first > 0) { "Week range start must be positive: $first" }
      require(last >= first) { "Week range end ($last) must be >= start ($first)" }
    }
  }

  data object Invalid : WeekRange

  fun matchesWeek(weekNumber: Int?): Boolean = when (this) {
    AllWeeks -> weekNumber == null || weekNumber > 0
    is Bounded -> weekNumber == null || weekNumber in first..last
    Invalid -> false
  }

  // Room v8 stores first_week/last_week without schema changes:
  // (null, null) = AllWeeks, (first, last) = Bounded, (0, 0) = Invalid.
  fun storedBounds(): Pair<Int?, Int?> = when (this) {
    AllWeeks -> null to null
    is Bounded -> first to last
    Invalid -> INVALID_STORED_WEEK to INVALID_STORED_WEEK
  }

  companion object {
    private const val INVALID_STORED_WEEK = 0

    fun fromStoredBounds(firstWeek: Int?, lastWeek: Int?): WeekRange {
      if (firstWeek == null && lastWeek == null) {
        return AllWeeks
      }
      if (firstWeek != null && lastWeek != null && firstWeek > 0 && lastWeek >= firstWeek) {
        return Bounded(firstWeek, lastWeek)
      }
      return Invalid
    }
  }
}

internal data class Lesson(
    val number: Int,
    val time: String,
    val week: Week,
    val subject: String,
    val room: String? = null,
    val details: String = "",
  val weeks: WeekRange = WeekRange.AllWeeks,
    val lessonType: String? = null,
    val teacherName: String? = null,
    val groupName: String? = null,
    val periodType: String? = null,
    val audience: LessonAudience = LessonAudience.Unknown
) {
    fun participantLabel(kind: ScheduleKind): String? = when (kind) {
        ScheduleKind.GROUP -> groupName
        ScheduleKind.TEACHER -> teacherName
        ScheduleKind.ROOM -> null
    }
}

internal data class ScheduleDay(val name: String, val lessons: List<Lesson>, val number: Int)

internal data class AcademicPeriod(val key: String, val firstDay: Int, val lastDay: Int, val observedDay: Int)

internal data class ScheduleDirectoryEntry(
    val choice: Choice,
    val faculty: String? = null,
    val program: String? = null,
    val studyForm: String? = null,
    val department: String? = null,
    val course: Int? = null
)

internal data class ObservedAcademicWeek(val day: Int, val number: Int?, val parity: Week?)

internal data class LocalAcademicCalendar(
    val period: AcademicPeriod?,
    val observedWeeks: Map<Int, ObservedAcademicWeek>
)

internal data class ScheduleCalendarData(
    val day: Int,
    val week: Int?,
    val parity: Week?,
    val weekIds: Map<Int, Int>,
    val firstWeekId: Int?,
    val period: AcademicPeriod? = null
) {
    val currentWeekId get() = week?.let(weekIds::get)
    val periodKey get() = "weeks:${weekIds.values.sorted().joinToString(",")}"
}

internal data class ScheduleDayData(
    val snapshot: ScheduleSnapshot,
    val lessons: List<Lesson>,
    val weekNumber: Int?,
    val parity: Week?
)
