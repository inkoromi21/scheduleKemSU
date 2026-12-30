package ru.schedulekemsu.app.presentation.schedule

import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.PersonalScheduleAvailability
import ru.schedulekemsu.app.ScheduleKind

internal enum class ScheduleSection(val title: String) {
  OWN("Расписание"),
  PROFILE("Профиль"),
}

internal data class ScheduleVisit(
  val id: Long,
  val selectedDay: Int?,
  val choice: Choice,
  val cacheReadWarning: String? = null,
)

internal data class ScheduleDayRequest(val key: Pair<ScheduleKind, Int>, val weekStart: Int)

internal enum class ScheduleRefreshSlot {
  MANUAL,
  DAY,
}

internal data class ScheduleRefreshSlotKey(
  val scheduleKey: Pair<ScheduleKind, Int>,
  val slot: ScheduleRefreshSlot,
)

/** Personal sync lifetime is independent of visible MANUAL and DAY requests. */
internal data class PersonalSyncState(
  val preparing: Boolean = false,
  val owner: Any? = null,
  val error: String? = null,
  val partial: Boolean = false,
  val availability: PersonalScheduleAvailability = PersonalScheduleAvailability.UNKNOWN,
)
