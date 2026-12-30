package ru.schedulekemsu.app

import ru.schedulekemsu.app.domain.model.AccountIdentity

/**
 * Distinguishes personal schedule availability from a covered empty day and from account role,
 * without assuming active study status or inventing unconfirmed educational statuses.
 */
internal enum class PersonalScheduleAvailability {
  UNKNOWN,
  AVAILABLE,
  EMPTY_SCHEDULE,
  NO_PERSONAL_SCHEDULE,
  ACCESS_RESTRICTED,
  TEMPORARILY_UNAVAILABLE,
}

internal data class SemesterDownload(val tables: List<TimeTable>, val complete: Boolean)

internal data class ScheduleSynchronization(
  val received: Set<Pair<ScheduleKind, Int>>,
  val unavailable: Set<Pair<ScheduleKind, Int>>,
  val personal: List<TimeTable>,
  val completed: Boolean,
  val personalAvailability: PersonalScheduleAvailability = PersonalScheduleAvailability.UNKNOWN,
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
