package ru.schedulekemsu.app.presentation.schedule

import ru.schedulekemsu.app.AcademicPeriod
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.ObservedAcademicWeek
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.domain.calendar.ScheduleDateQuery
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.domain.model.EiosAuthState
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.matchesTeacher
import ru.schedulekemsu.app.mondayOf

/**
 * Immutable display inputs for a single owner, including its selected day, loading indicators,
 * and refresh errors. Calendar coverage queries delegate exclusively to [ScheduleDateQuery].
 */
internal data class ScheduleDisplay(
  val hasSession: Boolean = false,
  val busy: Boolean = false,
  val logoutPending: Boolean = false,
  val cacheClearing: Boolean = false,
  val account: AccountIdentity? = null,
  val section: ScheduleSection = ScheduleSection.OWN,
  val message: String? = null,
  val selectedDay: Int = kemerovoDay(),
  val schedule: TimeTable? = null,
  val saved: List<TimeTable> = emptyList(),
  val authorization: EiosAuthState = EiosAuthState(),
  val sync: PersonalSyncState = PersonalSyncState(),
  val scheduleVisit: ScheduleVisit? = null,
  val academicPeriod: AcademicPeriod? = null,
  val observedWeeks: Map<Int, ObservedAcademicWeek> = emptyMap(),
  val refreshMessages: Map<Pair<ScheduleKind, Int>, String> = emptyMap(),
  val dayMessages: Map<ScheduleDayRequest, String> = emptyMap(),
  val refreshErrors: Set<Pair<ScheduleKind, Int>> = emptySet(),
  val manualRefreshes: Map<Pair<ScheduleKind, Int>, ScheduleDayRequest> = emptyMap(),
  val openingSchedules: Set<Pair<ScheduleKind, Int>> = emptySet(),
  val dayLoadFailures: Set<ScheduleDayRequest> = emptySet(),
  val dayLoads: Map<Pair<ScheduleKind, Int>, ScheduleDayRequest> = emptyMap(),
  val offline: Boolean = false,
  val savedSubgroups: Map<Int, Int> = emptyMap(),
) {
  val openedSchedule get() = scheduleVisit?.choice
  val personalSyncActive get() = sync.owner != null

  val initialPersonalLoading: Boolean
    get() = hasSession &&
      section == ScheduleSection.OWN &&
      openedSchedule == null &&
      personalSyncActive &&
      visibleSchedule == null &&
      !authorization.phase.waitsForUser &&
      !offline &&
      sync.error == null

  val personalSchedules: List<TimeTable>
    get() = saved.personalSchedulesFor(account)

  val visibleSchedule: TimeTable?
    get() = schedule.takeIf { section == ScheduleSection.OWN }

  val refreshableSchedule: Choice?
    get() = openedSchedule ?: schedule?.choice

  val academicCalendar: LocalAcademicCalendar
    get() = LocalAcademicCalendar(academicPeriod, observedWeeks)

  val personalStudentTimetable: TimeTable?
    get() = schedule?.takeIf { table ->
      account?.role == AccountType.STUDENT &&
        section == ScheduleSection.OWN &&
        openedSchedule == null &&
        table.snapshot.personal &&
        table.choice.kind == ScheduleKind.GROUP
    }

  fun hasSameAccount(owner: AccountIdentity?): Boolean = account == owner

  /** Only a same-generation student refinement may retain the visit and pending work. */
  fun resolvesStudent(owner: AccountIdentity?): Boolean =
    account?.role == null && owner?.role == AccountType.STUDENT &&
      account?.matchesScheduleAccount(owner) == true

  fun withAccount(owner: AccountIdentity?): ScheduleDisplay {
    if (hasSameAccount(owner)) {
      return this
    }
    if (resolvesStudent(owner)) {
      return copy(account = owner)
    }
    return copy(
      account = owner,
      selectedDay = kemerovoDay(),
      section = ScheduleSection.OWN,
      savedSubgroups = emptyMap(),
      saved = emptyList(),
      academicPeriod = null,
      observedWeeks = emptyMap(),
      schedule = null,
      scheduleVisit = null,
      sync = PersonalSyncState(),
      refreshMessages = emptyMap(),
      dayMessages = emptyMap(),
      message = null,
      refreshErrors = emptySet(),
      dayLoadFailures = emptySet(),
      manualRefreshes = emptyMap(),
      dayLoads = emptyMap(),
      openingSchedules = emptySet(),
    )
  }

  fun withSavedSchedules(tables: List<TimeTable>): ScheduleDisplay {
    openedSchedule?.let { opened ->
      val selected = tables.firstOrNull { it.choice.key == opened.key } ?: schedule
      val available = if (selected != null && tables.none { it.choice.key == opened.key }) {
        tables + selected
      } else {
        tables
      }
      return copy(saved = available, schedule = selected)
    }
    val currentKey = schedule?.choice?.key
    val available = tables.personalSchedulesFor(account)
    val selected = available.firstOrNull { it.choice.key == currentKey } ?: available.firstOrNull()
    return copy(saved = available, schedule = selected)
  }

  fun afterSynchronization(
    tables: List<TimeTable>,
    screenStarted: Boolean,
    owner: AccountIdentity? = null,
  ): ScheduleDisplay {
    val updated = owner?.let { withAccount(it) } ?: this
    if (screenStarted && updated.visibleSchedule != null) {
      return updated
    }
    return updated.withSavedSchedules(tables)
  }

  fun withNavigationSection(section: ScheduleSection): ScheduleDisplay =
    if (this.section == section) {
      this
    } else {
      copy(section = section)
    }

  fun withSelectedDay(day: Int): ScheduleDisplay {
    val updatedVisit = scheduleVisit?.let { visit ->
      if (visit.selectedDay == day) {
        visit
      } else {
        visit.copy(selectedDay = day)
      }
    }
    return if (selectedDay == day && updatedVisit == scheduleVisit) {
      this
    } else {
      copy(selectedDay = day, scheduleVisit = updatedVisit)
    }
  }

  fun withScheduleVisitDay(visitId: Long, day: Int): ScheduleDisplay {
    val visit = scheduleVisit ?: return this
    if (visit.id != visitId || (visit.selectedDay == day && selectedDay == day)) {
      return this
    }
    return copy(selectedDay = day, scheduleVisit = visit.copy(selectedDay = day))
  }

  fun isDayCovered(day: Int = selectedDay): Boolean =
    ScheduleDateQuery.isDayCovered(visibleSchedule, day, academicCalendar)

  private fun missingDay(day: Int): Boolean =
    academicPeriod?.let { day > it.lastDay } != true && !isDayCovered(day)

  fun isLoadingForDay(day: Int = selectedDay, missing: Boolean = missingDay(day)): Boolean {
    if (initialPersonalLoading) {
      return true
    }
    val key = refreshableSchedule?.key ?: return false
    if (!missing) {
      return false
    }
    val target = ScheduleDayRequest(key, mondayOf(day))
    return key in openingSchedules || dayLoads[key] == target || manualRefreshes[key] == target
  }

  fun needsEnsureForDay(day: Int = selectedDay, missing: Boolean = missingDay(day)): Boolean {
    if (!hasSession ||
      section != ScheduleSection.OWN ||
      offline ||
      authorization.phase.waitsForUser ||
      cacheClearing ||
      logoutPending
    ) {
      return false
    }
    val key = refreshableSchedule?.key ?: return false
    if (!missing) {
      return false
    }
    val target = ScheduleDayRequest(key, mondayOf(day))
    return target !in dayLoadFailures &&
      key !in openingSchedules &&
      key !in dayLoads &&
      manualRefreshes[key] != target
  }
}

internal fun ScheduleDisplay.withScheduleRefreshSlotStarted(
  key: Pair<ScheduleKind, Int>,
  target: ScheduleDayRequest,
  slot: ScheduleRefreshSlot,
  userRequested: Boolean,
): ScheduleDisplay = when (slot) {
  ScheduleRefreshSlot.MANUAL -> copy(
    manualRefreshes = if (userRequested) {
      manualRefreshes + (key to target)
    } else {
      manualRefreshes - key
    },
  )

  ScheduleRefreshSlot.DAY -> copy(
    dayLoads = dayLoads + (key to target),
    dayLoadFailures = dayLoadFailures - target,
  )
}

internal fun ScheduleDisplay.withScheduleRefreshFinished(
  key: Pair<ScheduleKind, Int>,
  target: ScheduleDayRequest,
  slot: ScheduleRefreshSlot,
): ScheduleDisplay = when (slot) {
  ScheduleRefreshSlot.MANUAL -> if (manualRefreshes[key] == target) {
    copy(manualRefreshes = manualRefreshes - key)
  } else {
    this
  }

  ScheduleRefreshSlot.DAY -> if (dayLoads[key] == target) {
    copy(dayLoads = dayLoads - key)
  } else {
    this
  }
}

internal fun ScheduleDisplay.withPersonalSyncFinished(owner: Any): ScheduleDisplay =
  if (sync.owner !== owner) {
    this
  } else {
    copy(sync = sync.copy(owner = null))
  }

internal fun ScheduleDisplay.withRefreshWarning(
  key: Pair<ScheduleKind, Int>,
  warning: String?,
): ScheduleDisplay = if (warning == null) {
  copy(refreshErrors = refreshErrors - key, refreshMessages = refreshMessages - key)
} else {
  copy(refreshErrors = refreshErrors + key, refreshMessages = refreshMessages + (key to warning))
}

internal fun ScheduleDisplay.withDayResult(
  target: ScheduleDayRequest,
  warning: String?,
): ScheduleDisplay = if (warning == null) {
  copy(
    dayLoadFailures = dayLoadFailures - target,
    dayMessages = dayMessages - target,
    scheduleVisit = if (openedSchedule?.key == target.key) {
      scheduleVisit?.copy(cacheReadWarning = null)
    } else {
      scheduleVisit
    },
  )
} else {
  copy(
    dayLoadFailures = dayLoadFailures + target,
    dayMessages = dayMessages + (target to warning),
  )
}

internal fun ScheduleDisplay.withScheduleFailure(
  target: ScheduleDayRequest,
  selectedDay: Int,
  slot: ScheduleRefreshSlot,
  warning: String,
): ScheduleDisplay = when {
  refreshableSchedule?.key != target.key -> this

  !ScheduleDateQuery.isDayCovered(visibleSchedule, selectedDay, academicCalendar) ->
    withDayResult(target, warning)

  slot == ScheduleRefreshSlot.MANUAL -> withRefreshWarning(target.key, warning)

  else -> this
}

internal fun List<TimeTable>.personalSchedulesFor(account: AccountIdentity?): List<TimeTable> =
  when (account?.role) {
    AccountType.TEACHER -> {
      val personal = firstOrNull { table ->
        table.snapshot.personal &&
          table.choice.kind == ScheduleKind.TEACHER &&
          account.teacherName?.let { name -> table.choice.name.matchesTeacher(name) } == true
      }
      listOfNotNull(personal)
    }

    else -> filter { table ->
      table.choice.kind == ScheduleKind.GROUP && table.snapshot.personal
    }
  }
