package ru.schedulekemsu.app.presentation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import ru.schedulekemsu.app.awaitScheduleResult
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleDirectoryEntry
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.matchesScheduleAccount
import ru.schedulekemsu.app.EiosRefreshFailure
import ru.schedulekemsu.app.EiosRecoveryCodeRequired
import ru.schedulekemsu.app.FailedOperation
import ru.schedulekemsu.app.failureFor
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.ScheduleRepository
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.ui.schedule.ScheduleSearchCategory
import ru.schedulekemsu.app.ui.state.ScheduleSection
import ru.schedulekemsu.app.ui.state.ScreenState
import kotlin.coroutines.CoroutineContext

internal class ScheduleSearchController(
    private val screen: MutableStateFlow<ScreenState>,
    private val scope: CoroutineScope,
    private val repository: ScheduleRepository,
    private val network: NetworkCoordinator,
    private val accountContext: () -> CoroutineContext,
    private val online: () -> Boolean,
  private val readLocal: suspend (ScheduleKind) -> List<ScheduleDirectoryEntry> =
    repository.directoryRepository::scheduleDirectory,
  private val directoryRepository: DirectoryRepository = repository.directoryRepository,
) {
    private class DirectoryRequest(val job: Job, val work: NetworkWork, val background: Boolean) {
        var waiter: Job? = null
        var recovering = false
        var refreshPending = false
    }

    private val directoryRequests = mutableMapOf<Catalog, DirectoryRequest>()

    private val failures = mutableMapOf<Catalog, Exception>()

    @Synchronized
    fun lastFailure(catalog: Catalog): Exception? = failures[catalog]

    @Synchronized
    fun cancelDirectories(): List<Job> {
        val jobs = activeRequests() + directoryRequests.values.mapNotNull { it.waiter }
        directoryRequests.clear()
        failures.clear()
        screen.update { it.copy(directoryLoading = emptySet(), directoryErrors = emptyMap()) }
        jobs.forEach { it.cancel() }
        return jobs
    }

    @Synchronized
    fun activeRequests(): List<Job> = directoryRequests.values.map { it.job }

    fun openScheduleSearch() {
        val current = screen.value
        if (!current.hasSession || current.logoutPending || current.section != ScheduleSection.OWN) return
        screen.update { it.withScheduleSearchVisibility(true) }
        refreshVisibleDirectories(restored = false)
    }

    fun refreshVisibleDirectories(restored: Boolean = true) {
        if (!screen.value.showScheduleSearch) return
        loadDirectory(Catalog.TEACHERS, restored = restored)
        loadDirectory(Catalog.GROUPS, restored = restored)
    }

    fun closeScheduleSearch() {
        screen.update { it.withScheduleSearchVisibility(false) }
    }

    fun updateScheduleSearchQuery(query: String) {
        screen.update { it.withScheduleSearchQuery(query) }
    }

    fun updateScheduleSearchCategory(category: ScheduleSearchCategory) {
        screen.update { it.withScheduleSearchCategory(category) }
    }

    fun resetScheduleSearch() {
        screen.update { it.resetScheduleSearchState() }
    }

    fun retryDirectories(category: ScheduleSearchCategory) {
        loadDirectory(category.catalog, force = true)
    }

    suspend fun lookupParticipant(kind: ScheduleKind, matches: suspend () -> List<Choice>): List<Choice> {
        val account = repository.session ?: return emptyList()
        return awaitScheduleResult {
            val local = matches()
            if (local.isNotEmpty() || !online() || repository.authorization.value.phase.waitsForUser) local
            else {
                val catalog = if (kind == ScheduleKind.GROUP) Catalog.GROUPS else Catalog.TEACHERS
                if (!account.matchesScheduleAccount(repository.session)) return@awaitScheduleResult emptyList()
                loadDirectory(catalog, participant = true)?.join()
                if (account.matchesScheduleAccount(repository.session)) matches() else emptyList()
            }
        }
    }

    @Synchronized
    fun loadDirectory(
        catalog: Catalog,
        priority: NetworkPriority = NetworkPriority.INTERACTIVE,
        force: Boolean = false,
        restored: Boolean = false,
        participant: Boolean = false
    ): Job? {
        val kind = catalog.kind ?: return null
        val account = repository.session ?: return null
        val current = screen.value
        if (!current.hasSession || current.logoutPending || current.cacheClearing) return null
        val background = priority == NetworkPriority.SYNC || priority == NetworkPriority.PREFETCH
        val operation = if (catalog == Catalog.GROUPS) FailedOperation.GROUPS else FailedOperation.TEACHERS
        directoryRequests[catalog]?.let { request ->
            network.promote(request.work, priority)
            if (restored && request.recovering) request.refreshPending = true
            // Participant lookup already has a deadline covering both local reads and this join.
            if (!request.background || background || participant) return request.job
            request.waiter?.takeIf { it.isActive }?.let { return it }
            val waiter = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    awaitScheduleResult { request.job.join() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    synchronized(this@ScheduleSearchController) {
                        if (directoryRequests[catalog] === request && account.matchesScheduleAccount(repository.session) &&
                            screen.value.hasSession && !screen.value.logoutPending && !screen.value.cacheClearing
                        ) {
                            val failure = error.failureFor(operation, !screen.value.directories[catalog].isNullOrEmpty(),
                                repository.authorization.value.phase).record()
                            screen.update { it.copy(directoryErrors = it.directoryErrors + (catalog to failure.message)) }
                        }
                    }
                }
            }
            request.waiter = waiter
            screen.update { it.copy(directoryLoading = it.directoryLoading + catalog) }
            waiter.invokeOnCompletion {
                synchronized(this@ScheduleSearchController) {
                    if (directoryRequests[catalog] === request && request.waiter === waiter) {
                        screen.update { it.copy(directoryLoading = it.directoryLoading - catalog) }
                    }
                }
            }
            waiter.start()
            return waiter
        }
        val work = NetworkWork(priority)
        lateinit var job: Job
        fun publish(change: (ScreenState) -> ScreenState) = synchronized(this) {
            if (directoryRequests[catalog]?.job === job && job.isActive) {
                screen.update {
                    if (!it.hasSession || it.logoutPending || it.cacheClearing ||
                        !account.matchesScheduleAccount(repository.session)) it
                    else change(it)
                }
            }
        }
        job = scope.launch(work + accountContext(), start = CoroutineStart.LAZY) {
            suspend fun publishLocal() {
                val entries = readLocal(kind)
                publish { it.copy(directories = it.directories + (catalog to entries)) }
            }
            suspend fun load() {
                try {
                    publishLocal()
                    currentCoroutineContext().ensureActive()
                    if (!account.matchesScheduleAccount(repository.session) ||
                        !online() || repository.authorization.value.phase.waitsForUser) return
                    val hadEntries = !screen.value.directories[catalog].isNullOrEmpty()
          val updated = directoryRepository.loadScheduleDirectory(
            catalog = catalog,
            onFirstGroups = { if (!hadEntries) publishLocal() },
            force = force,
            online = online,
          )
          if (!updated) {
            return
          }
                    publishLocal()
                    publish { it.copy(directoryErrors = it.directoryErrors - catalog) }
                    synchronized(this@ScheduleSearchController) {
                        if (directoryRequests[catalog]?.job === job) failures.remove(catalog)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    synchronized(this@ScheduleSearchController) {
                        directoryRequests[catalog]?.takeIf { it.job === job }?.recovering = true
                    }
                    // Even a failed final batch can have committed new rows.
                    try {
                        publishLocal()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (readError: Exception) {
                        if (readError !== error) error.addSuppressed(readError)
                    }
                    throw error
                }
            }
            try {
                awaitScheduleResult(if (background) 180_000L else 60_000L) { load() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (catalog == Catalog.GROUPS && error.cause is java.net.SocketTimeoutException) publish { state ->
          val partial = directoryRepository.partialGroups()
          if (partial.isEmpty()) {
            state
          } else {
            val rows = (partial + state.directories[catalog].orEmpty())
              .distinctBy { entry -> entry.choice.id }
            state.copy(directories = state.directories + (catalog to rows))
          }
                }
                synchronized(this@ScheduleSearchController) {
                    if (directoryRequests[catalog]?.job === job && account.matchesScheduleAccount(repository.session)) {
                        failures[catalog] = error
                    }
                }
                val failure = error.failureFor(operation, !screen.value.directories[catalog].isNullOrEmpty(),
                    repository.authorization.value.phase).record()
                if (!failure.retryable || error is EiosRecoveryCodeRequired || error is EiosRefreshFailure) {
                    synchronized(this@ScheduleSearchController) {
                        directoryRequests[catalog]?.takeIf { it.job === job }?.apply {
                            recovering = false
                            refreshPending = false
                        }
                    }
                }
                if (error !is EiosRecoveryCodeRequired) publish {
                    it.copy(directoryErrors = it.directoryErrors + (catalog to failure.message))
                }
            }
        }
        directoryRequests[catalog] = DirectoryRequest(job, work, background)
        if (!background) screen.update { it.copy(directoryLoading = it.directoryLoading + catalog) }
        job.invokeOnCompletion { cause ->
            synchronized(this@ScheduleSearchController) {
                if (directoryRequests[catalog]?.job === job) {
                    val request = directoryRequests.remove(catalog)!!
                    screen.update { it.copy(directoryLoading = it.directoryLoading - catalog) }
                    if (cause == null && request.refreshPending && screen.value.showScheduleSearch &&
                        screen.value.hasSameAccount(repository.session) &&
                        account.matchesScheduleAccount(repository.session) && online() &&
                        !repository.authorization.value.phase.waitsForUser && network.paused() == null
                    ) loadDirectory(catalog)
                }
            }
        }
        job.start()
        return job
    }
}
