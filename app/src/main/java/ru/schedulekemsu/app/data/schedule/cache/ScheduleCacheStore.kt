package ru.schedulekemsu.app.data.schedule.cache

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.schedulekemsu.app.AcademicPeriod
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.LocalData
import ru.schedulekemsu.app.ObservedAcademicWeek
import ru.schedulekemsu.app.ScheduleCalendarData
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.data.auth.SessionChangeEvent
import ru.schedulekemsu.app.data.network.EiosAuthorizedClient
import ru.schedulekemsu.app.domain.model.AccountIdentity

internal data class LocalScheduleCache(
  val schedules: List<TimeTable> = emptyList(),
  val owner: AccountIdentity? = null,
  val academicPeriod: AcademicPeriod? = null,
  val observedWeeks: Map<Int, ObservedAcademicWeek> = emptyMap(),
) {
  val calendar: LocalAcademicCalendar
    get() = LocalAcademicCalendar(academicPeriod, observedWeeks)

  fun scheduleFor(key: Pair<ScheduleKind, Int>): TimeTable? =
    schedules.firstOrNull { table -> table.choice.key == key }
}

internal class ScheduleCacheStore(
  private val authorizedClient: EiosAuthorizedClient,
  private val local: LocalData? = null,
) {
  // A snapshot of existing owners taken before waiting for a writer or a response.
  class Generation(
    val epoch: Any,
    val semester: Any,
    val account: AccountIdentity?,
    val storageContext: CoroutineContext?,
  )

  private val storageLock = Mutex()
  private val cacheState = MutableStateFlow(LocalScheduleCache())
  val hasLocalStorage: Boolean = local != null
  private var semester = Any()
  private var cacheEpoch = Any()
  private var accountScheduleKeys: Set<Pair<ScheduleKind, Int>> = emptySet()

  val localCache: StateFlow<LocalScheduleCache> = cacheState.asStateFlow()

  @Volatile
  var semesterCalendar: ScheduleCalendarData? = null
    private set

  // Session notifications cannot suspend. Only commit in-memory changes under this monitor.
  fun capture(): Generation = synchronized(cacheState) {
    Generation(cacheEpoch, semester, authorizedClient.currentAccount(), local?.accountContext)
  }

  private fun isCurrent(start: Generation): Boolean = synchronized(cacheState) {
    cacheEpoch === start.epoch && start.account == authorizedClient.currentAccount()
  }

  fun onSessionChanged(event: SessionChangeEvent) {
    when (event) {
      SessionChangeEvent.STUDENT_ROLE_RESOLVED -> Unit
      SessionChangeEvent.SESSION_REPLACED -> reset(clearCalendar = false)
      SessionChangeEvent.LOGGED_OUT -> clearMemoryCache()
    }
  }

  fun clearMemoryCache() = reset(clearCalendar = true)

  private fun reset(clearCalendar: Boolean) = synchronized(cacheState) {
    cacheEpoch = Any()
    if (clearCalendar) {
      semesterCalendar = null
    }
    accountScheduleKeys = emptySet()
    cacheState.value = LocalScheduleCache()
  }

  /** Session preparation can discover a teacher name and role before any target is selected. */
  fun isSessionCurrent(start: Generation): Boolean = synchronized(cacheState) {
    val expected = start.account ?: return false
    val current = authorizedClient.currentAccount() ?: return false
    cacheEpoch === start.epoch &&
      current.sessionGeneration == expected.sessionGeneration &&
      current.login == expected.login
  }

  /** A legacy role may resolve to student without replacing the session or cache epoch. */
  fun isScheduleCurrent(start: Generation): Boolean = synchronized(cacheState) {
    matchesScheduleOwner(start)
  }

  private fun matchesScheduleOwner(start: Generation): Boolean {
    val account = start.account ?: return false
    return cacheEpoch === start.epoch && authorizedClient.isSameScheduleAccount(account)
  }

  fun rememberPersonalKeys(start: Generation, choices: List<Choice>): Boolean =
    synchronized(cacheState) {
      if (!matchesScheduleOwner(start)) {
        return false
      }
      if (choices.isNotEmpty()) {
        accountScheduleKeys = choices.map(Choice::key).toSet()
      }
      true
    }

  fun isPersonal(choice: Choice): Boolean = synchronized(cacheState) {
    choice.key in accountScheduleKeys
  }

  /** Revoke pending calendar writes without invalidating unrelated schedule operations. */
  fun invalidateSemesterCalendar() = synchronized(cacheState) {
    semester = Any()
    semesterCalendar = null
  }

  fun seedLocalCache(
    schedules: List<TimeTable>,
    calendar: LocalAcademicCalendar,
    start: Generation = capture(),
  ): Boolean = publish(start) { snapshot(schedules, calendar) } != null

  private fun snapshot(schedules: List<TimeTable>, calendar: LocalAcademicCalendar) =
    LocalScheduleCache(
      schedules = schedules.toList(),
      academicPeriod = calendar.period,
      observedWeeks = calendar.observedWeeks.toMap(),
    )

  private fun publish(
    start: Generation,
    transform: (LocalScheduleCache) -> LocalScheduleCache,
  ): LocalScheduleCache? = synchronized(cacheState) {
    if (!isCurrent(start)) {
      return null
    }
    transform(cacheState.value).copy(owner = start.account).also { cacheState.value = it }
  }

  suspend fun <Result> withStorageLock(block: suspend () -> Result): Result =
    storageLock.withLock { block() }

  private suspend fun <Result> readLocked(
    canPublish: () -> Boolean,
    read: suspend (AccountIdentity, LocalScheduleCache) -> Result?,
    merge: (LocalScheduleCache, Result) -> LocalScheduleCache,
  ): LocalScheduleCache? {
    val start = capture()
    val account = start.account ?: return null
    return storageLock.withLock {
      if (!isCurrent(start) || !canPublish()) {
        return@withLock null
      }
      val result = read(account, cacheState.value) ?: return@withLock null
      if (!canPublish()) {
        return@withLock null
      }
      publish(start) { current -> merge(current, result) }
    }
  }

  suspend fun syncLocalSchedules(
    choices: suspend () -> List<Choice>,
    canPublish: () -> Boolean = { true },
  ): LocalScheduleCache? = readLocked(
    canPublish,
    read = { _, current ->
      if (local == null) {
        null
      } else {
        snapshot(mergeLocalSchedules(current.schedules, choices), readLocalAcademicCalendar())
      }
    },
    merge = { _, loaded -> loaded },
  )

  suspend fun refreshLocalPersonalCache(
    login: String,
    canPublish: () -> Boolean = { true },
  ): LocalScheduleCache? = readLocked(
    canPublish,
    read = { account, current ->
      if (account.login == login) {
        refreshLocalSchedules(login, current.schedules)
      } else {
        null
      }
    },
    merge = { current, tables -> current.copy(schedules = tables.toList()) },
  )

  suspend fun refreshLocalCalendar(
    stillCurrent: () -> Boolean = { true },
  ): LocalAcademicCalendar? {
    val start = capture()
    if (local == null || start.account == null) {
      return null
    }
    val calendar = readLocalAcademicCalendar()
    if (!stillCurrent()) {
      return null
    }
    return publish(start) { current ->
      current.copy(academicPeriod = calendar.period, observedWeeks = calendar.observedWeeks.toMap())
    }?.calendar
  }

  suspend fun loadOpenedFromStorage(
    choice: Choice,
    stillCurrent: () -> Boolean = { true },
  ): TimeTable? = readLocked(
    stillCurrent,
    read = { _, current -> readOpenedSchedule(choice, current.schedules) },
    merge = { current, loaded -> current.prepend(listOf(loaded)) },
  )?.scheduleFor(choice.key)

  private fun LocalScheduleCache.prepend(tables: List<TimeTable>): LocalScheduleCache =
    copy(schedules = (tables + schedules).distinctBy { table -> table.choice.key })

  suspend fun mergeLocalSchedules(
    existing: List<TimeTable>,
    choices: suspend () -> List<Choice>,
  ): List<TimeTable> {
    val start = capture()
    val account = start.account ?: return existing
    val personal = local?.readSchedules(account.login).orEmpty()
    if (!isCurrent(start)) {
      return existing
    }
    val currentChoices = choices()
    val personalKeys = personal.map { table -> table.choice.key }.toSet()
    val shared = currentChoices.filter { it.key !in personalKeys }.mapNotNull { choice ->
      if (!isCurrent(start)) {
        return existing
      }
      local?.universitySchedule(choice)
    }
    if (!isCurrent(start)) {
      return existing
    }
    return (personal + shared + existing).distinctBy { table -> table.choice.key }
  }

  suspend fun readLocalPersonalSchedules(login: String): List<TimeTable> {
    val start = capture()
    if (start.account?.login != login) {
      return emptyList()
    }
    val tables = local?.readSchedules(login).orEmpty()
    return tables.takeIf { isCurrent(start) }.orEmpty()
  }

  suspend fun refreshLocalSchedules(login: String, existing: List<TimeTable>): List<TimeTable> {
    val tables = readLocalPersonalSchedules(login)
    if (tables.isEmpty()) {
      return existing
    }
    val personal = tables.filter { table -> table.snapshot.personal }
    return (personal + existing + tables).distinctBy { table -> table.choice.key }
  }

  suspend fun readOpenedSchedule(choice: Choice, existing: List<TimeTable>): TimeTable? {
    if (existing.any { table -> table.choice.key == choice.key && table.snapshot.personal }) {
      return null
    }
    return readUniversitySchedule(choice)
  }

  suspend fun saveSchedules(
    fresh: List<TimeTable>,
    stillCurrent: () -> Boolean = { true },
    canWrite: () -> Boolean = { true },
  ): List<TimeTable> = writeSchedules(fresh, stillCurrent, canWrite, publishResult = false)

  suspend fun persistSchedules(
    fresh: List<TimeTable>,
    stillCurrent: () -> Boolean = { true },
    canWrite: () -> Boolean = { true },
  ): List<TimeTable> = writeSchedules(fresh, stillCurrent, canWrite, publishResult = true)

  private suspend fun writeSchedules(
    fresh: List<TimeTable>,
    stillCurrent: () -> Boolean,
    canWrite: () -> Boolean,
    publishResult: Boolean,
  ): List<TimeTable> {
    val start = capture()
    val account = start.account ?: return emptyList()
    fun allowed(): Boolean = stillCurrent() && canWrite() && isCurrent(start)

    if (fresh.isEmpty() || !allowed()) {
      return emptyList()
    }
    return storageLock.withLock {
      if (!allowed()) {
        return@withLock emptyList()
      }
      if (local != null && start.storageContext != null) {
        local.withCapturedGeneration(start.storageContext) {
          if (allowed()) {
            local.saveSchedules(account.login, fresh)
          }
        }
        if (!allowed()) {
          return@withLock emptyList()
        }
      }
      val personal = if (fresh.any { table -> table.snapshot.personal }) {
        local?.readSchedules(account.login).orEmpty()
      } else {
        emptyList()
      }
      if (!allowed()) {
        return@withLock emptyList()
      }
      val updated = fresh.distinctBy { table -> table.choice.key }.map { table ->
        val resolved = resolveStoredTable(table, personal)
        if (!allowed()) {
          return@withLock emptyList()
        }
        resolved
      }
      if (publishResult && publish(start) { it.prepend(updated) } == null) {
        return@withLock emptyList()
      }
      updated
    }
  }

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

  suspend fun readLocalAcademicCalendar(): LocalAcademicCalendar {
    val start = capture()
    val calendar = local?.cachedCalendar() ?: LocalAcademicCalendar(null, emptyMap())
    return if (isCurrent(start)) {
      calendar
    } else {
      LocalAcademicCalendar(null, emptyMap())
    }
  }

  suspend fun readUniversitySchedule(choice: Choice): TimeTable? {
    val start = capture()
    if (start.account == null) {
      return null
    }
    return local?.universitySchedule(choice)?.takeIf { isCurrent(start) }
  }

  suspend fun observations(): Map<Int, ObservedAcademicWeek> =
    local?.observedAcademicWeeks().orEmpty()

  suspend fun activePeriod(): AcademicPeriod? = local?.activeAcademicPeriod()

  fun isCalendarCurrent(start: Generation): Boolean = synchronized(cacheState) {
    semester === start.semester && isCurrent(start)
  }

  suspend fun saveObservations(start: Generation, vararg weeks: ObservedAcademicWeek) {
    val storage = local ?: return
    val context = start.storageContext ?: return
    storageLock.withLock {
      storage.withCapturedGeneration(context) {
        for (week in weeks) {
          if (!isCalendarCurrent(start)) {
            break
          }
          storage.saveObservedAcademicWeek(week)
        }
      }
    }
  }

  suspend fun rememberCalendar(
    start: Generation,
    calendar: ScheduleCalendarData,
    observed: AcademicPeriod?,
  ): ScheduleCalendarData = storageLock.withLock {
    val saved = if (observed != null && local != null && start.storageContext != null) {
      local.withCapturedGeneration(start.storageContext) {
        if (isCalendarCurrent(start)) {
          local.observeAcademicPeriod(observed)
        } else {
          observed
        }
      }
    } else {
      observed
    }
    val resolved = calendar.copy(period = saved?.takeIf { it.key == calendar.periodKey })
    synchronized(cacheState) {
      if (isCalendarCurrent(start)) {
        semesterCalendar = resolved
      }
    }
    resolved
  }
}
