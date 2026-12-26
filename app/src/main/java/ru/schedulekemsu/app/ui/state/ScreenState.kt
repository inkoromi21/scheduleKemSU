package ru.schedulekemsu.app.ui.state

import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.AcademicPeriod
import ru.schedulekemsu.app.CacheUsage
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosAuthState
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.ObservedAcademicWeek
import ru.schedulekemsu.app.ProfileRequest
import ru.schedulekemsu.app.ProfileStudy
import ru.schedulekemsu.app.ScheduleDirectoryEntry
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.UserProfile
import ru.schedulekemsu.app.domain.calendar.ScheduleDateQuery
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.matchesTeacher
import ru.schedulekemsu.app.ui.design.AppThemeMode
import ru.schedulekemsu.app.ui.schedule.ScheduleSearchCategory

internal enum class ScheduleSection(val title: String) {
    OWN("Расписание"),
    PROFILE("Профиль")
}

internal data class ScheduleVisit(val id: Long, val selectedDay: Int?, val cacheReadWarning: String? = null)

internal data class ScheduleDayRequest(val key: Pair<ScheduleKind, Int>, val weekStart: Int)

internal data class PreviousSchedule(val choice: Choice?, val table: TimeTable?, val visit: ScheduleVisit?)


internal data class ScreenState(
    val cacheUsage: CacheUsage? = null,
    val cacheClearing: Boolean = false,
    val cacheUsageLoading: Boolean = false,
    val cacheMessage: String? = null,
    val themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    val themeMessage: String? = null,
    val profile: UserProfile? = null,
    val profileStudies: List<ProfileStudy>? = null,
    val profileStudiesLoading: Boolean = false,
    val profileLoading: Boolean = false,
    val profileCacheReading: Boolean = false,
    val pendingProfileParts: Set<ProfileRequest> = emptySet(),
    val profileMessage: String? = null,
    val profileRetryable: Boolean = false,
    val ready: Boolean = false,
    val busy: Boolean = false,
    val hasSession: Boolean = false,
    val accountLogin: String? = null,
    val accountType: AccountType? = null,
    val teacherName: String? = null,
    val section: ScheduleSection = ScheduleSection.OWN,
    val message: String? = null,
    val scheduleSearchVisible: Boolean = false,
    val scheduleSearchQuery: String = "",
    val scheduleSearchCategory: ScheduleSearchCategory = ScheduleSearchCategory.TEACHERS,
  val selectedDay: Int = kemerovoDay(),
    val schedule: TimeTable? = null,
    val saved: List<TimeTable> = emptyList(),
    val authStorageUnavailable: Boolean = false,
    val authorization: EiosAuthState = EiosAuthState(),
    val logoutPending: Boolean = false,
    val preparingSchedule: Boolean = false,
    val personalSyncActive: Boolean = false,
    val personalSyncOwner: Any? = null,
    val personalScheduleError: String? = null,
    val openedSchedule: Choice? = null,
    val scheduleVisit: ScheduleVisit? = null,
    val scheduleHistory: List<PreviousSchedule> = emptyList(),
    val directories: Map<Catalog, List<ScheduleDirectoryEntry>> = emptyMap(),
    val directoryLoading: Set<Catalog> = emptySet(),
    val directoryErrors: Map<Catalog, String> = emptyMap(),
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
    val partialScheduleUpdate: Boolean = false,
    val subgroupWrites: Set<Int> = emptySet(),
    val subgroupMessage: String? = null,
    val savedSubgroups: Map<Int, Int> = emptyMap()
) {
    val initialPersonalLoading: Boolean
        get() = hasSession && section == ScheduleSection.OWN && openedSchedule == null &&
            personalSyncActive && visibleSchedule == null && !authorization.phase.waitsForUser &&
            !offline && personalScheduleError == null

    val personalSchedules: List<TimeTable>
        get() = when {
            accountType == AccountType.TEACHER -> {
                val personal = saved.firstOrNull { table ->
                    table.snapshot.personal && table.choice.kind == ScheduleKind.TEACHER &&
                        teacherName?.let { table.choice.name.matchesTeacher(it) } == true
                }
                listOfNotNull(personal)
            }
            else -> {
                saved.filter { it.choice.kind == ScheduleKind.GROUP && it.snapshot.personal }
            }
        }

    val showScheduleSearch: Boolean
        get() = section == ScheduleSection.OWN && scheduleSearchVisible

    val visibleSchedule: TimeTable?
        get() = schedule.takeIf { section == ScheduleSection.OWN }

    val refreshableSchedule: Choice?
        get() = openedSchedule ?: schedule?.choice

    val academicCalendar: LocalAcademicCalendar
        get() = LocalAcademicCalendar(academicPeriod, observedWeeks)

    val personalStudentTimetable: TimeTable?
        get() = schedule?.takeIf {
            accountType == AccountType.STUDENT && section == ScheduleSection.OWN && openedSchedule == null &&
                it.snapshot.personal && it.choice.kind == ScheduleKind.GROUP
        }

    fun hasSameAccount(session: Session?): Boolean =
        accountLogin == session?.login && accountType == session?.role && teacherName == session?.teacherName

    fun resolvesStudent(session: Session?): Boolean =
        session != null && accountLogin == session.login && accountType == null &&
            session.role == AccountType.STUDENT && teacherName == session.teacherName

    fun withAccount(session: Session?): ScreenState {
        if (hasSameAccount(session)) return this
        // A legacy session can acquire its student role during the first successful sync.
        if (resolvesStudent(session)) return copy(accountType = AccountType.STUDENT)
        return copy(
            accountLogin = session?.login,
            subgroupWrites = emptySet(), subgroupMessage = null,
            saved = emptyList(), partialScheduleUpdate = false, academicPeriod = null, observedWeeks = emptyMap(),
            accountType = session?.role, teacherName = session?.teacherName,
            profileStudies = null, profileStudiesLoading = false,
            schedule = null, openedSchedule = null, scheduleVisit = null, scheduleHistory = emptyList(),
            refreshMessages = emptyMap(), dayMessages = emptyMap(),
            directoryErrors = emptyMap(), profileMessage = null, profileRetryable = false,
      message = null,
            refreshErrors = emptySet(), dayLoadFailures = emptySet(),
            manualRefreshes = emptyMap(), dayLoads = emptyMap(), openingSchedules = emptySet(),
            personalSyncActive = false, personalSyncOwner = null, personalScheduleError = null
        )
    }

    fun withSavedSchedules(tables: List<TimeTable>): ScreenState {
        val history = scheduleHistory.map { entry ->
            val key = (entry.choice ?: entry.table?.choice)?.key
            val table = tables.firstOrNull { it.choice.key == key }
            if (table == null) entry else entry.copy(table = table)
        }
        openedSchedule?.let { opened ->
            val selected = tables.firstOrNull { it.choice.key == opened.key } ?: schedule
            val available = if (selected != null && tables.none { it.choice.key == opened.key }) tables + selected else tables
            return copy(saved = available, schedule = selected, scheduleHistory = history)
        }
        val currentKey = schedule?.choice?.key
        val available = copy(saved = tables).personalSchedules
        val selected = available.firstOrNull { it.choice.key == currentKey } ?: available.firstOrNull()
        return copy(saved = tables, schedule = selected, scheduleHistory = history)
    }

    fun afterSynchronization(tables: List<TimeTable>, screenStarted: Boolean, session: Session? = null): ScreenState {
        val updated = session?.let { withAccount(it) } ?: this
        if (screenStarted && updated.visibleSchedule != null) return updated
        return updated.withSavedSchedules(tables)
    }

    fun withNavigationSection(section: ScheduleSection): ScreenState =
        if (this.section == section) this else copy(section = section)

    fun withScheduleSearchQuery(query: String): ScreenState =
        if (scheduleSearchQuery == query) this else copy(scheduleSearchQuery = query)

    fun withScheduleSearchCategory(category: ScheduleSearchCategory): ScreenState =
        if (scheduleSearchCategory == category) this else copy(scheduleSearchCategory = category)

    fun withScheduleSearchVisibility(visible: Boolean): ScreenState =
        if (scheduleSearchVisible == visible) this else copy(scheduleSearchVisible = visible)

  fun withSelectedDay(day: Int): ScreenState {
    val updatedVisit = scheduleVisit?.let { visit ->
      if (visit.selectedDay == day) visit else visit.copy(selectedDay = day)
    }
    return if (selectedDay == day && updatedVisit == scheduleVisit) {
      this
    } else {
      copy(selectedDay = day, scheduleVisit = updatedVisit)
    }
  }

  fun withScheduleVisitDay(visitId: Long, day: Int): ScreenState {
    val visit = scheduleVisit ?: return this
    if (visit.id != visitId || (visit.selectedDay == day && selectedDay == day)) {
      return this
    }
    return copy(selectedDay = day, scheduleVisit = visit.copy(selectedDay = day))
  }

    fun withRestoredSchedule(previous: PreviousSchedule?, history: List<PreviousSchedule>): ScreenState = copy(
        schedule = previous?.table,
        openedSchedule = previous?.choice,
        message = null,
    selectedDay = previous?.visit?.selectedDay ?: selectedDay,
        scheduleVisit = previous?.visit,
        scheduleHistory = history
    )

    fun resetScheduleSearchState(): ScreenState =
        withScheduleSearchQuery("").withScheduleSearchCategory(ScheduleSearchCategory.TEACHERS)
}

internal fun ScreenState.withScheduleRefreshFinished(
    key: Pair<ScheduleKind, Int>, dayRequest: ScheduleDayRequest?
): ScreenState = copy(
    manualRefreshes = if (dayRequest == null || manualRefreshes[key] == dayRequest) manualRefreshes - key else manualRefreshes,
    dayLoads = if (dayRequest != null && dayLoads[key] == dayRequest) dayLoads - key else dayLoads
)

internal enum class ScheduleRefreshSlot { MANUAL, DAY }

internal data class ScheduleRefreshSlotKey(
    val scheduleKey: Pair<ScheduleKind, Int>,
    val slot: ScheduleRefreshSlot
)

internal fun ScreenState.withScheduleRefreshSlotStarted(
    key: Pair<ScheduleKind, Int>,
    target: ScheduleDayRequest,
    slot: ScheduleRefreshSlot,
    userRequested: Boolean
): ScreenState = when (slot) {
    ScheduleRefreshSlot.MANUAL -> copy(
        manualRefreshes = if (userRequested) manualRefreshes + (key to target) else manualRefreshes - key
    )
    ScheduleRefreshSlot.DAY -> copy(
        dayLoads = dayLoads + (key to target),
        dayLoadFailures = dayLoadFailures - target
    )
}

internal fun ScreenState.withScheduleRefreshFinished(
    key: Pair<ScheduleKind, Int>,
    target: ScheduleDayRequest,
    slot: ScheduleRefreshSlot
): ScreenState = when (slot) {
    ScheduleRefreshSlot.MANUAL -> if (manualRefreshes[key] == target) copy(manualRefreshes = manualRefreshes - key) else this
    ScheduleRefreshSlot.DAY -> if (dayLoads[key] == target) copy(dayLoads = dayLoads - key) else this
}

internal fun ScreenState.withPersonalSyncFinished(owner: Any): ScreenState =
    if (personalSyncOwner !== owner) this
    else copy(personalSyncActive = false, personalSyncOwner = null)

internal fun ScreenState.withRefreshWarning(key: Pair<ScheduleKind, Int>, warning: String?): ScreenState =
    if (warning == null) copy(refreshErrors = refreshErrors - key, refreshMessages = refreshMessages - key)
    else copy(refreshErrors = refreshErrors + key, refreshMessages = refreshMessages + (key to warning))

internal fun ScreenState.withDayResult(target: ScheduleDayRequest, warning: String?): ScreenState =
    if (warning == null) copy(
        dayLoadFailures = dayLoadFailures - target, dayMessages = dayMessages - target,
        scheduleVisit = if (openedSchedule?.key == target.key) scheduleVisit?.copy(cacheReadWarning = null) else scheduleVisit
    )
    else copy(dayLoadFailures = dayLoadFailures + target, dayMessages = dayMessages + (target to warning))

internal fun ScreenState.withScheduleFailure(
    target: ScheduleDayRequest, selectedDay: Int, slot: ScheduleRefreshSlot, warning: String
): ScreenState = when {
  refreshableSchedule?.key != target.key -> this

  !ScheduleDateQuery.isDayCovered(visibleSchedule, selectedDay, academicCalendar) ->
    withDayResult(target, warning)

  slot == ScheduleRefreshSlot.MANUAL -> withRefreshWarning(target.key, warning)

  else -> this
}
