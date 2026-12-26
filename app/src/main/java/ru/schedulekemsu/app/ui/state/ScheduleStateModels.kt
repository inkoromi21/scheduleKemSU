package ru.schedulekemsu.app.ui.state

import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.TimeTable

internal enum class ScheduleSection(val title: String) {
  OWN("Расписание"),
  PROFILE("Профиль"),
}

internal data class ScheduleVisit(
  val id: Long,
  val selectedDay: Int?,
  val cacheReadWarning: String? = null,
)

internal data class ScheduleDayRequest(val key: Pair<ScheduleKind, Int>, val weekStart: Int)

internal data class PreviousSchedule(
  val choice: Choice?,
  val table: TimeTable?,
  val visit: ScheduleVisit?,
)

internal enum class ScheduleRefreshSlot {
  MANUAL,
  DAY,
}

internal data class ScheduleRefreshSlotKey(
  val scheduleKey: Pair<ScheduleKind, Int>,
  val slot: ScheduleRefreshSlot,
)
