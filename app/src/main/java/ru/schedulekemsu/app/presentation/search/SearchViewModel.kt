package ru.schedulekemsu.app.presentation.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.ScheduleDirectoryEntry
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.data.settings.CacheClearState
import ru.schedulekemsu.app.domain.model.AccountIdentity

/**
 * Owns schedule search visibility, query, categories, lazy directory loading, off-main-thread
 * filtering, retry handling, offline fallback, and account isolation without depending on
 * other ViewModels.
 */
internal class SearchViewModel(
  directoryRepository: DirectoryRepository,
  private val authRepository: AuthRepository,
  network: NetworkCoordinator,
  networkStatus: NetworkStatusProvider,
  private val cacheClearState: StateFlow<CacheClearState> = MutableStateFlow(CacheClearState()),
  accountStorageContextProvider: () -> CoroutineContext = { EmptyCoroutineContext },
  readLocal: suspend (ScheduleKind) -> List<ScheduleDirectoryEntry> =
    directoryRepository::scheduleDirectory,
  private val filterDispatcher: CoroutineDispatcher = Dispatchers.Default,
  coroutineScope: CoroutineScope? = null,
) : ViewModel(coroutineScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)) {
  private data class LocalSearchState(
    val owner: AccountIdentity?,
    val visible: Boolean = false,
    val query: String = "",
    val category: ScheduleSearchCategory = ScheduleSearchCategory.TEACHERS,
    val directories: Map<Catalog, List<ScheduleDirectoryEntry>> = emptyMap(),
    val directoryLoading: Set<Catalog> = emptySet(),
    val directoryErrors: Map<Catalog, String> = emptyMap(),
  )

  private data class FilterInput(
    val owner: AccountIdentity? = null,
    val directories: Map<Catalog, List<ScheduleDirectoryEntry>> = emptyMap(),
    val category: ScheduleSearchCategory = ScheduleSearchCategory.TEACHERS,
    val query: String = "",
  )

  private data class FilteredResults(
    val input: FilterInput = FilterInput(),
    val matches: List<DirectoryMatches> = emptyList(),
  )

  private val localState = MutableStateFlow(LocalSearchState(authRepository.currentAccount()))
  private val filteredResults = MutableStateFlow(FilteredResults())
  private val connections = networkStatus.connections
    .stateIn(viewModelScope, SharingStarted.Eagerly, networkStatus.current())

  internal val requests = DirectoryRequests(
    scope = viewModelScope,
    directoryRepository = directoryRepository,
    authRepository = authRepository,
    network = network,
    connections = connections,
    cacheClearState = cacheClearState,
    accountStorageContextProvider = accountStorageContextProvider,
    readLocal = readLocal,
    visible = { localState.value.visible },
    rows = { localState.value.directories[it].orEmpty() },
    loading = { catalog, active ->
      localState.update { state ->
        val loading = state.directoryLoading
        state.copy(
          directoryLoading = if (active) {
            loading + catalog
          } else {
            loading - catalog
          }
        )
      }
    },
    entries = { catalog, rows ->
      localState.update { it.copy(directories = it.directories + (catalog to rows)) }
    },
    errorMessage = { catalog, message ->
      localState.update { state ->
        val errors = state.directoryErrors
        val updated = if (message == null) {
          errors - catalog
        } else {
          errors + (catalog to message)
        }
        state.copy(directoryErrors = updated)
      }
    },
  )

  val uiState: StateFlow<SearchUiState> = combine(
    localState,
    filteredResults,
    authRepository.state,
    connections,
  ) { local, filtered, sessionState, connection ->
    val account = sessionState.account
    if (account == null || local.owner?.matchesScheduleAccount(account) != true) {
      SearchUiState(
        offline = !connection.online,
        authorization = sessionState.authorization,
      )
    } else {
      val expectedInput = local.filterInput()
      val catalogEmpty = local.directories[local.category.catalog].isNullOrEmpty()
      val resultsReady = catalogEmpty || filtered.input == expectedInput
      val results = when {
        catalogEmpty -> emptyList()
        filtered.input.owner != local.owner -> emptyList()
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
    reconcileAccount()
    if (localState.value.visible ||
      authRepository.currentAccount() == null ||
      cacheClearState.value.clearing
    ) {
      return
    }
    localState.update { it.copy(visible = true) }
    refreshVisibleDirectories(restored = false)
  }

  fun closeSearch() {
    localState.update { it.copy(visible = false) }
  }

  fun saveFilters(): List<String> {
    val current = localState.value
    if (!current.isCurrent()) {
      return emptyList()
    }
    return listOf(current.query, current.category.name)
  }

  fun restoreFilters(saved: List<String>) {
    reconcileAccount()
    if (saved.size != 2 || authRepository.currentAccount() == null) {
      return
    }
    // The retired ALL filter used the teachers directory.
    val name = if (saved[1] == "ALL") {
      ScheduleSearchCategory.TEACHERS.name
    } else {
      saved[1]
    }
    val category = ScheduleSearchCategory.entries.firstOrNull { it.name == name } ?: return
    localState.update { current -> current.copy(query = saved.first(), category = category) }
  }

  fun updateQuery(query: String) {
    localState.update { it.copy(query = query) }
  }

  fun updateCategory(category: ScheduleSearchCategory) {
    localState.update { it.copy(category = category) }
  }

  fun resetSearch() {
    localState.update { current ->
      current.copy(query = "", category = ScheduleSearchCategory.TEACHERS)
    }
  }

  fun retry(category: ScheduleSearchCategory) {
    if (localState.value.isCurrent()) {
      requests.loadDirectory(category.catalog, force = true)
    }
  }

  fun chooseResult(choice: Choice): Boolean {
    val current = localState.value
    if (!current.visible ||
      !current.isCurrent() ||
      cacheClearState.value.clearing
    ) {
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
    closeSearch()
    return true
  }

  fun refreshVisibleDirectories(restored: Boolean = true) {
    val current = localState.value
    if (!current.visible || !current.isCurrent()) {
      return
    }
    requests.loadDirectory(Catalog.TEACHERS, restored = restored)
    requests.loadDirectory(Catalog.GROUPS, restored = restored)
  }

  override fun onCleared() {
    requests.cancelIf { true }
    super.onCleared()
  }

  private fun buildInitialState(): SearchUiState {
    val sessionState = authRepository.state.value
    return SearchUiState(
      offline = !connections.value.online,
      authorization = sessionState.authorization,
    )
  }

  private fun LocalSearchState.isCurrent(): Boolean =
    owner?.matchesScheduleAccount(authRepository.currentAccount()) == true

  private fun LocalSearchState.filterInput() = FilterInput(owner, directories, category, query)

  private fun observeFilterInput() {
    viewModelScope.launch {
      localState
        .map { state -> state.filterInput() }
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
      var wasWaiting = authRepository.state.value.authorization.phase.waitsForUser
      authRepository.state.collect { session ->
        reconcileAccount()
        val waiting = session.authorization.phase.waitsForUser
        if (wasWaiting && !waiting && connections.value.online) {
          refreshVisibleDirectories()
        }
        wasWaiting = waiting
      }
    }
  }

  /** An action can arrive before the session collector observes a replacement. */
  private fun reconcileAccount() {
    requests.cancelIf {
      val account = authRepository.currentAccount()
      val owner = localState.value.owner
      when {
        owner == account -> false

        owner?.matchesScheduleAccount(account) == true -> {
          localState.update { it.copy(owner = account) }
          false
        }

        else -> {
          localState.value = LocalSearchState(account)
          filteredResults.value = FilteredResults()
          true
        }
      }
    }
  }

  private fun observeNetworkChanges() {
    viewModelScope.launch {
      var wasOnline = connections.value.online
      connections.collect { connection ->
        val reconnected = !wasOnline && connection.online
        wasOnline = connection.online
        if (reconnected) {
          refreshVisibleDirectories()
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
          refreshVisibleDirectories(restored = false)
        }
      }
    }
  }

  private fun clearLoadedDirectories() {
    requests.cancelIf {
      localState.update { state ->
        state.copy(
          directories = emptyMap(),
          directoryLoading = emptySet(),
          directoryErrors = emptyMap()
        )
      }
      filteredResults.value = FilteredResults()
      true
    }
  }
}
