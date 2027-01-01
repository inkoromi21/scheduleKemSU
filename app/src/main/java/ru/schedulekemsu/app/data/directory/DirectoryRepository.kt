package ru.schedulekemsu.app.data.directory

import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import ru.schedulekemsu.app.CacheFreshness
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.CatalogEntry
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosAuthFailure
import ru.schedulekemsu.app.EiosConnectionSecurityFailure
import ru.schedulekemsu.app.EiosError
import ru.schedulekemsu.app.EiosInvalidResponse
import ru.schedulekemsu.app.EiosRecoveryCodeRequired
import ru.schedulekemsu.app.EiosRefreshFailure
import ru.schedulekemsu.app.EiosSessionUnavailable
import ru.schedulekemsu.app.EiosTransientFailure
import ru.schedulekemsu.app.LocalData
import ru.schedulekemsu.app.NetworkClock
import ru.schedulekemsu.app.NetworkFailure
import ru.schedulekemsu.app.NetworkFailureKind
import ru.schedulekemsu.app.NetworkPaused
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.ScheduleDirectoryEntry
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.SystemNetworkClock
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.awaitScheduleResult
import ru.schedulekemsu.app.data.auth.SessionChangeEvent
import ru.schedulekemsu.app.data.network.EiosAuthorizedClient
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.EiosAuthProblem
import ru.schedulekemsu.app.domain.model.EiosAuthState
import ru.schedulekemsu.app.number
import ru.schedulekemsu.app.objects
import ru.schedulekemsu.app.participantMatches
import ru.schedulekemsu.app.requiredText
import ru.schedulekemsu.app.text

/**
 * Owns shared university directories (faculties, groups, teachers, and future rooms),
 * batched partial group loading, freshness TTL policies, in-memory fallback caches,
 * and local participant lookup without leaking Android platform APIs.
 */
internal class DirectoryRepository(
  private val authorizedClient: EiosAuthorizedClient,
  private val requestGate: ScheduleRequestGate,
  private val authorization: StateFlow<EiosAuthState>,
  private val directoryPause: () -> NetworkPaused? = { null },
  private val local: LocalData? = null,
  private val policy: NetworkPolicy = NetworkPolicy(),
  private val clock: NetworkClock = SystemNetworkClock,
  private val browser: Boolean = false,
  private val diagnosticLog: (String) -> Unit = {},
) {
  private data class FacultyPart(val entries: List<ScheduleDirectoryEntry>, val savedAt: Long)

  private data class LoadGuard(
    val requestEpoch: Any,
    val cacheEpoch: Any,
    val account: AccountIdentity,
    val storageContext: CoroutineContext?,
  )

  private val freshness = CacheFreshness(policy)
  private val memoryUpdatedAt = ConcurrentHashMap<Catalog, Long>()
  private val pendingGroups = ConcurrentHashMap<Int, FacultyPart>()
  private val directoryLocks = mapOf(Catalog.GROUPS to Mutex(), Catalog.TEACHERS to Mutex())
  private val directoryCache = ConcurrentHashMap<ScheduleKind, List<ScheduleDirectoryEntry>>()

  @Volatile
  private var cacheEpoch: Any = Any()

  fun onSessionChanged(event: SessionChangeEvent) {
    if (event == SessionChangeEvent.SESSION_REPLACED || event == SessionChangeEvent.LOGGED_OUT) {
      clearMemoryCache()
    }
  }

  fun clearMemoryCache() {
    synchronized(directoryCache) {
      cacheEpoch = Any()
      directoryCache.clear()
      memoryUpdatedAt.clear()
      pendingGroups.clear()
    }
  }

  suspend fun scheduleDirectory(kind: ScheduleKind): List<ScheduleDirectoryEntry> {
    val account = authorizedClient.currentAccount() ?: return emptyList()
    val entries = local?.scheduleDirectory(kind) ?: directoryCache[kind].orEmpty()
    return entries.takeIf { authorizedClient.isSameAccount(account) }.orEmpty()
  }

  suspend fun relatedSchedules(
    name: String,
    kind: ScheduleKind,
    known: List<TimeTable>,
  ): List<Choice> {
    val account = authorizedClient.currentAccount() ?: return emptyList()
    val matches = local?.relatedSchedules(name, kind, known) ?: participantMatches(
      name = name,
      kind = kind,
      choices = directoryCache[kind].orEmpty().map(ScheduleDirectoryEntry::choice) +
        known.map(TimeTable::choice),
    )
    return matches.takeIf { authorizedClient.isSameAccount(account) }.orEmpty()
  }

  // A deadline may interrupt a batch after a sibling has already committed its rows.
  fun partialGroups(): List<ScheduleDirectoryEntry> = synchronized(directoryCache) {
    pendingGroups.values.flatMap { part -> part.entries }
  }

  /**
   * Loads [catalog] into local/in-memory storage under the per-catalog mutex, bounded by
   * [timeoutMillis] so neither direct callers nor lock-queued waiters can hang indefinitely.
   */
  suspend fun loadScheduleDirectory(
    catalog: Catalog,
    onFirstGroups: suspend () -> Unit = {},
    force: Boolean = false,
    online: () -> Boolean = { true },
    timeoutMillis: Long = DEFAULT_DIRECTORY_TIMEOUT_MS,
  ): Boolean {
    val lock = directoryLocks[catalog] ?: return false
    val initialEpoch = requestGate.currentEpoch()
    val initialCacheEpoch = cacheEpoch
    val initialAccount = authorizedClient.currentAccount() ?: throw EiosSessionUnavailable()
    val guard = LoadGuard(initialEpoch, initialCacheEpoch, initialAccount, local?.accountContext)
    return try {
      awaitScheduleResult(timeoutMillis) {
        lock.withLock {
          loadLockedDirectory(catalog, guard, onFirstGroups, force, online)
        }
      }
    } catch (timeout: TimeoutCancellationException) {
      logDirectoryTimeout(catalog, timeoutMillis)
      throw timeout
    } catch (cancelled: CancellationException) {
      diagnosticLog("CATALOG_CANCELLED $catalog")
      throw cancelled
    } catch (error: Exception) {
      logDirectoryFailure(catalog, guard, timeoutMillis, error)
      throw error
    }
  }

  suspend fun catalog(catalog: Catalog, faculty: Int? = null): List<Choice> =
    withContext(Dispatchers.IO) {
      require(catalog != Catalog.OWN) { "Catalog.OWN is owned by ProfileRepository." }
      val requestEpoch = requestGate.currentEpoch()
      val requestCacheEpoch = cacheEpoch
      val requestStorageContext = local?.accountContext
      val requestAccount = authorizedClient.currentAccount()
      val query = if (faculty == null) {
        emptyMap()
      } else {
        mapOf("facultyId" to faculty)
      }
      val method = if (browser && catalog == Catalog.TEACHERS) {
        "teacherList2"
      } else {
        catalog.method
      }
      val items = requestGate.read(method, query).objects(catalog.list)
      if (browser) {
        diagnosticLog("CATALOG $method count=${items.size}")
      }
      val entries = items.map { item ->
        val label = item.requiredText(catalog.label)
        val building = if (catalog == Catalog.ROOMS) {
          item.text("auditoryBuild")
        } else {
          null
        }
        val name = if (building.isNullOrBlank()) {
          label
        } else {
          "$label · $building"
        }
        CatalogEntry(
          Choice(item.number(catalog.id), name, catalog.kind),
          item.text("specName"),
          item.text("learnForm"),
        )
      }
      if (requestEpoch !== requestGate.currentEpoch() ||
        requestCacheEpoch !== cacheEpoch ||
        (requestAccount != null && !authorizedClient.isSameAccount(requestAccount))
      ) {
        throw EiosSessionUnavailable()
      }
      if (local != null && requestStorageContext != null) {
        local.withCapturedGeneration(requestStorageContext) {
          local.saveUniversityCatalog(catalog, faculty, entries)
        }
      }
      entries.map(CatalogEntry::choice).sortedBy(Choice::name)
    }

  private suspend fun loadLockedDirectory(
    catalog: Catalog,
    guard: LoadGuard,
    onFirstGroups: suspend () -> Unit,
    force: Boolean,
    online: () -> Boolean,
  ): Boolean {
    checkOwner(guard)
    val savedAt = if (local == null) {
      memoryUpdatedAt[catalog]
    } else {
      local.directoryUpdatedAt(catalog)
    }
    val incomplete = catalog == Catalog.GROUPS && synchronized(directoryCache) {
      ensureOwnerLocked(guard)
      pendingGroups.isNotEmpty()
    }
    if (!force && !incomplete && freshness.directory(savedAt, clock.epochMillis())) {
      logDirectoryCount("CATALOG_CACHED", catalog)
      return false
    }
    checkRequestAllowed(guard, online)
    val entries = when (catalog) {
      Catalog.TEACHERS -> catalog(Catalog.TEACHERS).map { choice -> ScheduleDirectoryEntry(choice) }
      Catalog.GROUPS -> loadGroups(guard, online, onFirstGroups)
      else -> return false
    }
    checkOwner(guard)
    commitCompletedDirectory(catalog, guard, entries)
    logDirectoryCount("CATALOG_COMPLETE", catalog)
    return true
  }

  private suspend fun commitCompletedDirectory(
    catalog: Catalog,
    guard: LoadGuard,
    entries: List<ScheduleDirectoryEntry>,
  ) {
    val completedAt = clock.epochMillis()
    if (local != null) {
      checkOwner(guard)
      suspend fun complete() {
        local.completeDirectory(
          catalog,
          entries.mapTo(mutableSetOf()) { entry -> entry.choice.id },
          completedAt,
        )
      }

      val captured = guard.storageContext
      if (captured != null) {
        local.withCapturedGeneration(captured) { complete() }
      } else {
        complete()
      }
      if (catalog == Catalog.GROUPS) {
        synchronized(directoryCache) {
          if (isOwnerCurrentLocked(guard)) {
            pendingGroups.clear()
          }
        }
      }
      return
    }
    synchronized(directoryCache) {
      ensureOwnerLocked(guard)
      directoryCache[requireNotNull(catalog.kind)] = entries
      memoryUpdatedAt[catalog] = completedAt
      if (catalog == Catalog.GROUPS) {
        pendingGroups.clear()
      }
    }
  }

  private suspend fun loadGroups(
    guard: LoadGuard,
    online: () -> Boolean,
    onFirstGroups: suspend () -> Unit,
  ): List<ScheduleDirectoryEntry> {
    val faculties = catalog(Catalog.FACULTIES).distinctBy(Choice::id)
    val now = clock.epochMillis()
    val missing = synchronized(directoryCache) {
      ensureOwnerLocked(guard)
      faculties.filterNot { faculty ->
        freshness.directory(pendingGroups[faculty.id]?.savedAt, now)
      }
    }
    var failure: EiosError? = null
    var published = false
    val batchSize = minOf(MAX_GROUP_BATCH_SIZE, policy.maxConcurrentRequests)
    // Avoid queuing a third faculty behind a request that may deny access.
    for (batch in missing.chunked(batchSize)) {
      checkRequestAllowed(guard, online)
      val errors = fetchFacultyBatch(batch, guard, online)
      failure = collectBatchFailures(failure, errors)
      val hasBatchEntries = synchronized(directoryCache) {
        ensureOwnerLocked(guard)
        batch.any { faculty ->
          pendingGroups[faculty.id]?.entries?.isNotEmpty() == true
        }
      }
      if (!published && hasBatchEntries) {
        published = true
        onFirstGroups()
      }
    }
    if (failure != null) {
      throw failure
    }
    currentCoroutineContext().ensureActive()
    val assembled = synchronized(directoryCache) {
      ensureOwnerLocked(guard)
      faculties.flatMap { faculty ->
        val part = checkNotNull(pendingGroups[faculty.id]) {
          "Missing pending groups for faculty ${faculty.id} under active cache epoch"
        }
        part.entries.map { entry -> entry.copy(faculty = faculty.name) }
      }
    }
    return assembled
      .distinctBy { entry -> entry.choice.id }
      .sortedBy { entry -> entry.choice.name }
  }

  private suspend fun fetchFacultyBatch(
    batch: List<Choice>,
    guard: LoadGuard,
    online: () -> Boolean,
  ): List<Exception> = coroutineScope {
    batch.map { faculty ->
      async {
        fetchSingleFaculty(faculty, guard, online)
      }
    }.awaitAll().filterNotNull()
  }

  private suspend fun fetchSingleFaculty(
    faculty: Choice,
    guard: LoadGuard,
    online: () -> Boolean,
  ): Exception? {
    checkRequestAllowed(guard, online)
    val groups = try {
      catalog(Catalog.GROUPS, faculty.id)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (error: Exception) {
      if (!error.isLocalDirectoryFailure()) {
        throw error
      }
      return error
    }
    checkOwner(guard)
    val rows = groups.map { group -> ScheduleDirectoryEntry(group, faculty = faculty.name) }
    synchronized(directoryCache) {
      ensureOwnerLocked(guard)
      pendingGroups[faculty.id] = FacultyPart(rows, clock.epochMillis())
      if (local == null) {
        val old = directoryCache[ScheduleKind.GROUP].orEmpty()
        directoryCache[ScheduleKind.GROUP] = (rows + old).distinctBy { entry -> entry.choice.id }
      }
    }
    return null
  }

  private fun collectBatchFailures(existing: EiosError?, errors: List<Exception>): EiosError? {
    var accumulated = existing
    for (error in errors) {
      if (accumulated == null) {
        accumulated = EiosError("Не удалось загрузить группы всех институтов.").also { wrapper ->
          wrapper.initCause(error)
        }
      } else {
        accumulated.addSuppressed(error)
      }
    }
    return accumulated
  }

  private fun isOwnerCurrentLocked(guard: LoadGuard): Boolean = guard.cacheEpoch === cacheEpoch &&
    guard.requestEpoch === requestGate.currentEpoch() &&
    authorizedClient.isSameAccount(guard.account)

  private fun ensureOwnerLocked(guard: LoadGuard) {
    if (!isOwnerCurrentLocked(guard)) {
      throw EiosSessionUnavailable()
    }
  }

  private suspend fun checkOwner(guard: LoadGuard) {
    currentCoroutineContext().ensureActive()
    synchronized(directoryCache) {
      ensureOwnerLocked(guard)
    }
  }

  private suspend fun checkRequestAllowed(guard: LoadGuard, online: () -> Boolean) {
    checkOwner(guard)
    if (!online()) {
      throw EiosAuthFailure(EiosAuthProblem.OFFLINE)
    }
    if (authorization.value.phase.waitsForUser) {
      throw EiosRecoveryCodeRequired()
    }
    directoryPause()?.let { paused -> throw paused }
  }

  private fun Exception.isLocalDirectoryFailure(): Boolean {
    if (this is NetworkPaused || this is EiosRefreshFailure || directoryPause() != null) {
      return false
    }
    if (this is SerializationException || (this is EiosInvalidResponse && http == null)) {
      return true
    }
    if (this !is EiosError || this is EiosConnectionSecurityFailure) {
      return false
    }
    if (this is EiosSessionUnavailable && this !is EiosTransientFailure) {
      return false
    }
    val status = http?.status
      ?: return NetworkFailure.classify(this).kind == NetworkFailureKind.TIMEOUT
    return status in HTTP_OK_RANGE ||
      status in RECOVERABLE_HTTP_STATUSES ||
      status in HTTP_SERVER_ERROR_RANGE
  }

  private suspend fun logDirectoryCount(tag: String, catalog: Catalog) {
    val count = catalog.kind?.let { kind ->
      local?.scheduleDirectory(kind)?.size ?: directoryCache[kind]?.size ?: 0
    } ?: 0
    diagnosticLog("$tag $catalog count=$count")
  }

  private fun logDirectoryTimeout(catalog: Catalog, timeoutMillis: Long) {
    val partial = if (catalog == Catalog.GROUPS) {
      partialGroups().size
    } else {
      0
    }
    diagnosticLog("CATALOG_TIMEOUT $catalog timeoutMs=$timeoutMillis partial=$partial")
  }

  private fun logDirectoryFailure(
    catalog: Catalog,
    guard: LoadGuard,
    timeoutMillis: Long,
    error: Exception,
  ) {
    val ownerRejected = error is EiosSessionUnavailable && !synchronized(directoryCache) {
      isOwnerCurrentLocked(guard)
    }
    if (ownerRejected) {
      diagnosticLog("CATALOG_REJECTED $catalog")
      return
    }
    val category = NetworkFailure.classify(error).kind
    if (category == NetworkFailureKind.TIMEOUT) {
      logDirectoryTimeout(catalog, timeoutMillis)
    } else {
      diagnosticLog("CATALOG_FAILED $catalog category=$category")
    }
  }

  private companion object {
    const val DEFAULT_DIRECTORY_TIMEOUT_MS = 60_000L
    const val MAX_GROUP_BATCH_SIZE = 3
    val HTTP_OK_RANGE = 200..299
    val HTTP_SERVER_ERROR_RANGE = 500..599
    val RECOVERABLE_HTTP_STATUSES = setOf(400, 404, 408, 422)
  }
}
