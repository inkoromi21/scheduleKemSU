package ru.schedulekemsu.app

internal data class SemesterDownload(val tables: List<TimeTable>, val complete: Boolean)

internal data class ScheduleSynchronization(
    val received: Set<Pair<ScheduleKind, Int>>,
    val unavailable: Set<Pair<ScheduleKind, Int>>,
    val personal: List<TimeTable>,
    val completed: Boolean
)

internal data class RestoredLocalData(
    val session: Session,
    val selectedSubgroups: Map<Int, Int>,
    val schedules: List<TimeTable>,
    val academicPeriod: AcademicPeriod?,
    val observedWeeks: Map<Int, ObservedAcademicWeek>,
    val profile: UserProfile?
)
