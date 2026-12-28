package ru.schedulekemsu.app

import ru.schedulekemsu.app.domain.model.AccountIdentity

internal data class SemesterDownload(val tables: List<TimeTable>, val complete: Boolean)

internal data class ScheduleSynchronization(
    val received: Set<Pair<ScheduleKind, Int>>,
    val unavailable: Set<Pair<ScheduleKind, Int>>,
    val personal: List<TimeTable>,
    val completed: Boolean
)

/** Local data verified against one account generation. Contains no session credentials. */
internal data class RestoredLocalData(
  val account: AccountIdentity,
  val selectedSubgroups: Map<Int, Int>,
  val schedules: List<TimeTable>,
  val academicPeriod: AcademicPeriod?,
  val observedWeeks: Map<Int, ObservedAcademicWeek>,
  val profile: UserProfile?,
)
