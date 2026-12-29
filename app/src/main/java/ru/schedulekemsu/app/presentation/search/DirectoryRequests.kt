package ru.schedulekemsu.app.presentation.search

import java.net.SocketTimeoutException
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
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.ScheduleConnection
import ru.schedulekemsu.app.ScheduleDirectoryEntry
import ru.schedulekemsu.app.ScheduleKind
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
  }

  private val requestLock = Any()
  private val requests = mutableMapOf<Catalog, Request>()
  private val failures = mutableMapOf<Catalog, Exception>()

  fun lastFailure(catalog: Catalog): Exception? = synchronized(requestLock) { failures[catalog] }

  fun activeRequests(): List<Job> = synchronized(requestLock) { requests.values.map { it.job } }

  /** Reset the UI and detach its owners atomically. Cancellation runs outside the monitor. */
  fun cancelIf(reset: () -> Boolean) {
    val jobs = synchronized(requestLock) {
      if (!reset()) return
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
    if (cache.clearing) return null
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
        if (restored && existing.recovering) existing.refreshPending = true
        reuse(existing, priority)
      } else {
        replaced = existing
        register(Request(catalog, kind, account, cache.generation, priority), force)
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
      if (job.isActive && current()) change()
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
        awaitScheduleResult { request.job.join() }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        request.publish {
          errorMessage(request.catalog, request.failure(error).message)
        }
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
      if (requests[request.catalog] !== request) return
      val pending = cause == null && request.refreshPending && request.current() && visible() &&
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
            NetworkPriority.INTERACTIVE
          ),
          force = false,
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
      val timeout = if (background) BACKGROUND_TIMEOUT_MS else FOREGROUND_TIMEOUT_MS
      awaitScheduleResult(timeout) {
        try {
          load(force)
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
    val rows = readLocal(kind)
    currentCoroutineContext().ensureActive()
    publish { entries(catalog, rows) }
    return rows
  }

  private suspend fun Request.load(force: Boolean) {
    val local = publishLocal()
    if (!owns(authRepository.currentAccount(), cacheClearState.value) ||
      !connections.value.online || authRepository.authorization.value.phase.waitsForUser
    ) {
      return
    }
    val updated = directoryRepository.loadScheduleDirectory(
      catalog = catalog,
      onFirstGroups = { if (local.isEmpty()) publishLocal() },
      force = force,
      online = { connections.value.online },
    )
    if (updated) {
      publishLocal()
      publish {
        failures.remove(catalog)
        errorMessage(catalog, null)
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
      if (readError !== error) error.addSuppressed(readError)
    }
  }

  private fun Request.failure(error: Exception) = error.failureFor(
    operation,
    rows(catalog).isNotEmpty(),
    authRepository.authorization.value.phase
  ).record()

  private fun Request.handleFailure(error: Exception) {
    val partial = if (catalog == Catalog.GROUPS && error.cause is SocketTimeoutException) {
      val groups = directoryRepository.partialGroups()
      if (groups.isEmpty()) emptyList() else (groups + rows(catalog)).distinctBy { it.choice.id }
    } else {
      emptyList()
    }
    publish {
      if (partial.isNotEmpty()) entries(catalog, partial)
      failures[catalog] = error
      val failure = failure(error)
      if (!failure.retryable || error is EiosRecoveryCodeRequired || error is EiosRefreshFailure) {
        refreshPending = false
        recovering = false
      }
      if (error !is EiosRecoveryCodeRequired) errorMessage(catalog, failure.message)
    }
  }

  private companion object {
    const val FOREGROUND_TIMEOUT_MS = 60_000L
    const val BACKGROUND_TIMEOUT_MS = 180_000L
  }
}
