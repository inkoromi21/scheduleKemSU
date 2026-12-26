package ru.schedulekemsu.app.data.schedule

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import ru.schedulekemsu.app.AcademicPeriod
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.CacheFreshness
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosConnectionSecurityFailure
import ru.schedulekemsu.app.EiosError
import ru.schedulekemsu.app.EiosHttpFailure
import ru.schedulekemsu.app.EiosInvalidResponse
import ru.schedulekemsu.app.EiosRefreshFailure
import ru.schedulekemsu.app.EiosSessionUnavailable
import ru.schedulekemsu.app.EiosTransientFailure
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.LocalData
import ru.schedulekemsu.app.NetworkClock
import ru.schedulekemsu.app.NetworkOperation
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.ObservedAcademicWeek
import ru.schedulekemsu.app.OwnGroup
import ru.schedulekemsu.app.ScheduleCalendarData
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleSynchronization
import ru.schedulekemsu.app.SemesterDownload
import ru.schedulekemsu.app.SystemNetworkClock
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.UnconfirmedSchedule
import ru.schedulekemsu.app.Week
import ru.schedulekemsu.app.academicPeriod
import ru.schedulekemsu.app.academicWeekForDay
import ru.schedulekemsu.app.confirmedWeekForPanel
import ru.schedulekemsu.app.data.auth.SessionChangeEvent
import ru.schedulekemsu.app.data.network.EiosAuthorizedClient
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.network.ScheduleResponse
import ru.schedulekemsu.app.domain.calendar.DayScheduleResult
import ru.schedulekemsu.app.domain.calendar.ScheduleDateQuery
import ru.schedulekemsu.app.domain.calendar.ScheduleRangeResult
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.findTeacher
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.number
import ru.schedulekemsu.app.objects
import ru.schedulekemsu.app.optionalObject
import ru.schedulekemsu.app.parseCurrentDayInfo
import ru.schedulekemsu.app.requiredText
import ru.schedulekemsu.app.strictOptionalText

/**
 * Immutable atomic snapshot of locally cached schedules and academic calendar owned by
 * [ScheduleRepository]. Eliminates duplicated unsynchronized cache fields in presentation layers.
 */
internal data class LocalScheduleCache(
  val schedules: List<TimeTable> = emptyList(),
  val academicPeriod: AcademicPeriod? = null,
  val observedWeeks: Map<Int, ObservedAcademicWeek> = emptyMap(),
) {
  val calendar: LocalAcademicCalendar
    get() = LocalAcademicCalendar(academicPeriod, observedWeeks)

  fun scheduleFor(key: Pair<ScheduleKind, Int>): TimeTable? =
    schedules.firstOrNull { table -> table.choice.key == key }
}

/**
 * Owns schedule fetching, refreshing, caching policies, local persistence coordination,
 * and academic calendar anchor resolution for personal, group, teacher, and room schedules.
 */
internal class ScheduleRepository(
  private val authorizedClient: EiosAuthorizedClient,
  private val requestGate: ScheduleRequestGate,
  private val local: LocalData? = null,
  private val policy: NetworkPolicy = NetworkPolicy(),
  private val clock: NetworkClock = SystemNetworkClock,
  private val loadCatalog: suspend (Catalog) -> List<Choice> = { emptyList() },
  private val readOwnGroups: () -> List<OwnGroup> = { emptyList() },
  private val diagnosticLog: (String) -> Unit = {},
) {
  private val freshness = CacheFreshness(policy)
  private val storageLock = Mutex()
  private val cacheState = MutableStateFlow(LocalScheduleCache())
  val localCache: StateFlow<LocalScheduleCache> = cacheState.asStateFlow()

  @Volatile
  private var cacheEpoch: Any = Any()

  @Volatile
  private var semesterCalendar: ScheduleCalendarData? = null

  @Volatile
  private var accountScheduleKeys: Set<Pair<ScheduleKind, Int>> = emptySet()

  val supportsPerWeekDownload: Boolean
    get() = requestGate.supportsPerWeekDownload

  fun onSessionChanged(event: SessionChangeEvent) {
    when (event) {
      SessionChangeEvent.STUDENT_ROLE_RESOLVED -> Unit

      SessionChangeEvent.SESSION_REPLACED -> {
        accountScheduleKeys = emptySet()
        cacheState.value = LocalScheduleCache()
      }

      SessionChangeEvent.LOGGED_OUT -> clearMemoryCache()
    }
  }

  fun clearMemoryCache() {
    cacheEpoch = Any()
    semesterCalendar = null
    accountScheduleKeys = emptySet()
    cacheState.value = LocalScheduleCache()
  }

  fun seedLocalCache(schedules: List<TimeTable>, calendar: LocalAcademicCalendar) {
    cacheState.value = LocalScheduleCache(
      schedules = schedules.toList(),
      academicPeriod = calendar.period,
      observedWeeks = calendar.observedWeeks.toMap(),
    )
  }

  suspend fun <Result> withStorageLock(block: suspend () -> Result): Result =
    storageLock.withLock { block() }

  suspend fun persistSchedules(
    fresh: List<TimeTable>,
    stillCurrent: () -> Boolean = { true },
    canWrite: () -> Boolean = { true },
  ): List<TimeTable> = storageLock.withLock {
    if (fresh.isEmpty() || !stillCurrent() || !canWrite()) {
      return@withLock emptyList()
    }
    val updated = saveSchedules(fresh, stillCurrent, canWrite)
    if (updated.isNotEmpty() && stillCurrent() && canWrite()) {
      cacheState.update { current ->
        current.copy(
          schedules = (updated + current.schedules).distinctBy { table -> table.choice.key },
        )
      }
      updated
    } else {
      emptyList()
    }
  }

  suspend fun syncLocalSchedules(
    choices: suspend () -> List<Choice>,
    canPublish: () -> Boolean = { true },
  ): LocalScheduleCache? = storageLock.withLock {
    if (local == null) {
      return@withLock null
    }
    val account = authorizedClient.currentAccount() ?: return@withLock null
    val currentCache = cacheState.value
    val schedules = mergeLocalSchedules(currentCache.schedules, choices)
    val calendar = readLocalAcademicCalendar()
    if (!authorizedClient.isSameAccount(account) || !canPublish()) {
      return@withLock null
    }
    val snapshot = LocalScheduleCache(
      schedules = schedules.toList(),
      academicPeriod = calendar.period,
      observedWeeks = calendar.observedWeeks.toMap(),
    )
    cacheState.value = snapshot
    snapshot
  }

  suspend fun refreshLocalPersonalCache(
    login: String,
    canPublish: () -> Boolean = { true },
  ): LocalScheduleCache? = storageLock.withLock {
    val account = authorizedClient.currentAccount()
      ?.takeIf { current -> current.login == login }
      ?: return@withLock null
    if (!canPublish()) {
      return@withLock null
    }
    val refreshed = refreshLocalSchedules(login, cacheState.value.schedules)
    if (!authorizedClient.isSameAccount(account) || !canPublish()) {
      return@withLock null
    }
    cacheState.update { current -> current.copy(schedules = refreshed.toList()) }
    cacheState.value
  }

  suspend fun refreshLocalCalendar(
    stillCurrent: () -> Boolean = { true },
  ): LocalAcademicCalendar? {
    if (local == null) {
      return null
    }
    val account = authorizedClient.currentAccount() ?: return null
    val calendar = readLocalAcademicCalendar()
    if (!stillCurrent() || !authorizedClient.isSameAccount(account)) {
      return null
    }
    cacheState.update { current ->
      current.copy(
        academicPeriod = calendar.period,
        observedWeeks = calendar.observedWeeks.toMap(),
      )
    }
    return calendar
  }

  suspend fun loadOpenedFromStorage(
    choice: Choice,
    stillCurrent: () -> Boolean = { true },
  ): TimeTable? = storageLock.withLock {
    if (!stillCurrent()) {
      return@withLock null
    }
    val account = authorizedClient.currentAccount() ?: return@withLock null
    val loaded = readOpenedSchedule(choice, cacheState.value.schedules) ?: return@withLock null
    if (!stillCurrent() || !authorizedClient.isSameAccount(account)) {
      return@withLock null
    }
    cacheState.update { current ->
      current.copy(
        schedules = (listOf(loaded) + current.schedules).distinctBy { table -> table.choice.key },
      )
    }
    loaded
  }

  fun invalidateSemesterCalendar() {
    semesterCalendar = null
  }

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

  suspend fun mergeLocalSchedules(
    existing: List<TimeTable>,
    choices: suspend () -> List<Choice>,
  ): List<TimeTable> {
    val account = authorizedClient.currentAccount() ?: return existing
    val personal = local?.readSchedules(account.login).orEmpty()
    if (!authorizedClient.isSameAccount(account)) {
      return existing
    }
    val currentChoices = choices()
    val personalKeys = personal.map { table -> table.choice.key }.toSet()
    val shared = currentChoices
      .filter { choice -> choice.key !in personalKeys }
      .mapNotNull { choice -> local?.universitySchedule(choice) }
    if (!authorizedClient.isSameAccount(account)) {
      return existing
    }
    return (personal + shared + existing).distinctBy { table -> table.choice.key }
  }

  suspend fun readLocalPersonalSchedules(login: String): List<TimeTable> {
    val account = authorizedClient.currentAccount()
      ?.takeIf { current -> current.login == login }
      ?: return emptyList()
    val tables = local?.readSchedules(login).orEmpty()
    return tables.takeIf { authorizedClient.isSameAccount(account) }.orEmpty()
  }

  suspend fun refreshLocalSchedules(login: String, existing: List<TimeTable>): List<TimeTable> {
    val account = authorizedClient.currentAccount()
      ?.takeIf { current -> current.login == login }
      ?: return existing
    val tables = local?.readSchedules(login).orEmpty()
    if (!authorizedClient.isSameAccount(account)) {
      return existing
    }
    val personal = tables.filter { table -> table.snapshot.personal }
    return (personal + existing + tables).distinctBy { table -> table.choice.key }
  }

  suspend fun readOpenedSchedule(choice: Choice, existing: List<TimeTable>): TimeTable? {
    if (existing.any { table -> table.choice.key == choice.key && table.snapshot.personal }) {
      return null
    }
    val account = authorizedClient.currentAccount() ?: return null
    val shared = local?.universitySchedule(choice) ?: return null
    return shared.takeIf { authorizedClient.isSameAccount(account) }
  }

  suspend fun saveSchedules(
    fresh: List<TimeTable>,
    stillCurrent: () -> Boolean = { true },
    canWrite: () -> Boolean = { true },
  ): List<TimeTable> {
    if (fresh.isEmpty() || !stillCurrent() || !canWrite()) {
      return emptyList()
    }
    val startEpoch = cacheEpoch
    val storageContext = local?.accountContext
    val account = authorizedClient.currentAccount() ?: return emptyList()
    if (!canContinueWrite(account, stillCurrent, canWrite) || cacheEpoch !== startEpoch) {
      return emptyList()
    }
    if (local != null && storageContext != null) {
      local.withCapturedGeneration(storageContext) {
        local.saveSchedules(account.login, fresh)
      }
    }
    if (!canContinueWrite(account, stillCurrent, canWrite) || cacheEpoch !== startEpoch) {
      return emptyList()
    }
    val savedPersonal = if (fresh.any { table -> table.snapshot.personal }) {
      local?.readSchedules(account.login).orEmpty()
    } else {
      emptyList()
    }
    if (!canContinueWrite(account, stillCurrent, canWrite) || cacheEpoch !== startEpoch) {
      return emptyList()
    }
    val updated = fresh.distinctBy { table -> table.choice.key }.map { table ->
      resolveStoredTable(table, savedPersonal)
    }
    if (!canContinueWrite(account, stillCurrent, canWrite) || cacheEpoch !== startEpoch) {
      return emptyList()
    }
    return updated
  }

  suspend fun readLocalAcademicCalendar(): LocalAcademicCalendar {
    val account = authorizedClient.currentAccount()
    val calendar = local?.cachedCalendar() ?: LocalAcademicCalendar(null, emptyMap())
    return if (account == null || authorizedClient.isSameAccount(account)) {
      calendar
    } else {
      LocalAcademicCalendar(null, emptyMap())
    }
  }

  suspend fun readUniversitySchedule(choice: Choice): TimeTable? {
    val account = authorizedClient.currentAccount() ?: return null
    val table = local?.universitySchedule(choice) ?: return null
    return table.takeIf { authorizedClient.isSameAccount(account) }
  }

  suspend fun refreshSchedules(
    selected: Choice?,
    onUnavailable: (Choice, Exception) -> Unit = { _, _ -> },
    onTable: suspend (TimeTable) -> Unit = {},
    shouldContinue: () -> Boolean = { true },
  ): List<TimeTable> = requestGate.withBatch {
    authorizedClient.ensureSessionReady()
    val previous = authorizedClient.currentAccount() ?: return@withBatch emptyList()
    if (!supportsPerWeekDownload) {
      return@withBatch refreshSingleWeekSchedule(previous, onTable, shouldContinue)
    }
    val groups = if (previous.role != AccountType.TEACHER) {
      loadCatalog(Catalog.OWN)
    } else {
      emptyList()
    }
    val current = authorizedClient.currentAccount() ?: return@withBatch emptyList()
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
    val ownKeys = own.map(Choice::key).toSet()
    if (ownKeys.isNotEmpty() && authorizedClient.isSameAccount(account)) {
      accountScheduleKeys = ownKeys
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
      personal = knownPersonal || choice.key in accountScheduleKeys,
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
    val calendar = universityCalendar()
    val candidates = listOfNotNull(cached) + cached?.previousPeriods.orEmpty()
    val matching = candidates.firstOrNull { table ->
      table.snapshot.periodKey == calendar.periodKey
    }
    val personal = cached?.snapshot?.personal == true || choice.key in accountScheduleKeys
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

  suspend fun universityCalendar(): ScheduleCalendarData {
    val calendar = semesterCalendar?.takeIf { cached ->
      cached.day == kemerovoDay(clock.epochMillis()) && cached.currentWeekId != null
    } ?: readCalendar(needsWeeks = true, allowDayFallback = false)
    if (calendar.currentWeekId == null) {
      throw EiosError("ЭИОС не подтвердила текущую учебную неделю.")
    }
    return calendar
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
    val dates = calendar ?: readCalendar(
      needsWeeks = kind == ScheduleKind.GROUP || local != null,
      allowDayFallback = allowWeekFallback || kind != ScheduleKind.GROUP,
    )
    if (local != null && dates.currentWeekId == null) {
      throw EiosError("ЭИОС не подтвердила текущий учебный период.")
    }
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
      readOwnGroups().firstOrNull { group -> group.id == choice.id }?.semesterId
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

  private fun canContinueWrite(
    account: AccountIdentity,
    stillCurrent: () -> Boolean,
    canWrite: () -> Boolean,
  ): Boolean = stillCurrent() && canWrite() && authorizedClient.isSameAccount(account)

  private suspend fun resolveStoredTable(
    table: TimeTable,
    savedPersonal: List<TimeTable>,
  ): TimeTable {
    val stored = if (table.snapshot.personal) {
      savedPersonal.firstOrNull { candidate -> candidate.choice.key == table.choice.key }
    } else {
      local?.universitySchedule(table.choice)
    }
    return stored ?: table
  }

  private suspend fun refreshSingleWeekSchedule(
    previous: AccountIdentity,
    onTable: suspend (TimeTable) -> Unit,
    shouldContinue: () -> Boolean,
  ): List<TimeTable> {
    if (!shouldContinue()) {
      return emptyList()
    }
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
    accountScheduleKeys = setOf(table.choice.key)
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
          personal = choice.key in accountScheduleKeys,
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

  private suspend fun readCalendar(
    needsWeeks: Boolean,
    allowDayFallback: Boolean,
  ): ScheduleCalendarData {
    val referenceDay = kemerovoDay(clock.epochMillis())
    val cachedSemester = semesterCalendar?.takeIf { cached ->
      cached.day == referenceDay && cached.currentWeekId != null
    }
    if (local != null && cachedSemester != null) {
      return cachedSemester
    }
    val (weekNumber, parity) = resolveDayObservation(referenceDay, allowDayFallback)
    val cached = semesterCalendar?.takeIf { entry ->
      entry.day == referenceDay && entry.week == weekNumber && entry.currentWeekId != null
    }
    if (cached != null && local != null) {
      return cached.copy(parity = parity ?: cached.parity)
    }
    if (!needsWeeks) {
      return ScheduleCalendarData(
        day = referenceDay,
        week = weekNumber,
        parity = parity,
        weekIds = cached?.weekIds.orEmpty(),
        firstWeekId = cached?.firstWeekId,
        period = cached?.period,
      )
    }
    return fetchWeekListCalendar(referenceDay, weekNumber, parity)
  }

  private suspend fun resolveDayObservation(
    referenceDay: Int,
    allowDayFallback: Boolean,
  ): Pair<Int?, Week?> {
    val confirmedToday = if (local != null) {
      local.observedAcademicWeeks()[referenceDay]?.takeIf { observation ->
        observation.isConfirmed()
      }
    } else {
      null
    }
    if (confirmedToday != null) {
      return confirmedToday.number to confirmedToday.parity
    }
    val startEpoch = cacheEpoch
    val storageContext = local?.accountContext
    val response = readCurrentDayInfo(allowDayFallback)
    val today = response?.optionalObject("currentDay")
    val parity = parseWeekParity(today?.strictOptionalText("weekType"))
    val weekNumber = (today?.get("weekNum") as? JsonPrimitive)?.intOrNull?.takeIf { num ->
      num > 0
    }
    if (response != null &&
      referenceDay == kemerovoDay(clock.epochMillis()) &&
      cacheEpoch === startEpoch &&
      local != null &&
      storageContext != null
    ) {
      local.withCapturedGeneration(storageContext) {
        local.saveObservedAcademicWeek(ObservedAcademicWeek(referenceDay, weekNumber, parity))
      }
    }
    return weekNumber to parity
  }

  private suspend fun readCurrentDayInfo(allowFallback: Boolean): JsonObject? = try {
    requestGate.read("currentDayInfo")
  } catch (error: EiosRefreshFailure) {
    throw error
  } catch (error: EiosTransientFailure) {
    if (!allowFallback) {
      throw error
    }
    null
  } catch (error: EiosSessionUnavailable) {
    throw error
  } catch (error: EiosConnectionSecurityFailure) {
    throw error
  } catch (error: EiosError) {
    if (!allowFallback) {
      throw error
    }
    null
  }

  private fun parseWeekParity(rawWeekType: String?): Week? =
    when (rawWeekType?.trim()?.lowercase()?.replace('ё', 'е')) {
      "нечетная" -> Week.ODD
      "четная" -> Week.EVEN
      else -> null
    }

  private suspend fun fetchWeekListCalendar(
    referenceDay: Int,
    weekNumber: Int?,
    parity: Week?,
  ): ScheduleCalendarData {
    val startEpoch = cacheEpoch
    val storageContext = local?.accountContext
    val weeks = requestGate.read("weekList").objects("result")
    val weekIds = buildMap {
      for (row in weeks) {
        val number = (row["Num"] as? JsonPrimitive)?.intOrNull?.takeIf { num -> num > 0 }
          ?: continue
        if (number !in this) {
          put(number, row.number("Id"))
        }
      }
    }
    val calendar = ScheduleCalendarData(
      day = referenceDay,
      week = weekNumber,
      parity = parity,
      weekIds = weekIds,
      firstWeekId = weeks.firstOrNull()?.number("Id"),
    )
    val observed = weekNumber?.let { num ->
      academicPeriod(calendar.periodKey, referenceDay, num, weekIds.keys)
    }
    val saved = observed?.let { period ->
      if (cacheEpoch === startEpoch && local != null && storageContext != null) {
        local.withCapturedGeneration(storageContext) {
          local.observeAcademicPeriod(period)
        }
      } else {
        period
      }
    }
    return calendar
      .copy(period = saved?.takeIf { period -> period.key == calendar.periodKey })
      .also { resolved ->
        if (cacheEpoch === startEpoch) {
          semesterCalendar = resolved
        }
      }
  }

  private fun ObservedAcademicWeek.isConfirmed(): Boolean = (number ?: 0) > 0 && parity != null

  private suspend fun singleWeekCalendarAnchor(
    today: Int,
    account: AccountIdentity,
  ): ObservedAcademicWeek? {
    val startEpoch = cacheEpoch
    val storageContext = local?.accountContext
    val observations = local?.observedAcademicWeeks().orEmpty()
    val storedConfirmed = local?.let {
      observations[today]?.takeIf { observation -> observation.isConfirmed() }
    }
    val parsed = if (storedConfirmed != null) {
      null
    } else {
      readCurrentDayInfo(allowFallback = true)?.let(::parseCurrentDayInfo)
    }
    val confirmed = storedConfirmed
      ?: parsed?.takeIf { observation -> observation.isConfirmed() }
    if (!authorizedClient.isSameAccount(account)) {
      throw EiosSessionUnavailable()
    }
    val period = local?.activeAcademicPeriod()
    val anchor = confirmed ?: confirmedWeekForPanel(
      monday = mondayOf(today),
      selectedDay = today,
      period = period,
      observations = observations.filterValues { observation -> observation.isConfirmed() },
    )
    val week = academicWeekForDay(today, anchor, period)
    if (storedConfirmed == null &&
      confirmed != null &&
      cacheEpoch === startEpoch &&
      local != null &&
      storageContext != null
    ) {
      local.withCapturedGeneration(storageContext) {
        local.saveObservedAcademicWeek(confirmed)
        if (week != null && week.day != confirmed.day) {
          local.saveObservedAcademicWeek(week)
        }
      }
    }
    return week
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
    val group = local?.readOwnGroups(account.login)?.singleOrNull { own ->
      own.name.trim() == name
    }
    // The envelope provides a name only. Negative keys stay in the account cache, never in URLs.
    val targetId = group?.id ?: expected?.id ?: (name.hashCode() or Int.MIN_VALUE)
    val week = singleWeekCalendarAnchor(today, account)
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
