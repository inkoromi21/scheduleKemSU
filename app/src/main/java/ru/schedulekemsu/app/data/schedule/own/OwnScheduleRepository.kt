package ru.schedulekemsu.app.data.schedule.own

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.CacheFreshness
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosRefreshFailure
import ru.schedulekemsu.app.EiosTransientFailure
import ru.schedulekemsu.app.NetworkClock
import ru.schedulekemsu.app.NetworkOperation
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleSynchronization
import ru.schedulekemsu.app.SystemNetworkClock
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.network.EiosAuthorizedClient
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.schedule.load.ScheduleTableLoader
import ru.schedulekemsu.app.data.schedule.sync.SemesterSynchronizer
import ru.schedulekemsu.app.data.study.StudyRepository
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.findTeacher

/** Coordinates personal targets and progress. The shared store owns all snapshots and keys. */
internal class OwnScheduleRepository(
  private val authorizedClient: EiosAuthorizedClient,
  private val requestGate: ScheduleRequestGate,
  private val cacheStore: ScheduleCacheStore,
  private val studyRepository: StudyRepository,
  policy: NetworkPolicy = NetworkPolicy(),
  private val clock: NetworkClock = SystemNetworkClock,
  private val directoryRepository: DirectoryRepository,
  private val tableLoader: ScheduleTableLoader,
  private val semesterSynchronizer: SemesterSynchronizer,
) {
  /** A cold projection over the restored cache. No storage read or refresh. */
  fun personalGroups(account: AccountIdentity) = cacheStore.localCache.map { cache ->
    if (cache.owner?.matchesScheduleAccount(account) == true) {
      cache.schedules.filter { it.snapshot.personal && it.choice.kind == ScheduleKind.GROUP }
    } else {
      emptyList()
    }
  }.distinctUntilChanged()

  private val freshness = CacheFreshness(policy)

  private val supportsPerWeekDownload: Boolean
    get() = requestGate.supportsPerWeekDownload

  fun isPersonalScheduleFresh(cached: List<TimeTable>): Boolean {
    val personal = cached.filter { table -> table.snapshot.personal }
    if (personal.isEmpty()) {
      return false
    }
    val now = clock.epochMillis()
    return personal.all { table -> freshness.personalSchedule(table.snapshot.receivedAt, now) }
  }

  fun shouldRefreshPersonalSchedule(
    cached: List<TimeTable> = cacheStore.localCache.value.schedules,
    force: Boolean = false,
  ): Boolean = force || !isPersonalScheduleFresh(cached)

  /** A failed local read leaves the current snapshot visible. Cancellation propagates. */
  suspend fun refreshCachedPersonalSchedules(login: String, canPublish: () -> Boolean) {
    try {
      cacheStore.refreshLocalPersonalCache(login, canPublish)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: Exception) {
      // The next successful read or synchronization will replace the old snapshot.
    }
  }

  /** Fetch own choices first, then a distinct selection. Only own keys become personal. */
  suspend fun refreshSchedules(
    selected: Choice?,
    onUnavailable: (Choice, Exception) -> Unit = { _, _ -> },
    onTable: suspend (TimeTable) -> Unit = {},
    shouldContinue: () -> Boolean = { true },
  ): List<TimeTable> = requestGate.withBatch {
    val beforeRestore = cacheStore.capture()
    authorizedClient.ensureSessionReady()
    val start = cacheStore.capture()
    if (!cacheStore.isSessionCurrent(beforeRestore) || !shouldContinue()) {
      return@withBatch emptyList()
    }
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
    if (!previous.matchesScheduleAccount(current) || !cacheStore.isScheduleCurrent(start)) {
      return@withBatch emptyList()
    }
    // Legacy sessions may have valid tokens but no saved profile or password.
    val account = if (groups.isNotEmpty()) {
      authorizedClient.recognizeStudentIfUnresolved(current)
    } else {
      current
    }
    val teachers = if (account.role == AccountType.TEACHER && account.teacherName != null) {
      directoryRepository.catalog(Catalog.TEACHERS)
    } else {
      emptyList()
    }
    val own = resolveOwnChoices(account, groups, teachers)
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
      shouldContinue = { shouldContinue() && cacheStore.isScheduleCurrent(start) },
    )
  }

  /**
   * Persist each accepted table before reporting progress. A missing week leaves partial coverage.
   * The caller can revoke publication for manual work, logout or cancellation.
   */
  suspend fun synchronizeSchedules(
    cached: List<TimeTable> = cacheStore.localCache.value.schedules,
    stillCurrent: () -> Boolean,
    persist: suspend (List<TimeTable>, () -> Boolean) -> List<TimeTable>,
    onUnavailable: (Choice, Exception) -> Unit = { _, _ -> },
    onTable: suspend (TimeTable) -> Unit = {},
    onSemester: suspend (Choice) -> Unit = {},
  ): ScheduleSynchronization {
    val owner = cacheStore.capture()
    val received = mutableSetOf<Pair<ScheduleKind, Int>>()
    val unavailable = mutableSetOf<Pair<ScheduleKind, Int>>()
    var known = cached
    // OWN may refine the role or invalidate a prior semester before the first table arrives.
    var firstOwner: ScheduleCacheStore.Generation? = null
    fun ownsSemester() = stillCurrent() &&
      cacheStore.isSessionCurrent(owner) &&
      firstOwner?.let(cacheStore::isCalendarCurrent) != false
    refreshSchedules(
      selected = null,
      shouldContinue = ::ownsSemester,
      onUnavailable = { choice, error ->
        if (ownsSemester()) {
          unavailable += choice.key
          onUnavailable(choice, error)
        }
      },
      onTable = { table ->
        if (firstOwner == null) {
          firstOwner = cacheStore.capture()
        }
        if (!ownsSemester()) {
          return@refreshSchedules
        }
        val saved = persist(listOf(table), ::ownsSemester)
        if (!ownsSemester()) {
          return@refreshSchedules
        }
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
      if (!ownsSemester()) {
        break
      }
      val cachedTable = known.firstOrNull { table -> table.choice.key == choice.key }
      val semester = withContext(
        NetworkWork(NetworkPriority.SYNC, NetworkOperation.PERSONAL_SCHEDULE),
      ) {
        semesterSynchronizer.loadMissingSemester(
          choice = choice,
          cached = cachedTable,
          stillCurrent = ::ownsSemester,
          onPartialFailure = { tables, allowed -> persist(tables, allowed) },
        )
      }
      if (!ownsSemester()) {
        break
      }
      val saved = persist(semester.tables, ::ownsSemester)
      if (!ownsSemester()) {
        break
      }
      known = (saved + known).distinctBy { entry -> entry.choice.key }
      if (!semester.complete) {
        unavailable += choice.key
      }
      onSemester(choice)
    }
    val completed = ownsSemester()
    return ScheduleSynchronization(
      received = received,
      unavailable = unavailable,
      personal = known.filter { table ->
        table.snapshot.personal && table.choice.key in received
      },
      completed = completed,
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

  private fun resolveOwnChoices(
    account: AccountIdentity,
    groups: List<Choice>,
    teachers: List<Choice>,
  ): List<Choice> = when (account.role) {
    AccountType.STUDENT -> groups

    AccountType.TEACHER -> account.teacherName?.let { name ->
      listOfNotNull(teachers.findTeacher(name))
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
        if (shouldContinue() && authorizedClient.isSameAccount(account)) {
          onUnavailable(choice, error)
        }
        continue
      }
      if (!shouldContinue() || !authorizedClient.isSameAccount(account)) {
        break
      }
      onTable(table)
      add(table)
    }
  }
}
