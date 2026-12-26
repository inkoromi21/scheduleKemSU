package ru.schedulekemsu.app.presentation.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.net.SocketTimeoutException
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosRecoveryCodeRequired
import ru.schedulekemsu.app.EiosRefreshFailure
import ru.schedulekemsu.app.FailedOperation
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.ScheduleDirectoryEntry
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.awaitScheduleResult
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.data.settings.CacheClearState
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.failureFor
import ru.schedulekemsu.app.matchesScheduleAccount

/**
 * Owns schedule search visibility, query, categories, lazy directory loading, off-main-thread
 * filtering, retry handling, offline fallback, and account isolation without depending on
 * other ViewModels or the legacy ScheduleRepository facade.
 */
internal class SearchViewModel(
  private val directoryRepository: DirectoryRepository,
  private val authRepository: AuthRepository,
  private val network: NetworkCoordinator,
  private val networkStatus: NetworkStatusProvider,
  private val cacheClearState: StateFlow<CacheClearState> = MutableStateFlow(CacheClearState()),
  private val accountStorageContextProvider: () -> CoroutineContext = { EmptyCoroutineContext },
  private val readLocal: suspend (ScheduleKind) -> List<ScheduleDirectoryEntry> =
    directoryRepository::scheduleDirectory,
  private val filterDispatcher: CoroutineDispatcher = Dispatchers.Default,
  coroutineScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) : ViewModel(coroutineScope) {
  private class DirectoryRequest(val job: Job, val work: NetworkWork, val background: Boolean) {
    var waiter: Job? = null
    var recovering = false
    var refreshPending = false
  }

  private data class LocalSearchState(
    val visible: Boolean = false,
    val query: String = "",
    val category: ScheduleSearchCategory = ScheduleSearchCategory.TEACHERS,
    val directories: Map<Catalog, List<ScheduleDirectoryEntry>> = emptyMap(),
    val directoryLoading: Set<Catalog> = emptySet(),
    val directoryErrors: Map<Catalog, String> = emptyMap(),
  )

  private data class FilterInput(
    val directories: Map<Catalog, List<ScheduleDirectoryEntry>> = emptyMap(),
    val category: ScheduleSearchCategory = ScheduleSearchCategory.TEACHERS,
    val query: String = "",
  )

  private data class FilteredResults(
    val input: FilterInput = FilterInput(),
    val matches: List<DirectoryMatches> = emptyList(),
  )

  private val requestLock = Any()
  private val directoryRequests = mutableMapOf<Catalog, DirectoryRequest>()
  private val failures = mutableMapOf<Catalog, Exception>()

  private val localState = MutableStateFlow(LocalSearchState())
  private val filteredResults = MutableStateFlow(FilteredResults())
  private val connections = networkStatus.connections
    .stateIn(viewModelScope, SharingStarted.Eagerly, networkStatus.current())

  val uiState: StateFlow<SearchUiState> = combine(
    localState,
    filteredResults,
    authRepository.state,
    connections,
  ) { local, filtered, sessionState, connection ->
    val account = sessionState.account
    if (account == null) {
      SearchUiState(
        offline = !connection.online,
        authorization = sessionState.authorization,
      )
    } else {
      val expectedInput = FilterInput(local.directories, local.category, local.query)
      val catalogEmpty = local.directories[local.category.catalog].isNullOrEmpty()
      val resultsReady = catalogEmpty || filtered.input == expectedInput
      val results = when {
        catalogEmpty -> emptyList()
        filtered.input.category == local.category -> filtered.matches
        else -> emptyList()
      }
      SearchUiState(
        visible = local.visible,
        query = local.query,
        category = local.category,
        directories = local.directories,
        results = results,
        resultsReady = resultsReady,
        directoryLoading = local.directoryLoading,
        directoryErrors = local.directoryErrors,
        offline = !connection.online,
        authorization = sessionState.authorization,
      )
    }
  }.stateIn(
    scope = viewModelScope,
    started = SharingStarted.Eagerly,
    initialValue = buildInitialState(),
  )

  init {
    observeFilterInput()
    observeSessionState()
    observeNetworkChanges()
    observeCacheLifecycle()
  }

  fun openSearch() {
    if (authRepository.session == null || cacheClearState.value.clearing) {
      return
    }
    localState.update { current ->
      if (current.visible) current else current.copy(visible = true)
    }
    refreshVisibleDirectories(restored = false)
  }

  fun closeSearch() {
    localState.update { current ->
      if (current.visible) current.copy(visible = false) else current
    }
  }

  fun updateQuery(query: String) {
    localState.update { current ->
      if (current.query == query) current else current.copy(query = query)
    }
  }

  fun updateCategory(category: ScheduleSearchCategory) {
    localState.update { current ->
      if (current.category == category) current else current.copy(category = category)
    }
  }

  fun resetSearch() {
    localState.update { current ->
      current.copy(query = "", category = ScheduleSearchCategory.TEACHERS)
    }
  }

  fun retry(category: ScheduleSearchCategory) {
    loadDirectory(category.catalog, force = true)
  }

  fun chooseResult(choice: Choice): Boolean {
    val current = localState.value
    if (!current.visible || authRepository.session == null || cacheClearState.value.clearing) {
      return false
    }
    val catalog = when (choice.kind) {
      ScheduleKind.TEACHER -> Catalog.TEACHERS
      ScheduleKind.GROUP -> Catalog.GROUPS
      else -> return false
    }
    val found = current.directories[catalog]
      ?.any { entry -> entry.choice.key == choice.key } == true
    if (!found) {
      return false
    }
    localState.update { state -> state.copy(visible = false) }
    return true
  }

  fun refreshVisibleDirectories(restored: Boolean = true) {
    if (!localState.value.visible) {
      return
    }
    loadDirectory(Catalog.TEACHERS, restored = restored)
    loadDirectory(Catalog.GROUPS, restored = restored)
  }

  internal fun lastFailure(catalog: Catalog): Exception? = synchronized(requestLock) {
    failures[catalog]
  }

  internal fun activeRequests(): List<Job> = synchronized(requestLock) {
    directoryRequests.values.map { request -> request.job }
  }

  internal fun cancelDirectories(): List<Job> = synchronized(requestLock) {
    val jobs = directoryRequests.values.map { request -> request.job } +
      directoryRequests.values.mapNotNull { request -> request.waiter }
    directoryRequests.clear()
    failures.clear()
    localState.update { current ->
      current.copy(directoryLoading = emptySet(), directoryErrors = emptyMap())
    }
    jobs.forEach { job -> job.cancel() }
    jobs
  }

  internal fun loadDirectory(
    catalog: Catalog,
    priority: NetworkPriority = NetworkPriority.INTERACTIVE,
    force: Boolean = false,
    restored: Boolean = false,
    participant: Boolean = false,
  ): Job? = synchronized(requestLock) {
    val kind = catalog.kind ?: return null
    val account = authRepository.session ?: return null
    if (cacheClearState.value.clearing) {
      return null
    }
    val background = priority == NetworkPriority.SYNC || priority == NetworkPriority.PREFETCH
    val operation = if (catalog == Catalog.GROUPS) {
      FailedOperation.GROUPS
    } else {
      FailedOperation.TEACHERS
    }
    directoryRequests[catalog]?.let { existing ->
      return reuseExistingRequest(
        catalog = catalog,
        request = existing,
        account = account,
        priority = priority,
        background = background,
        restored = restored,
        participant = participant,
        operation = operation,
      )
    }
    launchNewDirectoryRequest(
      catalog = catalog,
      kind = kind,
      account = account,
      priority = priority,
      background = background,
      force = force,
      operation = operation,
    )
  }

  override fun onCleared() {
    cancelDirectories()
    super.onCleared()
  }

  private fun buildInitialState(): SearchUiState {
    val sessionState = authRepository.state.value
    return SearchUiState(
      offline = !connections.value.online,
      authorization = sessionState.authorization,
    )
  }

  private fun observeFilterInput() {
    viewModelScope.launch {
      localState
        .map { state -> FilterInput(state.directories, state.category, state.query) }
        .distinctUntilChanged()
        .collectLatest { input ->
          val matches = if (input.directories[input.category.catalog].isNullOrEmpty()) {
            emptyList()
          } else {
            withContext(filterDispatcher) {
              directoryMatches(input.directories, input.category, input.query)
            }
          }
          filteredResults.value = FilteredResults(input, matches)
        }
    }
  }

  private fun observeSessionState() {
    viewModelScope.launch {
      var observedAccount = authRepository.state.value.account
      var wasWaiting = authRepository.state.value.authorization.phase.waitsForUser
      authRepository.state.collect { sessionState ->
        val previousAccount = observedAccount
        val account = sessionState.account
        val waitsForUser = sessionState.authorization.phase.waitsForUser
        observedAccount = account
        if (account == null) {
          wasWaiting = waitsForUser
          resetForSessionChange()
          return@collect
        }
        val accountSwitched = isAccountSwitch(previousAccount, account)
        if (accountSwitched) {
          wasWaiting = waitsForUser
          resetForSessionChange()
          return@collect
        }
        if (wasWaiting && !waitsForUser && connections.value.online) {
          refreshVisibleDirectories(restored = true)
        }
        wasWaiting = waitsForUser
      }
    }
  }

  private fun isAccountSwitch(previous: AccountIdentity?, current: AccountIdentity): Boolean {
    if (previous == null) {
      return false
    }
    val sameIdentity = previous.login == current.login &&
      previous.teacherName == current.teacherName
    val studentRoleResolved = sameIdentity &&
      previous.role == null &&
      current.role == AccountType.STUDENT
    if (studentRoleResolved) {
      return false
    }
    return previous.login != current.login ||
      previous.role != current.role ||
      previous.teacherName != current.teacherName
  }

  private fun resetForSessionChange() {
    cancelDirectories()
    localState.value = LocalSearchState()
    filteredResults.value = FilteredResults()
  }

  private fun observeNetworkChanges() {
    viewModelScope.launch {
      var wasOnline = connections.value.online
      connections.collect { connection ->
        val reconnected = !wasOnline && connection.online
        wasOnline = connection.online
        if (reconnected && authRepository.session != null && !cacheClearState.value.clearing) {
          refreshVisibleDirectories(restored = true)
        }
      }
    }
  }

  private fun observeCacheLifecycle() {
    viewModelScope.launch {
      var lastGeneration = cacheClearState.value.generation
      cacheClearState.collect { state ->
        if (state.clearing) {
          clearLoadedDirectories()
        } else if (state.generation != lastGeneration) {
          lastGeneration = state.generation
          clearLoadedDirectories()
          if (localState.value.visible && authRepository.session != null) {
            refreshVisibleDirectories(restored = false)
          }
        }
      }
    }
  }

  private fun clearLoadedDirectories() {
    cancelDirectories()
    localState.update { current ->
      current.copy(
        directories = emptyMap(),
        directoryLoading = emptySet(),
        directoryErrors = emptyMap(),
      )
    }
  }

  private fun reuseExistingRequest(
    catalog: Catalog,
    request: DirectoryRequest,
    account: Session,
    priority: NetworkPriority,
    background: Boolean,
    restored: Boolean,
    participant: Boolean,
    operation: FailedOperation,
  ): Job {
    network.promote(request.work, priority)
    if (restored && request.recovering) {
      request.refreshPending = true
    }
    // Participant lookup already has a deadline covering both local reads and this join.
    if (!request.background || background || participant) {
      return request.job
    }
    request.waiter?.takeIf { existing -> existing.isActive }?.let { activeWaiter ->
      return activeWaiter
    }
    val waiter = viewModelScope.launch(start = CoroutineStart.LAZY) {
      try {
        awaitScheduleResult { request.job.join() }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (error: Exception) {
        handleWaiterFailure(catalog, request, account, operation, error)
      }
    }
    request.waiter = waiter
    localState.update { current ->
      current.copy(directoryLoading = current.directoryLoading + catalog)
    }
    waiter.invokeOnCompletion {
      synchronized(requestLock) {
        if (directoryRequests[catalog] === request && request.waiter === waiter) {
          localState.update { current ->
            current.copy(directoryLoading = current.directoryLoading - catalog)
          }
        }
      }
    }
    waiter.start()
    return waiter
  }

  private fun handleWaiterFailure(
    catalog: Catalog,
    request: DirectoryRequest,
    account: Session,
    operation: FailedOperation,
    error: Exception,
  ) {
    synchronized(requestLock) {
      if (directoryRequests[catalog] === request &&
        account.matchesScheduleAccount(authRepository.session) &&
        !cacheClearState.value.clearing
      ) {
        val failure = error.failureFor(
          operation,
          !localState.value.directories[catalog].isNullOrEmpty(),
          authRepository.authorization.value.phase,
        ).record()
        localState.update { current ->
          current.copy(directoryErrors = current.directoryErrors + (catalog to failure.message))
        }
      }
    }
  }

  private fun launchNewDirectoryRequest(
    catalog: Catalog,
    kind: ScheduleKind,
    account: Session,
    priority: NetworkPriority,
    background: Boolean,
    force: Boolean,
    operation: FailedOperation,
  ): Job {
    val work = NetworkWork(priority)
    lateinit var job: Job
    val publish: ((LocalSearchState) -> LocalSearchState) -> Unit = { change ->
      publishIfCurrent(catalog, job, account, change)
    }
    job = viewModelScope.launch(
      work + accountStorageContextProvider(),
      start = CoroutineStart.LAZY,
    ) {
      executeDirectoryRequest(
        catalog = catalog,
        kind = kind,
        account = account,
        job = job,
        background = background,
        force = force,
        operation = operation,
        publish = publish,
      )
    }
    directoryRequests[catalog] = DirectoryRequest(job, work, background)
    if (!background) {
      localState.update { current ->
        current.copy(directoryLoading = current.directoryLoading + catalog)
      }
    }
    job.invokeOnCompletion { cause ->
      onDirectoryJobCompleted(catalog, job, account, cause)
    }
    job.start()
    return job
  }

  private fun publishIfCurrent(
    catalog: Catalog,
    job: Job,
    account: Session,
    change: (LocalSearchState) -> LocalSearchState,
  ) {
    synchronized(requestLock) {
      if (directoryRequests[catalog]?.job === job && job.isActive) {
        localState.update { current ->
          if (cacheClearState.value.clearing ||
            !account.matchesScheduleAccount(authRepository.session)
          ) {
            current
          } else {
            change(current)
          }
        }
      }
    }
  }

  private suspend fun executeDirectoryRequest(
    catalog: Catalog,
    kind: ScheduleKind,
    account: Session,
    job: Job,
    background: Boolean,
    force: Boolean,
    operation: FailedOperation,
    publish: ((LocalSearchState) -> LocalSearchState) -> Unit,
  ) {
    suspend fun publishLocal() {
      val entries = readLocal(kind)
      publish { current -> current.copy(directories = current.directories + (catalog to entries)) }
    }

    try {
      val timeout = if (background) BACKGROUND_TIMEOUT_MS else FOREGROUND_TIMEOUT_MS
      awaitScheduleResult(timeout) {
        loadDirectoryBody(
          catalog = catalog,
          account = account,
          job = job,
          force = force,
          publishLocal = ::publishLocal,
          publish = publish,
        )
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (error: Exception) {
      currentCoroutineContext().ensureActive()
      handleDirectoryFailure(catalog, account, job, operation, error, publish)
    }
  }

  private suspend fun loadDirectoryBody(
    catalog: Catalog,
    account: Session,
    job: Job,
    force: Boolean,
    publishLocal: suspend () -> Unit,
    publish: ((LocalSearchState) -> LocalSearchState) -> Unit,
  ) {
    try {
      publishLocal()
      currentCoroutineContext().ensureActive()
      if (!account.matchesScheduleAccount(authRepository.session) ||
        !connections.value.online ||
        authRepository.authorization.value.phase.waitsForUser
      ) {
        return
      }
      val hadEntries = !localState.value.directories[catalog].isNullOrEmpty()
      val updated = directoryRepository.loadScheduleDirectory(
        catalog = catalog,
        onFirstGroups = {
          if (!hadEntries) {
            publishLocal()
          }
        },
        force = force,
        online = { connections.value.online },
      )
      if (!updated) {
        return
      }
      publishLocal()
      publish { current -> current.copy(directoryErrors = current.directoryErrors - catalog) }
      synchronized(requestLock) {
        if (directoryRequests[catalog]?.job === job) {
          failures.remove(catalog)
        }
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (error: Exception) {
      synchronized(requestLock) {
        directoryRequests[catalog]?.takeIf { request -> request.job === job }?.recovering = true
      }
      // Even a failed final batch can have committed new rows.
      try {
        publishLocal()
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (readError: Exception) {
        if (readError !== error) {
          error.addSuppressed(readError)
        }
      }
      throw error
    }
  }

  private fun handleDirectoryFailure(
    catalog: Catalog,
    account: Session,
    job: Job,
    operation: FailedOperation,
    error: Exception,
    publish: ((LocalSearchState) -> LocalSearchState) -> Unit,
  ) {
    if (catalog == Catalog.GROUPS && error.cause is SocketTimeoutException) {
      publish { state ->
        val partial = directoryRepository.partialGroups()
        if (partial.isEmpty()) {
          state
        } else {
          val rows = (partial + state.directories[catalog].orEmpty())
            .distinctBy { entry -> entry.choice.id }
          state.copy(directories = state.directories + (catalog to rows))
        }
      }
    }
    synchronized(requestLock) {
      if (directoryRequests[catalog]?.job === job &&
        account.matchesScheduleAccount(authRepository.session)
      ) {
        failures[catalog] = error
      }
    }
    val failure = error.failureFor(
      operation,
      !localState.value.directories[catalog].isNullOrEmpty(),
      authRepository.authorization.value.phase,
    ).record()
    if (!failure.retryable || error is EiosRecoveryCodeRequired || error is EiosRefreshFailure) {
      synchronized(requestLock) {
        directoryRequests[catalog]?.takeIf { request -> request.job === job }?.apply {
          recovering = false
          refreshPending = false
        }
      }
    }
    if (error !is EiosRecoveryCodeRequired) {
      publish { current ->
        current.copy(directoryErrors = current.directoryErrors + (catalog to failure.message))
      }
    }
  }

  private fun onDirectoryJobCompleted(
    catalog: Catalog,
    job: Job,
    account: Session,
    cause: Throwable?,
  ) {
    synchronized(requestLock) {
      if (directoryRequests[catalog]?.job !== job) {
        return
      }
      val request = directoryRequests.remove(catalog) ?: return
      localState.update { current ->
        current.copy(directoryLoading = current.directoryLoading - catalog)
      }
      if (cause == null &&
        request.refreshPending &&
        localState.value.visible &&
        account.matchesScheduleAccount(authRepository.session) &&
        connections.value.online &&
        !authRepository.authorization.value.phase.waitsForUser &&
        !cacheClearState.value.clearing &&
        network.paused() == null
      ) {
        loadDirectory(catalog)
      }
    }
  }

  private companion object {
    const val FOREGROUND_TIMEOUT_MS = 60_000L
    const val BACKGROUND_TIMEOUT_MS = 180_000L
  }
}
