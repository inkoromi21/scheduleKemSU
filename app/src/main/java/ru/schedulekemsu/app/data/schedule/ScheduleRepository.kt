package ru.schedulekemsu.app.data.schedule

import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.CacheFreshness
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosError
import ru.schedulekemsu.app.EiosHttpFailure
import ru.schedulekemsu.app.EiosInvalidResponse
import ru.schedulekemsu.app.EiosRefreshFailure
import ru.schedulekemsu.app.EiosSessionUnavailable
import ru.schedulekemsu.app.EiosTransientFailure
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.NetworkClock
import ru.schedulekemsu.app.NetworkOperation
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.ObservedAcademicWeek
import ru.schedulekemsu.app.ScheduleCalendarData
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleSynchronization
import ru.schedulekemsu.app.SemesterDownload
import ru.schedulekemsu.app.SystemNetworkClock
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.UnconfirmedSchedule
import ru.schedulekemsu.app.data.calendar.AcademicCalendarRepository
import ru.schedulekemsu.app.data.network.EiosAuthorizedClient
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.network.ScheduleResponse
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.study.StudyRepository
import ru.schedulekemsu.app.domain.calendar.DayScheduleResult
import ru.schedulekemsu.app.domain.calendar.ScheduleDateQuery
import ru.schedulekemsu.app.domain.calendar.ScheduleRangeResult
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.findTeacher
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.requiredText

internal class ScheduleRepository(
  private val authorizedClient: EiosAuthorizedClient,
  private val requestGate: ScheduleRequestGate,
  val calendarRepository: AcademicCalendarRepository,
  val cacheStore: ScheduleCacheStore,
  private val studyRepository: StudyRepository,
  private val policy: NetworkPolicy = NetworkPolicy(),
  private val clock: NetworkClock = SystemNetworkClock,
  private val loadCatalog: suspend (Catalog) -> List<Choice> = { emptyList() },
  private val diagnosticLog: (String) -> Unit = {},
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
    load(
      choice = choice,
      personal = knownPersonal || cacheStore.isPersonal(choice),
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
    val personal = cached?.snapshot?.personal == true || cacheStore.isPersonal(choice)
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

  suspend fun load(
    choice: Choice,
    allowWeekFallback: Boolean = true,
    personal: Boolean = false,
    calendar: ScheduleCalendarData? = null,
    semesterWeekId: Int? = null,
    selectedDay: Int? = null,
  ): TimeTable {
    if (!supportsPerWeekDownload) {
      return loadSingleWeekTable(choice, personal, semesterWeekId)
    }
    val kind = checkNotNull(choice.kind)
    val dates = calendarRepository.readCalendar(
      supplied = calendar,
      kind = kind,
      allowWeekFallback = allowWeekFallback,
    )
    val sourceWeekId = resolveSourceWeekId(
      kind = kind,
      dates = dates,
      selectedDay = selectedDay,
      semesterWeekId = semesterWeekId,
      allowWeekFallback = allowWeekFallback,
    )
    val (method, query) = scheduleEndpointFor(kind, choice.id, sourceWeekId)
    val response = requestGate.requestOnce(method, query)
    val table = TimeTable(
      choice = choice,
      body = response.body,
      week = dates.parity,
      personal = personal,
      referenceDay = dates.day,
      referenceWeek = dates.week,
      semesterWeeks = dates.weekIds.keys.toList(),
      weekIds = dates.weekIds,
      sourceWeekId = sourceWeekId,
      receivedAt = response.receivedAt,
    )
    val semesterId = if (personal && choice.kind == ScheduleKind.GROUP) {
      studyRepository.currentOwnGroups().firstOrNull { group -> group.id == choice.id }?.semesterId
    } else {
      null
    }
    return TimeTable(
      snapshot = table.snapshot.copy(
        semesterId = semesterId,
        firstDay = dates.period?.firstDay,
        lastDay = dates.period?.lastDay,
      ),
      days = table.days,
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
    if (previous.role == AccountType.TEACHER) {
      throw UnconfirmedSchedule()
    }
    val table = loadSingleWeekSchedule(previous)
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
        load(
          choice = choice,
          allowWeekFallback = false,
          personal = cacheStore.isPersonal(choice),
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
    val table = load(choice = choice, personal = personal, calendar = calendar)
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
      val table = loadSemesterWeekOrNull(choice, personal, calendar, number)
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
    choice: Choice,
    personal: Boolean,
    calendar: ScheduleCalendarData,
    weekNumber: Int,
  ): TimeTable? = try {
    load(
      choice = choice,
      personal = personal,
      calendar = calendar,
      semesterWeekId = calendar.weekIds.getValue(weekNumber),
    )
  } catch (error: EiosHttpFailure) {
    if (error.status != HTTP_NOT_FOUND) {
      throw error
    }
    null
  }

  private suspend fun loadSingleWeekTable(
    choice: Choice,
    personal: Boolean,
    semesterWeekId: Int?,
  ): TimeTable {
    if (choice.kind !in setOf(ScheduleKind.GROUP, ScheduleKind.TEACHER) ||
      (personal && choice.kind != ScheduleKind.GROUP) ||
      semesterWeekId != null
    ) {
      throw UnconfirmedSchedule()
    }
    val account = authorizedClient.currentAccount() ?: throw EiosSessionUnavailable()
    return loadSingleWeekSchedule(account, choice, personal)
  }

  private fun resolveSourceWeekId(
    kind: ScheduleKind,
    dates: ScheduleCalendarData,
    selectedDay: Int?,
    semesterWeekId: Int?,
    allowWeekFallback: Boolean,
  ): Int? {
    if (kind != ScheduleKind.GROUP) {
      return null
    }
    val requestedWeekId = selectedDay?.let { day ->
      val weekNumber = dates.week?.plus((mondayOf(day) - mondayOf(dates.day)) / DAYS_IN_WEEK)
      val period = dates.period
      if (period != null && day !in period.firstDay..period.lastDay) {
        throw EiosError("ЭИОС не вернула данные для выбранной недели.")
      }
      weekNumber?.let(dates.weekIds::get)
        ?: throw EiosError("ЭИОС не вернула данные для выбранной недели.")
    }
    return requestedWeekId
      ?: semesterWeekId
      ?: dates.currentWeekId
      ?: dates.firstWeekId.takeIf { allowWeekFallback || dates.week == null }
      ?: throw EiosError("ЭИОС не вернула текущую учебную неделю.")
  }

  private fun scheduleEndpointFor(
    kind: ScheduleKind,
    targetId: Int,
    sourceWeekId: Int?,
  ): Pair<String, Map<String, Int>> = when (kind) {
    ScheduleKind.GROUP -> "getGroupSheduleTable" to mapOf(
      "groupId" to targetId,
      "semesterWeekId" to checkNotNull(sourceWeekId),
    )

    ScheduleKind.TEACHER -> "prepSheduleTable" to mapOf("prepId" to targetId)

    ScheduleKind.ROOM -> "auditorSchedule" to mapOf("auditoryId" to targetId)
  }

  private suspend fun loadSingleWeekSchedule(
    account: AccountIdentity,
    expected: Choice? = null,
    personal: Boolean = true,
  ): TimeTable {
    val today = kemerovoDay(clock.epochMillis())
    val response = fetchSingleWeekResponse(expected, personal)
    val name = if (personal) {
      response.body.requiredText("groupName").trim()
    } else {
      checkNotNull(expected).name.trim()
    }
    if (expected != null && expected.name.trim() != name) {
      throw UnconfirmedSchedule()
    }
    val group = studyRepository.readCachedGroups(account).singleOrNull { own ->
      own.name.trim() == name
    }
    // The envelope provides a name only. Negative keys stay in the account cache, never in URLs.
    val targetId = group?.id ?: expected?.id ?: (name.hashCode() or Int.MIN_VALUE)
    val week = calendarRepository.singleWeekCalendarAnchor(today, account)
    if (!authorizedClient.isSameAccount(account) || today != kemerovoDay(clock.epochMillis())) {
      throw EiosSessionUnavailable()
    }
    if ("table" !in response.body) {
      throw EiosInvalidResponse()
    }
    val normalizedBody = JsonObject(response.body + ("groupName" to JsonPrimitive(name)))
    val target = if (personal) {
      Choice(targetId, name, ScheduleKind.GROUP)
    } else {
      checkNotNull(expected)
    }
    val table = parseSingleWeekTable(target, normalizedBody, week, personal, today, response)
    val monday = mondayOf(today)
    return TimeTable(
      snapshot = table.snapshot.copy(
        semesterId = group?.semesterId,
        firstDay = monday,
        lastDay = monday + LAST_DAY_OFFSET_IN_WEEK,
        storedPeriodKey = "browser:$monday",
      ),
      days = table.days,
    )
  }

  private suspend fun fetchSingleWeekResponse(
    expected: Choice?,
    personal: Boolean,
  ): ScheduleResponse {
    if (personal) {
      return requestGate.requestOnce("shedule")
    }
    val choice = expected ?: throw UnconfirmedSchedule()
    if (choice.id <= 0) {
      throw UnconfirmedSchedule()
    }
    return when (choice.kind) {
      ScheduleKind.GROUP -> requestGate.requestOnce("groupSchedule", mapOf("groupId" to choice.id))

      ScheduleKind.TEACHER ->
        requestGate.requestOnce("prepScheduleById", mapOf("prepId" to choice.id))

      else -> throw UnconfirmedSchedule()
    }
  }

  private fun parseSingleWeekTable(
    target: Choice,
    normalizedBody: JsonObject,
    week: ObservedAcademicWeek?,
    personal: Boolean,
    today: Int,
    response: ScheduleResponse,
  ): TimeTable {
    val table = try {
      TimeTable(
        choice = target,
        body = normalizedBody,
        week = week?.parity,
        personal = personal,
        referenceDay = today,
        referenceWeek = week?.number,
        receivedAt = response.receivedAt,
      )
    } catch (error: Exception) {
      diagnosticLog(
        "SCHEDULE_PARSE_ERROR kind=${target.kind} error=${error.javaClass.simpleName}",
      )
      throw error
    }
    val lessonCount = table.days.sumOf { day -> day.lessons.size }
    diagnosticLog(
      "SCHEDULE_PARSED kind=${target.kind} personal=$personal " +
        "days=${table.days.size} lessons=$lessonCount weekKnown=${week != null}",
    )
    return table
  }

  private companion object {
    const val DAYS_IN_WEEK = 7
    const val LAST_DAY_OFFSET_IN_WEEK = 6
    const val HTTP_NOT_FOUND = 404
  }
}
