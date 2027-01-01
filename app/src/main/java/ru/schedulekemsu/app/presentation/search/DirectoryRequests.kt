package ru.schedulekemsu.app.presentation.search

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.EiosRecoveryCodeRequired
import ru.schedulekemsu.app.EiosRefreshFailure
import ru.schedulekemsu.app.FailedOperation
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkFailure
import ru.schedulekemsu.app.NetworkFailureKind
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.ScheduleConnection
import ru.schedulekemsu.app.ScheduleDirectoryEntry
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.asLocalStorageFailure
import ru.schedulekemsu.app.awaitScheduleResult
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.settings.CacheClearState
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.failureFor

/** One producer per catalog in the search owner's scope. Only its own waiter may stop waiting. */
internal class DirectoryRequests(
  private val scope: CoroutineScope,
  private val directoryRepository: DirectoryRepository,
  private val authRepository: AuthRepository,
  private val network: NetworkCoordinator,
  private val connections: StateFlow<ScheduleConnection>,
  private val cacheClearState: StateFlow<CacheClearState>,
  private val accountStorageContextProvider: () -> CoroutineContext,
  private val readLocal: suspend (ScheduleKind) -> List<ScheduleDirectoryEntry>,
  private val visible: () -> Boolean,
  private val rows: (Catalog) -> List<ScheduleDirectoryEntry>,
  private val loading: (Catalog, Boolean) -> Unit,
  private val entries: (Catalog, List<ScheduleDirectoryEntry>) -> Unit,
  private val errorMessage: (Catalog, String?) -> Unit,
) {
  private class Request(
    val catalog: Catalog,
    val kind: ScheduleKind,
    val account: AccountIdentity,
    val generation: Long,
    priority: NetworkPriority,
    forced: Boolean = false,
  ) {
    val work = NetworkWork(priority)
    val background = priority == NetworkPriority.SYNC || priority == NetworkPriority.PREFETCH
    val operation = if (catalog == Catalog.GROUPS) {
      FailedOperation.GROUPS
    } else {
      FailedOperation.TEACHERS
    }
    lateinit var job: Job
    var waiter: Job? = null
    var recovering = false
    var refreshPending = false
    var pendingForce = false
    var forceRequested = forced
    var waiterTimedOut = false
  }

  private val requestLock = Any()
  private val requests = mutableMapOf<Catalog, Request>()
  private val failures = mutableMapOf<Catalog, Exception>()

  fun lastFailure(catalog: Catalog): Exception? = synchronized(requestLock) { failures[catalog] }

  fun activeRequests(): List<Job> = synchronized(requestLock) { requests.values.map { it.job } }

  /** Reset the UI and detach its owners atomically. Cancellation runs outside the monitor. */
  fun cancelIf(reset: () -> Boolean) {
    val jobs = synchronized(requestLock) {
      if (!reset()) {
        return
      }
      val detached = requests.values.flatMap { listOfNotNull(it.job, it.waiter) }
      requests.keys.forEach { loading(it, false) }
      failures.keys.forEach { errorMessage(it, null) }
      requests.clear()
      failures.clear()
      detached
    }
    jobs.forEach { it.cancel() }
  }

  fun loadDirectory(
    catalog: Catalog,
    priority: NetworkPriority = NetworkPriority.INTERACTIVE,
    force: Boolean = false,
    restored: Boolean = false,
  ): Job? {
    val kind = catalog.kind ?: return null
    val account = authRepository.currentAccount() ?: return null
    val cache = cacheClearState.value
    if (cache.clearing) {
      return null
    }
    var replaced: Request? = null
    var promote: NetworkWork? = null
    val job = synchronized(requestLock) {
      if (!account.matchesScheduleAccount(authRepository.currentAccount()) ||
        cache != cacheClearState.value
      ) {
        return null
      }
      val existing = requests[catalog]
      if (existing != null && existing.owns(account, cache)) {
        promote = existing.work
        if (force) {
          existing.forceRequested = true
        }
        if ((restored || force) && existing.recovering) {
          existing.refreshPending = true
          existing.pendingForce = existing.pendingForce || force
        }
        reuse(existing, priority)
      } else {
        replaced = existing
        register(Request(catalog, kind, account, cache.generation, priority, forced = force), force)
      }
    }
    replaced?.waiter?.cancel()
    replaced?.job?.cancel()
    promote?.let { network.promote(it, priority) }
    job.start()
    return job
  }

  private fun Request.owns(owner: AccountIdentity?, cache: CacheClearState): Boolean =
    account.matchesScheduleAccount(owner) && generation == cache.generation && !cache.clearing

  private fun Request.current(): Boolean =
    requests[catalog] === this && owns(authRepository.currentAccount(), cacheClearState.value)

  private inline fun Request.publish(change: () -> Unit) {
    synchronized(requestLock) {
      if (job.isActive && current()) {
        change()
      }
    }
  }

  private fun reuse(request: Request, priority: NetworkPriority): Job {
    if (!request.background || priority == NetworkPriority.SYNC ||
      priority == NetworkPriority.PREFETCH
    ) {
      return request.job
    }
    request.waiter?.takeUnless { it.isCompleted || it.isCancelled }?.let { return it }
    val waiter = scope.launch(start = CoroutineStart.LAZY) {
      try {
        awaitScheduleResult(FOREGROUND_TIMEOUT_MS) { request.job.join() }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        request.handleWaiterFailure(error)
      }
    }
    request.waiter = waiter
    loading(request.catalog, true)
    waiter.invokeOnCompletion {
      synchronized(requestLock) {
        if (request.current() && request.waiter === waiter) {
          request.waiter = null
          loading(request.catalog, false)
        }
      }
    }
    return waiter
  }

  /** Register lazily under the monitor. The caller starts the job after releasing it. */
  private fun register(request: Request, force: Boolean): Job {
    val job = scope.launch(
      request.work + accountStorageContextProvider(),
      start = CoroutineStart.LAZY
    ) {
      request.execute(force)
    }
    request.job = job
    requests[request.catalog] = request
    loading(request.catalog, !request.background)
    job.invokeOnCompletion { cause -> complete(request, cause) }
    return job
  }

  private fun complete(request: Request, cause: Throwable?) {
    val retry = synchronized(requestLock) {
      if (requests[request.catalog] !== request) {
        return
      }
      val pending = cause == null && request.refreshPending && request.current() &&
        (visible() || request.pendingForce) &&
        connections.value.online && !authRepository.authorization.value.phase.waitsForUser &&
        network.paused() == null
      requests.remove(request.catalog)
      if (pending) {
        register(
          Request(
            request.catalog,
            request.kind,
            request.account,
            request.generation,
            NetworkPriority.INTERACTIVE,
            forced = request.pendingForce,
          ),
          force = request.pendingForce,
        )
      } else {
        loading(request.catalog, false)
        null
      }
    }
    retry?.start()
  }

  private suspend fun Request.execute(force: Boolean) {
    try {
      val timeout = if (background) {
        BACKGROUND_TIMEOUT_MS
      } else {
        FOREGROUND_TIMEOUT_MS
      }
      awaitScheduleResult(timeout) {
        try {
          load(force, timeout)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (error: Exception) {
          recoverPartial(error)
          throw error
        }
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (error: Exception) {
      currentCoroutineContext().ensureActive()
      handleFailure(error)
    }
  }

  private suspend fun Request.publishLocal(): List<ScheduleDirectoryEntry> {
    val rows = try {
      readLocal(kind)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (error: Exception) {
      throw asLocalStorageFailure(error)
    }
    currentCoroutineContext().ensureActive()
    publish { entries(catalog, rows) }
    return rows
  }

  private suspend fun Request.load(force: Boolean, timeoutMillis: Long) {
    val local = publishLocal()
    if (!owns(authRepository.currentAccount(), cacheClearState.value) ||
      !connections.value.online || authRepository.authorization.value.phase.waitsForUser
    ) {
      return
    }
    val updated = directoryRepository.loadScheduleDirectory(
      catalog = catalog,
      onFirstGroups = {
        if (local.isEmpty()) {
          publishLocal()
        }
      },
      force = force,
      online = { connections.value.online },
      timeoutMillis = timeoutMillis,
    )
    if (updated) {
      publishLocal()
      publish {
        waiterTimedOut = false
        failures.remove(catalog)
        errorMessage(catalog, null)
      }
    } else {
      publish {
        if (waiterTimedOut) {
          waiterTimedOut = false
          failures.remove(catalog)
          errorMessage(catalog, null)
        }
        if (forceRequested && !force) {
          refreshPending = true
          pendingForce = true
        }
      }
    }
  }

  private suspend fun Request.recoverPartial(error: Exception) {
    publish { recovering = true }
    try {
      publishLocal()
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (readError: Exception) {
      if (readError !== error) {
        error.addSuppressed(readError)
      }
    }
  }

  private fun Request.failure(error: Exception) = error.failureFor(
    operation,
    rows(catalog).isNotEmpty(),
    authRepository.authorization.value.phase
  ).record()

  private fun Request.partialGroupsOnTimeout(error: Exception): List<ScheduleDirectoryEntry> {
    if (catalog != Catalog.GROUPS ||
      NetworkFailure.classify(error).kind != NetworkFailureKind.TIMEOUT
    ) {
      return emptyList()
    }
    val groups = directoryRepository.partialGroups()
    if (groups.isEmpty()) {
      return emptyList()
    }
    return (groups + rows(catalog))
      .distinctBy { it.choice.id }
      .sortedBy { it.choice.name }
  }

  private fun Request.handleWaiterFailure(error: Exception) {
    val partial = partialGroupsOnTimeout(error)
    publish {
      if (partial.isNotEmpty()) {
        entries(catalog, partial)
      }
      waiterTimedOut = true
      failures[catalog] = error
      errorMessage(catalog, failure(error).message)
    }
  }

  private fun Request.handleFailure(error: Exception) {
    val partial = partialGroupsOnTimeout(error)
    publish {
      if (partial.isNotEmpty()) {
        entries(catalog, partial)
      }
      waiterTimedOut = false
      failures[catalog] = error
      val failure = failure(error)
      if (!failure.retryable || error is EiosRecoveryCodeRequired || error is EiosRefreshFailure) {
        refreshPending = false
        pendingForce = false
        recovering = false
      }
      if (error !is EiosRecoveryCodeRequired) {
        errorMessage(catalog, failure.message)
      }
    }
  }

  private companion object {
    const val FOREGROUND_TIMEOUT_MS = 60_000L
    const val BACKGROUND_TIMEOUT_MS = 180_000L
  }
}
