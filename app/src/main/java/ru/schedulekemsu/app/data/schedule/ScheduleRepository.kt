package ru.schedulekemsu.app.data.schedule

import kotlinx.coroutines.withContext
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.CacheFreshness
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosHttpFailure
import ru.schedulekemsu.app.EiosRefreshFailure
import ru.schedulekemsu.app.EiosSessionUnavailable
import ru.schedulekemsu.app.EiosTransientFailure
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.NetworkClock
import ru.schedulekemsu.app.NetworkOperation
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.ScheduleCalendarData
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleSynchronization
import ru.schedulekemsu.app.SemesterDownload
import ru.schedulekemsu.app.SystemNetworkClock
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.data.calendar.AcademicCalendarRepository
import ru.schedulekemsu.app.data.network.EiosAuthorizedClient
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.schedule.load.ScheduleTableLoader
import ru.schedulekemsu.app.data.study.StudyRepository
import ru.schedulekemsu.app.domain.calendar.DayScheduleResult
import ru.schedulekemsu.app.domain.calendar.ScheduleDateQuery
import ru.schedulekemsu.app.domain.calendar.ScheduleRangeResult
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.findTeacher
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.mondayOf

internal class ScheduleRepository(
  private val authorizedClient: EiosAuthorizedClient,
  private val requestGate: ScheduleRequestGate,
  val calendarRepository: AcademicCalendarRepository,
  val cacheStore: ScheduleCacheStore,
  private val studyRepository: StudyRepository,
  private val policy: NetworkPolicy = NetworkPolicy(),
  private val clock: NetworkClock = SystemNetworkClock,
  private val loadCatalog: suspend (Catalog) -> List<Choice> = { emptyList() },
  val tableLoader: ScheduleTableLoader,
) {
  private val freshness = CacheFreshness(policy)

  val supportsPerWeekDownload: Boolean
    get() = requestGate.supportsPerWeekDownload

  fun isPersonalScheduleFresh(cached: List<TimeTable>): Boolean {
    val personal = cached.filter { table -> table.snapshot.personal }
    if (personal.isEmpty()) {
      return false
    }
    val now = clock.epochMillis()
    return personal.all { table -> freshness.personalSchedule(table.snapshot.receivedAt, now) }
  }

  fun shouldRefreshPersonalSchedule(cached: List<TimeTable>, force: Boolean = false): Boolean {
    if (force) {
      return true
    }
    val personal = cached.filter { table -> table.snapshot.personal }
    return personal.isEmpty() || !isPersonalScheduleFresh(personal)
  }

  fun shouldRefreshRelatedSchedule(table: TimeTable, force: Boolean = false): Boolean =
    freshness.shouldRefresh(
      force = force,
      hasRequiredData = table.snapshot.receivedAt != null,
      lastSuccess = table.snapshot.receivedAt,
      now = clock.epochMillis(),
      ttl = policy.relatedScheduleSyncInterval,
    )

  fun queryDay(table: TimeTable?, day: Int, calendar: LocalAcademicCalendar): DayScheduleResult =
    ScheduleDateQuery.daySchedule(table, day, calendar)

  fun queryWeek(
    table: TimeTable?,
    day: Int,
    calendar: LocalAcademicCalendar,
  ): ScheduleRangeResult = ScheduleDateQuery.weekSchedule(table, day, calendar)

  fun queryRange(
    table: TimeTable?,
    fromDay: Int,
    toDay: Int,
    calendar: LocalAcademicCalendar,
  ): ScheduleRangeResult = ScheduleDateQuery.rangeSchedule(table, fromDay, toDay, calendar)

  fun isDayCovered(table: TimeTable?, day: Int, calendar: LocalAcademicCalendar): Boolean =
    ScheduleDateQuery.isDayCovered(table, day, calendar)

  fun needsNetworkLoadForDay(
    table: TimeTable?,
    day: Int,
    calendar: LocalAcademicCalendar,
  ): Boolean = !isDayCovered(table, day, calendar)

  suspend fun loadDayIfUncovered(
    choice: Choice,
    cached: TimeTable?,
    knownPersonal: Boolean,
    day: Int,
    calendar: LocalAcademicCalendar,
  ): TimeTable {
    if (cached != null && isDayCovered(cached, day, calendar)) {
      return cached
    }
    return loadRequestedSchedule(
      choice = choice,
      knownPersonal = knownPersonal,
      selectedDay = day,
    )
  }

  // Missing days belong to the DAY slot. A silent TTL refresh has no manual
  // indicator, so starting it too would let the screen request the same day.
  fun shouldRefreshOnOpen(table: TimeTable, day: Int, calendar: LocalAcademicCalendar): Boolean =
    !table.snapshot.personal &&
      isDayCovered(table, day, calendar) &&
      shouldRefreshRelatedSchedule(table)

  suspend fun refreshSchedules(
    selected: Choice?,
    onUnavailable: (Choice, Exception) -> Unit = { _, _ -> },
    onTable: suspend (TimeTable) -> Unit = {},
    shouldContinue: () -> Boolean = { true },
  ): List<TimeTable> = requestGate.withBatch {
    authorizedClient.ensureSessionReady()
    val start = cacheStore.capture()
    val previous = start.account ?: return@withBatch emptyList()
    if (!supportsPerWeekDownload) {
      return@withBatch refreshSingleWeekSchedule(start, onTable, shouldContinue)
    }
    val groups = if (previous.role != AccountType.TEACHER) {
      studyRepository.loadOwnGroups(previous)
    } else {
      emptyList()
    }
    val current = authorizedClient.currentAccount() ?: return@withBatch emptyList()
    if (!previous.matchesScheduleAccount(current)) {
      return@withBatch emptyList()
    }
    // Legacy sessions may have valid tokens but no saved profile or password.
    val account = if (groups.isNotEmpty()) {
      authorizedClient.recognizeStudentIfUnresolved(current)
    } else {
      current
    }
    val own = resolveOwnChoices(account, groups)
    // A catalog request may have renewed the session and received a different profile.
    val browsed = selected?.takeIf { choice ->
      account.role == AccountType.STUDENT &&
        (choice.kind == ScheduleKind.GROUP || choice.kind == ScheduleKind.TEACHER)
    }
    if (!cacheStore.rememberPersonalKeys(start, own)) {
      return@withBatch emptyList()
    }
    loadChoicesForRefresh(
      account = account,
      choices = (own + listOfNotNull(browsed)).distinctBy(Choice::key),
      onUnavailable = onUnavailable,
      onTable = onTable,
      shouldContinue = shouldContinue,
    )
  }

  suspend fun synchronizeSchedules(
    cached: List<TimeTable>,
    stillCurrent: () -> Boolean,
    persist: suspend (List<TimeTable>, () -> Boolean) -> List<TimeTable>,
    onUnavailable: (Choice, Exception) -> Unit = { _, _ -> },
    onTable: suspend (TimeTable) -> Unit = {},
    onSemester: suspend (Choice) -> Unit = {},
  ): ScheduleSynchronization {
    val received = mutableSetOf<Pair<ScheduleKind, Int>>()
    val unavailable = mutableSetOf<Pair<ScheduleKind, Int>>()
    var known = cached
    refreshSchedules(
      selected = null,
      shouldContinue = stillCurrent,
      onUnavailable = { choice, error ->
        if (stillCurrent()) {
          unavailable += choice.key
          onUnavailable(choice, error)
        }
      },
      onTable = { table ->
        if (!stillCurrent()) {
          return@refreshSchedules
        }
        val saved = persist(listOf(table), stillCurrent)
        val stored = saved.firstOrNull() ?: return@refreshSchedules
        known = (saved + known).distinctBy { entry -> entry.choice.key }
        received += stored.choice.key
        onTable(stored)
      },
    )
    val choicesToDownload = known
      .filter { table -> supportsPerWeekDownload && table.choice.key in received }
      .map(TimeTable::choice)
    for (choice in choicesToDownload) {
      if (!stillCurrent()) {
        break
      }
      val cachedTable = known.firstOrNull { table -> table.choice.key == choice.key }
      val semester = withContext(
        NetworkWork(NetworkPriority.SYNC, NetworkOperation.PERSONAL_SCHEDULE),
      ) {
        loadMissingSemester(choice, cachedTable)
      }
      val saved = persist(semester.tables, stillCurrent)
      known = (saved + known).distinctBy { entry -> entry.choice.key }
      if (!semester.complete) {
        unavailable += choice.key
      }
      onSemester(choice)
    }
    val completed = stillCurrent()
    return ScheduleSynchronization(
      received = received,
      unavailable = unavailable,
      personal = known.filter { table ->
        table.snapshot.personal && table.choice.key in received
      },
      completed = completed,
    )
  }

  suspend fun loadRequestedSchedule(
    choice: Choice,
    knownPersonal: Boolean,
    selectedDay: Int? = null,
  ): TimeTable = requestGate.withBatch {
    tableLoader.load(
      choice = choice,
      knownPersonal = knownPersonal,
      selectedDay = selectedDay,
    )
  }

  suspend fun loadMissingSemester(
    choice: Choice,
    cached: TimeTable?,
    preferredDay: Int? = null,
    onFirstTable: suspend (TimeTable) -> Unit = {},
  ): SemesterDownload = requestGate.withBatch {
    val account = authorizedClient.currentAccount() ?: throw EiosSessionUnavailable()
    if (!supportsPerWeekDownload) {
      return@withBatch SemesterDownload(emptyList(), false)
    }
    val calendar = calendarRepository.universityCalendar()
    val candidates = listOfNotNull(cached) + cached?.previousPeriods.orEmpty()
    val matching = candidates.firstOrNull { table ->
      table.snapshot.periodKey == calendar.periodKey
    }
    val personal = cached?.choice?.key == choice.key && cached?.snapshot?.personal == true
    if (choice.kind != ScheduleKind.GROUP) {
      return@withBatch loadMissingNonGroupSemester(
        account = account,
        choice = choice,
        personal = personal,
        calendar = calendar,
        matching = matching,
        onFirstTable = onFirstTable,
      )
    }
    loadMissingGroupWeeks(
      account = account,
      choice = choice,
      personal = personal,
      calendar = calendar,
      matching = matching,
      preferredDay = preferredDay,
      onFirstTable = onFirstTable,
    )
  }

  private suspend fun refreshSingleWeekSchedule(
    start: ScheduleCacheStore.Generation,
    onTable: suspend (TimeTable) -> Unit,
    shouldContinue: () -> Boolean,
  ): List<TimeTable> {
    if (!shouldContinue()) {
      return emptyList()
    }
    val previous = start.account ?: return emptyList()
    val table = tableLoader.loadOwnBrowserTable(previous)
    if (!shouldContinue() || !authorizedClient.isSameAccount(previous)) {
      return emptyList()
    }
    if (previous.role == null) {
      authorizedClient.recognizeStudentIfUnresolved(previous)
    }
    if (!cacheStore.rememberPersonalKeys(start, listOf(table.choice))) {
      return emptyList()
    }
    onTable(table)
    return listOf(table)
  }

  private suspend fun resolveOwnChoices(
    account: AccountIdentity,
    groups: List<Choice>,
  ): List<Choice> = when (account.role) {
    AccountType.STUDENT -> groups

    AccountType.TEACHER -> account.teacherName?.let { name ->
      listOfNotNull(loadCatalog(Catalog.TEACHERS).findTeacher(name))
    }.orEmpty()

    null -> emptyList()
  }

  private suspend fun loadChoicesForRefresh(
    account: AccountIdentity,
    choices: List<Choice>,
    onUnavailable: (Choice, Exception) -> Unit,
    onTable: suspend (TimeTable) -> Unit,
    shouldContinue: () -> Boolean,
  ): List<TimeTable> = buildList {
    for (choice in choices) {
      if (!shouldContinue() || !authorizedClient.isSameAccount(account)) {
        break
      }
      val table = try {
        tableLoader.load(
          account = account,
          choice = choice,
          allowWeekFallback = false,
        )
      } catch (error: EiosRefreshFailure) {
        throw error
      } catch (error: EiosTransientFailure) {
        if (authorizedClient.isSameAccount(account)) {
          onUnavailable(choice, error)
        }
        continue
      }
      if (!authorizedClient.isSameAccount(account)) {
        break
      }
      onTable(table)
      add(table)
    }
  }

  private suspend fun loadMissingNonGroupSemester(
    account: AccountIdentity,
    choice: Choice,
    personal: Boolean,
    calendar: ScheduleCalendarData,
    matching: TimeTable?,
    onFirstTable: suspend (TimeTable) -> Unit,
  ): SemesterDownload {
    if (matching != null) {
      return SemesterDownload(emptyList(), true)
    }
    val table = tableLoader.load(
      account = account,
      choice = choice,
      knownPersonal = personal,
      calendar = calendar,
    )
    if (!authorizedClient.isSameAccount(account)) {
      throw EiosSessionUnavailable()
    }
    onFirstTable(table)
    return SemesterDownload(listOf(table), true)
  }

  private suspend fun loadMissingGroupWeeks(
    account: AccountIdentity,
    choice: Choice,
    personal: Boolean,
    calendar: ScheduleCalendarData,
    matching: TimeTable?,
    preferredDay: Int?,
    onFirstTable: suspend (TimeTable) -> Unit,
  ): SemesterDownload {
    val preferredWeek = preferredDay?.let { day ->
      calendar.week?.plus((mondayOf(day) - mondayOf(calendar.day)) / DAYS_IN_WEEK)
    }
    val orderedWeeks = listOfNotNull(preferredWeek, calendar.week) + calendar.weekIds.keys.sorted()
    val order = orderedWeeks.distinct()
    val missing = order.filter { number ->
      val weekId = calendar.weekIds[number] ?: return@filter false
      matching?.snapshot?.sourceWeekId != weekId &&
        matching?.weekTables?.get(number)?.snapshot?.sourceWeekId != weekId
    }
    val tables = mutableListOf<TimeTable>()
    for (number in missing) {
      if (!authorizedClient.isSameAccount(account) ||
        calendar.day != kemerovoDay(clock.epochMillis())
      ) {
        break
      }
      val table = loadSemesterWeekOrNull(account, choice, personal, calendar, number)
      if (!authorizedClient.isSameAccount(account)) {
        throw EiosSessionUnavailable()
      }
      if (table != null) {
        if (tables.isEmpty()) {
          onFirstTable(table)
        }
        tables += table
      }
    }
    return SemesterDownload(tables, tables.size == missing.size)
  }

  private suspend fun loadSemesterWeekOrNull(
    account: AccountIdentity,
    choice: Choice,
    personal: Boolean,
    calendar: ScheduleCalendarData,
    weekNumber: Int,
  ): TimeTable? = try {
    tableLoader.load(
      account = account,
      choice = choice,
      knownPersonal = personal,
      calendar = calendar,
      semesterWeekId = calendar.weekIds.getValue(weekNumber),
    )
  } catch (error: EiosHttpFailure) {
    if (error.status != HTTP_NOT_FOUND) {
      throw error
    }
    null
  }

  private companion object {
    const val DAYS_IN_WEEK = 7
    const val HTTP_NOT_FOUND = 404
  }
}
