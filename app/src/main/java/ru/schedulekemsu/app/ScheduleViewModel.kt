package ru.schedulekemsu.app

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.auth.LocalSessionRestorer
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.data.profile.ProfileRepository
import ru.schedulekemsu.app.data.schedule.ScheduleRepository as DomainScheduleRepository
import ru.schedulekemsu.app.data.settings.SettingsRepository
import ru.schedulekemsu.app.domain.calendar.DayScheduleResult
import ru.schedulekemsu.app.domain.calendar.ScheduleRangeResult
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.presentation.ProfileController
import ru.schedulekemsu.app.presentation.ScheduleSearchController
import ru.schedulekemsu.app.ui.design.AppThemeMode
import ru.schedulekemsu.app.ui.schedule.ScheduleSearchCategory
import ru.schedulekemsu.app.ui.state.ScheduleDayRequest
import ru.schedulekemsu.app.ui.state.ScheduleRefreshSlot
import ru.schedulekemsu.app.ui.state.ScheduleRefreshSlotKey
import ru.schedulekemsu.app.ui.state.ScheduleSection
import ru.schedulekemsu.app.ui.state.ScheduleVisit
import ru.schedulekemsu.app.ui.state.ScreenState
import ru.schedulekemsu.app.ui.state.scheduleHistoryForVisit
import ru.schedulekemsu.app.ui.state.toAppUiState
import ru.schedulekemsu.app.ui.state.toCacheSettingsUiState
import ru.schedulekemsu.app.ui.state.toProfileUiState
import ru.schedulekemsu.app.ui.state.toScheduleUiState
import ru.schedulekemsu.app.ui.state.toSearchUiState
import ru.schedulekemsu.app.ui.state.withClosedSchedule
import ru.schedulekemsu.app.ui.state.withDayResult
import ru.schedulekemsu.app.ui.state.withOpenedSchedule
import ru.schedulekemsu.app.ui.state.withOwnScheduleRestored
import ru.schedulekemsu.app.ui.state.withRefreshWarning
import ru.schedulekemsu.app.ui.state.withScheduleFailure

internal class ScheduleViewModel(
  private val repository: ScheduleRepository,
  private val authRepository: AuthRepository,
  private val scheduleRepository: DomainScheduleRepository,
  private val directoryRepository: DirectoryRepository,
  private val profileRepository: ProfileRepository,
  private val settingsRepository: SettingsRepository,
  private val localSessionRestorer: LocalSessionRestorer,
  private val network: NetworkCoordinator,
  private val networkStatus: NetworkStatusProvider,
  private val accountStorageContextProvider: () -> CoroutineContext = { EmptyCoroutineContext },
  private val diagnosticLog: (String) -> Unit = {},
  coroutineScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) : ViewModel(coroutineScope) {
  private val screen = MutableStateFlow(ScreenState())
  private val recoveryRequestChannel = Channel<Unit>(Channel.CONFLATED)
  val recoveryRequests: Flow<Unit> = recoveryRequestChannel.receiveAsFlow()
  private val composedState = combine(
    screen,
    authRepository.authorization,
    settingsRepository.theme,
  ) { current, authorization, theme ->
    current.copy(authorization = authorization, themeMode = theme)
  }.stateIn(viewModelScope, SharingStarted.Eagerly, screen.value)
  val appState = composedState.map(ScreenState::toAppUiState).distinctUntilChanged()
    .stateIn(viewModelScope, SharingStarted.Eagerly, screen.value.toAppUiState())
  val scheduleState = composedState.map(ScreenState::toScheduleUiState).distinctUntilChanged()
    .stateIn(viewModelScope, SharingStarted.Eagerly, screen.value.toScheduleUiState())
  val searchState = composedState.map(ScreenState::toSearchUiState).distinctUntilChanged()
    .stateIn(viewModelScope, SharingStarted.Eagerly, screen.value.toSearchUiState())
  val profileState = composedState.map(ScreenState::toProfileUiState).distinctUntilChanged()
    .stateIn(viewModelScope, SharingStarted.Eagerly, screen.value.toProfileUiState())
  val cacheSettingsState = composedState
    .map(ScreenState::toCacheSettingsUiState)
    .distinctUntilChanged()
    .stateIn(viewModelScope, SharingStarted.Eagerly, screen.value.toCacheSettingsUiState())
  val theme = settingsRepository.theme

  fun setTheme(mode: AppThemeMode) {
    viewModelScope.launch {
      try {
        settingsRepository.setTheme(mode)
        screen.update { it.copy(themeMessage = null) }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        screen.update { it.copy(themeMessage = "Не удалось сохранить тему. Попробуйте ещё раз.") }
      }
    }
  }

  private var lastHandledSessionGeneration: Long? = null
  private var interruptedScheduleRequest: (suspend () -> Unit)? = null
  private val operations = Mutex()
  private val loads = ScheduleOperations(screen)
  private val openRequests = loads.opening
  private val scheduleRefreshRequests = loads.refresh
  private val subgroupWrites = mutableMapOf<Int, Job>()
  private var nextVisitId = 0L
  private var warmedVisitId: Long? = null
  private var cacheCleanup: Job? = null
  private var cacheMeasurement: Job? = null
  private var participantLookup: Job? = null
  private var accountOperation: Job? = null
  private var logoutJob: Job? = null
  private var localApplication: Job? = null
  private var reconnectSyncJob: Job? = null
  private var startupSyncJob: Job? = null

  @Volatile
  private var screenStarted = false

  private val connections = networkStatus.connections
    .stateIn(viewModelScope, SharingStarted.Eagerly, networkStatus.current())

  private val scheduleSearch = ScheduleSearchController(
    screen = screen,
    scope = viewModelScope,
    repository = repository,
    network = network,
    accountContext = accountStorageContextProvider,
    online = { connections.value.online },
    directoryRepository = directoryRepository,
  )

  private val profileController = ProfileController(
    screen = screen,
    scope = viewModelScope,
    repository = repository,
    profileRepository = profileRepository,
    network = network,
    accountContext = accountStorageContextProvider,
    online = { connections.value.online },
    screenStarted = { screenStarted },
    onAccountChanged = { resetAccountLoadingOperations() },
  )

  private val networkTriggers = ScheduleNetworkTriggers(
    synchronizeSchedule = { synchronizeInBackground() },
    refreshProfile = { immediate -> profileController.refreshProfile(immediate = immediate) },
  )

  private val restoration = viewModelScope.launch { restoreStoredSession() }

  init {
    profileController.observeProfileStudies()
    viewModelScope.launch {
      restoration.join()
      var wasWaiting = authRepository.state.value.authorization.phase.waitsForUser
      authRepository.state.collect { sessionState ->
        val account = sessionState.account
        val waitsForUser = sessionState.authorization.phase.waitsForUser
        if (account != null && account.sessionGeneration != lastHandledSessionGeneration) {
          lastHandledSessionGeneration = account.sessionGeneration
          wasWaiting = waitsForUser
          if (!screen.value.logoutPending) {
            onSessionEstablished(account)
          }
          return@collect
        }
        if (account == null) {
          lastHandledSessionGeneration = null
          wasWaiting = waitsForUser
          return@collect
        }
        if (wasWaiting && !waitsForUser) {
          onSessionRecovered()
        }
        wasWaiting = waitsForUser
        if (!waitsForUser &&
          screen.value.section == ScheduleSection.PROFILE &&
          connections.value.online
        ) {
          profileController.refreshProfile(immediate = true)
        }
      }
    }
    viewModelScope.launch {
      restoration.join()
      var wasOnline = connections.value.online
      connections.collect { connection ->
        val reconnected = !wasOnline && connection.online
        wasOnline = connection.online
        screen.update {
          it.copy(
            offline = !connection.online,
            dayMessages = if (reconnected) emptyMap() else it.dayMessages,
            dayLoadFailures = if (reconnected) emptySet() else it.dayLoadFailures,
          )
        }
        if (!connection.online) {
          reconnectSyncJob?.cancel()
          reconnectSyncJob = null
        } else if (reconnected && screen.value.hasSession) {
          scheduleSearch.refreshVisibleDirectories()
          scheduleReconnectSync()
        }
      }
    }
  }

  private fun scheduleReconnectSync() {
    reconnectSyncJob?.cancel()
    reconnectSyncJob = viewModelScope.launch {
      loads.sync.activeJobs().forEach { job -> job.join() }
      coroutineContext.ensureActive()
      networkTriggers.onReconnect(
        online = connections.value.online,
        hasSession = screen.value.hasSession,
        section = screen.value.section,
      )
    }
  }

  override fun onCleared() {
    interruptedScheduleRequest = null
    reconnectSyncJob?.cancel()
    startupSyncJob?.cancel()
    loads.cancelAll()
    super.onCleared()
  }

  private suspend fun restoreStoredSession() {
    var message: String? = null
    var storageUnavailable = false
    var savedSubgroups = emptyMap<Int, Int>()
    var restoredSchedules = emptyList<TimeTable>()
    var restoredPeriod: AcademicPeriod? = null
    var observedWeeks = emptyMap<Int, ObservedAcademicWeek>()
    try {
      localSessionRestorer.restoreLocalData()?.let { restored ->
        if (screen.value.hasSession &&
          !screen.value.hasSameAccount(restored.session) &&
          !screen.value.resolvesStudent(restored.session)
        ) {
          resetAccountLoadingOperations()
        }
        savedSubgroups = restored.selectedSubgroups
        restoredSchedules = restored.schedules
        restoredPeriod = restored.academicPeriod
        observedWeeks = restored.observedWeeks
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (error: AuthStorageUnavailable) {
      message = error.message
      storageUnavailable = true
    } catch (error: AuthSessionLost) {
      message = error.message
    } catch (_: Exception) {
      message = "Не удалось восстановить сохранённые данные."
    }
    val account = authRepository.session
    lastHandledSessionGeneration = authRepository.currentAccount()?.sessionGeneration
    if (account == null && screen.value.hasSession) {
      resetAccountLoadingOperations()
    }
    val cachedProfile = profileRepository.cachedProfile()
    screen.update {
      it.withAccount(account).copy(
        ready = true,
        hasSession = account != null,
        offline = !connections.value.online,
        authStorageUnavailable = storageUnavailable,
        message = message,
        academicPeriod = restoredPeriod,
        savedSubgroups = savedSubgroups,
        observedWeeks = observedWeeks,
        profile = cachedProfile,
      )
        .withSavedSchedules(restoredSchedules)
        .let { restored ->
          restored.copy(
            preparingSchedule = restored.hasSession && restored.personalSchedules.isEmpty(),
          )
        }
    }
  }

  fun retrySessionRestore() {
    if (!screen.value.ready || screen.value.cacheClearing || screen.value.busy ||
      screen.value.logoutPending
    ) {
      return
    }
    screen.update { it.copy(busy = true, message = null) }
    accountOperation = viewModelScope.launch {
      try {
        operations.withLock {
          restoreStoredSession()
          synchronizeInBackground()
          profileController.refreshProfile()
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } finally {
        screen.update { if (it.logoutPending) it else it.copy(busy = false) }
      }
    }
  }

  fun showRecoveryNotice(warning: String) {
    screen.update { current ->
      if (!current.hasSession || current.logoutPending || current.section != ScheduleSection.OWN) {
        current
      } else {
        current.copy(message = warning)
      }
    }
  }

  fun selectDay(day: Int) {
    screen.update { current -> current.withSelectedDay(day) }
  }

  fun daySchedule(day: Int = scheduleState.value.selectedDay): DayScheduleResult {
    val current = scheduleState.value
    return scheduleRepository.queryDay(current.visibleSchedule, day, current.academicCalendar)
  }

  fun weekSchedule(day: Int = scheduleState.value.selectedDay): ScheduleRangeResult {
    val current = scheduleState.value
    return scheduleRepository.queryWeek(current.visibleSchedule, day, current.academicCalendar)
  }

  fun onScreenStarted() {
    if (screenStarted) {
      return
    }
    screenStarted = true
    if (!restoration.isCompleted) {
      if (startupSyncJob?.isActive != true) {
        startupSyncJob = viewModelScope.launch {
          restoration.join()
          if (!screenStarted) {
            return@launch
          }
          profileController.applySavedProfile()
          applySavedSchedules()
          applyLocalSchedules()
          networkTriggers.onScreenStarted()
        }
      }
      return
    }
    profileController.applySavedProfile()
    applySavedSchedules()
    applyLocalSchedules()
    networkTriggers.onScreenStarted()
  }

  fun onScreenStopped() {
    screenStarted = false
    startupSyncJob?.cancel()
    startupSyncJob = null
    localApplication?.cancel()
    profileController.applySavedProfile()
    applySavedSchedules()
    networkTriggers.onScreenStopped()
  }

  private fun applyLocalSchedules() {
    if (!screen.value.ready || screen.value.cacheClearing || screen.value.logoutPending) {
      return
    }
    localApplication?.cancel()
    val account = authRepository.session ?: return
    val origin = screen.value
    localApplication = viewModelScope.launch(accountStorageContextProvider()) {
      try {
        val synced = scheduleRepository.syncLocalSchedules(
          choices = {
            val current = screen.value
            val cached = scheduleRepository.localCache.value.schedules
            val allChoices = cached.map { it.choice } +
              current.saved.map { it.choice } +
              current.scheduleHistory.mapNotNull { it.choice ?: it.table?.choice } +
              listOfNotNull(current.refreshableSchedule)
            allChoices.distinctBy { it.key }
          },
          canPublish = {
            val currentAccount = authRepository.session
            currentAccount?.login == account.login &&
              currentAccount.role == account.role &&
              currentAccount.teacherName == account.teacherName &&
              !screen.value.logoutPending &&
              !screen.value.cacheClearing
          },
        ) ?: return@launch
        coroutineContext.ensureActive()
        val latest = screen.value
        if (synced.schedules.isNotEmpty() || synced.academicPeriod != null ||
          synced.observedWeeks.isNotEmpty()
        ) {
          val sameView = latest.scheduleVisit == origin.scheduleVisit &&
            latest.refreshableSchedule?.key == origin.refreshableSchedule?.key
          if (!screenStarted || sameView) {
            applySavedSchedules()
          }
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        // Retain the displayed versions when local storage is unavailable.
      }
    }
  }

  private fun applySavedSchedules() {
    if (!screen.value.ready || screen.value.cacheClearing || screen.value.logoutPending) {
      return
    }
    val account = authRepository.session
    if (!screen.value.hasSameAccount(account)) {
      if (screen.value.hasSession && !screen.value.resolvesStudent(account)) {
        resetAccountLoadingOperations()
      }
      screen.update { it.withAccount(account) }
    }
    val activeKeys = scheduleRefreshRequests.keys().map { it.scheduleKey }.toSet()
    val cache = scheduleRepository.localCache.value
    screen.update {
      val displayed = listOfNotNull(it.schedule) + it.saved
      val available = cache.schedules.mapNotNull { table ->
        if (table.choice.key in activeKeys) {
          displayed.firstOrNull { old -> old.choice.key == table.choice.key }
        } else {
          table
        }
      }
      val updatingVisible = it.refreshableSchedule?.key in activeKeys
      it.withAccount(account).withSavedSchedules(available).copy(
        academicPeriod = if (updatingVisible) it.academicPeriod else cache.academicPeriod,
        observedWeeks = if (updatingVisible) it.observedWeeks else cache.observedWeeks,
      )
    }
  }

  private fun resetAccountLoadingOperations() {
    scheduleSearch.cancelDirectories()
    interruptedScheduleRequest = null
    warmedVisitId = null
    reconnectSyncJob?.cancel()
    reconnectSyncJob = null
    startupSyncJob?.cancel()
    startupSyncJob = null
    loads.cancelAll()
    val previousWrites = subgroupWrites.values.toList()
    subgroupWrites.clear()
    previousWrites.forEach { it.cancel() }
    scheduleRepository.clearMemoryCache()
    localApplication?.cancel()
    participantLookup?.cancel()
  }

  private fun hasActiveScheduleRefresh(key: Pair<ScheduleKind, Int>): Boolean =
    scheduleRefreshRequests.containsAny { it.scheduleKey == key }

  private fun cancelScheduleLoadingOperations() {
    interruptedScheduleRequest = null
    warmedVisitId = null
    loads.cancelVisible()
  }

  private fun isCurrentPersonalSync(token: Any): Boolean =
    loads.sync.isOwner(Unit, token) && !screen.value.logoutPending && !screen.value.cacheClearing

  private fun synchronizeInBackground(userRequested: Boolean = false) {
    if (!restoration.isCompleted) {
      viewModelScope.launch {
        restoration.join()
        if (screenStarted) {
          synchronizeInBackground(userRequested)
        }
      }
      return
    }
    val account = authRepository.session ?: return
    val current = screen.value
    if (!current.hasSession ||
      !current.hasSameAccount(account) ||
      authRepository.authorization.value.phase.waitsForUser ||
      current.cacheClearing ||
      current.logoutPending ||
      loads.sync.contains(Unit)
    ) {
      return
    }
    val priority = if (userRequested) NetworkPriority.INTERACTIVE else NetworkPriority.SYNC
    val syncToken = Any()
    val job = viewModelScope.launch(
      NetworkWork(priority, NetworkOperation.PERSONAL_SCHEDULE) + accountStorageContextProvider(),
      start = CoroutineStart.LAZY,
    ) {
      runPersonalSynchronization(
        account = account,
        current = current,
        syncToken = syncToken,
        userRequested = userRequested,
      )
    }
    loads.startSync(syncToken, job)
  }

  private class PersonalSyncContext(
    val account: Session,
    val syncToken: Any,
    val userRequested: Boolean,
    val personalKey: Pair<ScheduleKind, Int>?,
    val stillCurrent: () -> Boolean,
    val syncAccount: () -> Session,
  ) {
    val received = mutableSetOf<Pair<ScheduleKind, Int>>()
    val unavailable = mutableSetOf<Pair<ScheduleKind, Int>>()
  }

  private class ScheduleRefreshContext(
    val choice: Choice,
    val selectedDay: Int,
    val target: ScheduleDayRequest,
    val slot: ScheduleRefreshSlot,
    val missingDay: ScheduleDayRequest?,
    val userRequested: Boolean,
    val knownPersonal: Boolean,
    val account: Session,
    val failedOperation: FailedOperation,
    val isCurrent: () -> Boolean,
  )

  private suspend fun runPersonalSynchronization(
    account: Session,
    current: ScreenState,
    syncToken: Any,
    userRequested: Boolean,
  ) {
    val initialCache = scheduleRepository.localCache.value.schedules
    if (!canRunPersonalSync(account, syncToken, userRequested, initialCache)) {
      return
    }
    val personalKey = current.schedule?.takeIf { it.snapshot.personal }?.choice?.key
      ?: current.personalSchedules.firstOrNull()?.choice?.key
    val context = PersonalSyncContext(
      account = account,
      syncToken = syncToken,
      userRequested = userRequested,
      personalKey = personalKey,
      stillCurrent = {
        isCurrentPersonalSync(syncToken) && account.matchesScheduleAccount(authRepository.session)
      },
      syncAccount = {
        authRepository.session?.takeIf { account.matchesScheduleAccount(it) } ?: account
      },
    )
    var completed = false
    var recoveryRequired = false
    try {
      val result = executePersonalSync(context)
      context.received += result.received
      context.unavailable += result.unavailable
      completed = result.completed
      publishPersonalSyncCompletion(context)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (error: Exception) {
      kotlinx.coroutines.currentCoroutineContext().ensureActive()
      recoveryRequired = handlePersonalSyncFailure(context, error)
    } finally {
      updatePartialSyncFlag(context, completed)
    }
    finalizePersonalSync(context, recoveryRequired)
  }

  private fun canRunPersonalSync(
    account: Session,
    syncToken: Any,
    userRequested: Boolean,
    initialCache: List<TimeTable>,
  ): Boolean = isCurrentPersonalSync(syncToken) &&
    account.matchesScheduleAccount(authRepository.session) &&
    !authRepository.authorization.value.phase.waitsForUser &&
    connections.value.online &&
    (userRequested || scheduleRepository.shouldRefreshPersonalSchedule(initialCache))

  private suspend fun executePersonalSync(context: PersonalSyncContext): ScheduleSynchronization =
    awaitScheduleResult(if (context.userRequested) 60_000L else 180_000L) {
      scheduleRepository.synchronizeSchedules(
        cached = scheduleRepository.localCache.value.schedules,
        stillCurrent = context.stillCurrent,
        persist = { fresh, isCurrent ->
          persistSchedules(fresh) {
            isCurrent() && fresh.all { table -> loads.syncCanPublish(table.choice.key) }
          }
        },
        onUnavailable = { choice, error ->
          context.unavailable += choice.key
          if (context.userRequested) {
            throw error
          }
          val hasCached = scheduleRepository.localCache.value.scheduleFor(choice.key) != null
          val failure = error.failureFor(
            FailedOperation.PERSONAL,
            hasCached,
            authRepository.authorization.value.phase,
          ).record()
          if (context.stillCurrent()) {
            markRefreshFailed(choice.key, context.syncAccount(), failure.message)
            initialScheduleFailed(failure.message, context.syncAccount())
          }
        },
        onSemester = { choice ->
          publishSemesterCoverage(choice, context.syncToken, context.syncAccount())
        },
        onTable = { table -> onPersonalTableReceived(context, table) },
      )
    }

  private suspend fun onPersonalTableReceived(context: PersonalSyncContext, table: TimeTable) {
    if (!context.stillCurrent() || !loads.syncCanPublish(table.choice.key)) {
      return
    }
    context.received += table.choice.key
    val owner = context.syncAccount()
    screen.update {
      if (!it.hasSameAccount(owner) && !it.resolvesStudent(owner)) {
        it
      } else {
        it.withAccount(owner).withRefreshWarning(table.choice.key, null)
      }
    }
    refreshCalendarIntoState(
      apply = false,
      account = context.syncAccount(),
      current = context.stillCurrent,
    )
    val cache = scheduleRepository.localCache.value
    screen.update {
      if (it.logoutPending ||
        it.cacheClearing ||
        !context.stillCurrent() ||
        !it.hasSameAccount(context.syncAccount())
      ) {
        return@update it
      }
      val status = it.copy(preparingSchedule = false, personalScheduleError = null)
      if (screenStarted && it.visibleSchedule != null) {
        status
      } else {
        status.afterSynchronization(cache.schedules, screenStarted, context.syncAccount())
          .copy(academicPeriod = cache.academicPeriod, observedWeeks = cache.observedWeeks)
      }
    }
  }

  private fun publishPersonalSyncCompletion(context: PersonalSyncContext) {
    val finalCache = scheduleRepository.localCache.value
    screen.update {
      if (!context.stillCurrent() || !it.hasSameAccount(context.syncAccount())) {
        it
      } else if (it.preparingSchedule && context.unavailable.isEmpty()) {
        it.copy(personalScheduleError = "ЭИОС пока не вернула личное расписание.")
      } else {
        it.afterSynchronization(finalCache.schedules, screenStarted, context.syncAccount())
      }
    }
  }

  private fun handlePersonalSyncFailure(context: PersonalSyncContext, error: Exception): Boolean {
    if (!context.stillCurrent()) {
      return false
    }
    val key = if (context.userRequested) {
      context.unavailable.lastOrNull() ?: context.personalKey
    } else {
      context.personalKey
    }
    val hasCached = key != null && scheduleRepository.localCache.value.scheduleFor(key) != null
    val failure = error.failureFor(
      FailedOperation.PERSONAL,
      hasCached,
      authRepository.authorization.value.phase,
    ).record()
    if (failure.recovery != null) {
      return true
    }
    if (key != null &&
      key !in context.received &&
      (context.userRequested || key !in context.unavailable)
    ) {
      markRefreshFailed(key, context.syncAccount(), failure.message)
    }
    initialScheduleFailed(failure.message, context.syncAccount())
    return false
  }

  private fun updatePartialSyncFlag(context: PersonalSyncContext, completed: Boolean) {
    screen.update {
      if (it.logoutPending ||
        !context.stillCurrent() ||
        !it.hasSameAccount(context.syncAccount())
      ) {
        it
      } else {
        it.copy(
          partialScheduleUpdate = context.received.isNotEmpty() &&
            (context.unavailable.isNotEmpty() || !completed),
        )
      }
    }
  }

  private suspend fun finalizePersonalSync(
    context: PersonalSyncContext,
    recoveryRequired: Boolean,
  ) {
    if (context.stillCurrent()) {
      refreshPrivateCache(context.syncAccount())
      if (!context.stillCurrent()) {
        return
      }
      refreshCalendarIntoState(
        apply = !screenStarted,
        account = context.syncAccount(),
        current = context.stillCurrent,
      )
      if (context.stillCurrent() && !screenStarted) {
        applySavedSchedules()
      }
    }
    if (!context.stillCurrent()) {
      return
    }
    if (context.userRequested &&
      recoveryRequired &&
      restoreSessionForRefresh { synchronizeInBackground(userRequested = true) }
    ) {
      return
    }
    networkTriggers.onScheduleSynchronized()
  }

  private fun publishSemesterCoverage(
    choice: Choice,
    token: Any? = null,
    account: Session? = null,
    visit: ScheduleVisit? = null,
  ) {
    if (token != null && (!isCurrentPersonalSync(token) || !loads.syncCanPublish(choice.key))) {
      return
    }
    val downloaded = scheduleRepository.localCache.value.scheduleFor(choice.key) ?: return
    val active = hasActiveScheduleRefresh(choice.key)
    screen.update {
      if (it.logoutPending ||
        it.cacheClearing ||
        (account != null && !it.hasSameAccount(account)) ||
        (visit != null && it.scheduleVisit?.id != visit.id) ||
        active
      ) {
        return@update it
      }
      val shown = it.schedule
      val updated = when {
        shown == null || shown.choice.key != choice.key -> shown

        shown.snapshot.periodKey == downloaded.snapshot.periodKey ->
          shown.withMissingWeeksFrom(downloaded)

        it.openedSchedule?.key == choice.key -> downloaded

        else -> shown
      }
      it.copy(
        schedule = updated,
        saved = (listOf(downloaded) + it.saved).distinctBy { table -> table.choice.key },
      )
    }
  }

  private suspend fun refreshCalendarIntoState(
    apply: Boolean,
    account: Session? = null,
    current: () -> Boolean = { true },
  ) {
    val currentAccount = account ?: authRepository.session ?: return
    try {
      val calendar = scheduleRepository.refreshLocalCalendar(
        stillCurrent = {
          val latest = authRepository.session
          current() &&
            latest?.login == currentAccount.login &&
            latest.role == currentAccount.role &&
            latest.teacherName == currentAccount.teacherName &&
            !screen.value.logoutPending &&
            !screen.value.cacheClearing
        },
      ) ?: return
      screen.update {
        if (!it.hasSession ||
          it.logoutPending ||
          it.cacheClearing ||
          !it.hasSameAccount(currentAccount) ||
          !currentAccount.matchesScheduleAccount(authRepository.session)
        ) {
          it
        } else if (apply && (!screenStarted || it.visibleSchedule == null)) {
          it.copy(academicPeriod = calendar.period, observedWeeks = calendar.observedWeeks)
        } else {
          it
        }
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: Exception) {
      // Keep the last known calendar if local storage is unavailable.
    }
  }

  private fun markRefreshFailed(key: Pair<ScheduleKind, Int>, account: Session, warning: String) {
    screen.update {
      if (!loads.syncCanPublish(key) ||
        it.logoutPending ||
        !it.hasSameAccount(account) ||
        !account.matchesScheduleAccount(authRepository.session)
      ) {
        it
      } else {
        it.withRefreshWarning(key, warning)
      }
    }
  }

  private suspend fun refreshPrivateCache(account: Session? = null) {
    val session = account ?: authRepository.session ?: return
    try {
      scheduleRepository.refreshLocalPersonalCache(
        login = session.login,
        canPublish = {
          !screen.value.logoutPending &&
            !screen.value.cacheClearing &&
            screen.value.hasSameAccount(session) &&
            session.matchesScheduleAccount(authRepository.session) &&
            authRepository.session?.login == session.login
        },
      )
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: Exception) {
      // Keep the data already available in memory.
    }
  }

  private suspend fun persistSchedules(
    fresh: List<TimeTable>,
    stillCurrent: () -> Boolean = { true },
  ): List<TimeTable> = scheduleRepository.persistSchedules(
    fresh = fresh,
    stillCurrent = stillCurrent,
    canWrite = { !screen.value.logoutPending && !screen.value.cacheClearing },
  )

  private fun initialScheduleFailed(message: String?, account: Session? = null) {
    screen.update {
      val needsInitialError = it.preparingSchedule ||
        (it.personalSchedules.isEmpty() && it.refreshableSchedule == null)
      val matchesAccount = account == null ||
        (it.hasSameAccount(account) && account.matchesScheduleAccount(authRepository.session))
      if (needsInitialError && matchesAccount) {
        it.copy(personalScheduleError = message ?: "Не удалось загрузить личное расписание.")
      } else {
        it
      }
    }
  }

  fun retryInitialSchedule() {
    val current = screen.value
    if (!canRefreshSchedule(current) ||
      current.refreshableSchedule != null ||
      current.personalSyncActive
    ) {
      return
    }
    if (!restoreSessionForRefresh { synchronizeInBackground(userRequested = true) }) {
      synchronizeInBackground(userRequested = true)
    }
  }

  private fun canRefreshSchedule(state: ScreenState): Boolean =
    state.hasSession && state.section == ScheduleSection.OWN && !state.scheduleSearchVisible &&
      !state.busy && !state.cacheClearing && !state.logoutPending && connections.value.online

  private fun restoreSessionForRefresh(resume: suspend () -> Unit): Boolean {
    val auth = authRepository.authorization.value
    if (!auth.phase.waitsForUser) {
      return false
    }
    val current = screen.value
    if (!canRefreshSchedule(current)) {
      return true
    }
    val owner = authRepository.session ?: return true
    interruptedScheduleRequest = {
      val latest = screen.value
      if (owner.matchesScheduleAccount(authRepository.session) &&
        latest.section == current.section &&
        latest.scheduleVisit?.id == current.scheduleVisit?.id &&
        latest.refreshableSchedule?.key == current.refreshableSchedule?.key
      ) {
        resume()
      }
    }
    recoveryRequestChannel.trySend(Unit)
    return true
  }

  private suspend fun onSessionRecovered() {
    val session = authRepository.session ?: return
    if (screen.value.logoutPending) {
      return
    }
    if (!screen.value.hasSameAccount(session)) {
      if (!screen.value.resolvesStudent(session)) {
        resetAccountLoadingOperations()
      }
      screen.update { it.withAccount(session) }
    }
    screen.update { it.copy(message = null).withAccount(session) }
    if (connections.value.online) {
      scheduleSearch.refreshVisibleDirectories()
    }
    val resume = interruptedScheduleRequest
    interruptedScheduleRequest = null
    if (resume != null) {
      resume()
    } else {
      synchronizeInBackground()
      profileController.refreshProfile()
    }
  }

  private suspend fun onSessionEstablished(account: AccountIdentity) {
    resetAccountLoadingOperations()
    profileRepository.clearMemoryCache()
    val savedSubgroups = try {
      settingsRepository.selectedSubgroups()
    } catch (_: AuthStorageUnavailable) {
      emptyMap()
    }
    val currentSession = authRepository.session ?: return
    if (authRepository.currentAccount()?.sessionGeneration != account.sessionGeneration ||
      screen.value.logoutPending
    ) {
      return
    }
    val cachedSchedules = scheduleRepository.localCache.value.schedules
    screen.update {
      it.copy(
        hasSession = true,
        preparingSchedule = true,
        authStorageUnavailable = false,
        section = ScheduleSection.OWN,
        message = null,
        profile = null,
        profileStudies = null,
        profileStudiesLoading = false,
        profileLoading = false,
        profileCacheReading = false,
        pendingProfileParts = emptySet(),
        profileMessage = null,
        profileRetryable = false,
        savedSubgroups = savedSubgroups,
      )
        .withAccount(currentSession)
        .withSavedSchedules(cachedSchedules)
    }
    networkTriggers.onLogin()
  }

  fun logout() {
    val current = screen.value
    if (logoutJob?.isActive == true || (!current.hasSession && !current.logoutPending)) {
      return
    }
    val foreground = accountOperation
    val loadingJobs = loads.cancelAll()
    warmedVisitId = null
    reconnectSyncJob?.cancel()
    reconnectSyncJob = null
    startupSyncJob?.cancel()
    startupSyncJob = null
    val pendingSubgroups = subgroupWrites.values.toList()
    val requests = loadingJobs +
      scheduleSearch.cancelDirectories() +
      profileController.activeRequests() +
      listOfNotNull(cacheCleanup, cacheMeasurement)
    participantLookup?.cancel()
    localApplication?.cancel()
    screen.update {
      ScreenState(
        ready = true,
        busy = true,
        logoutPending = true,
        offline = !connections.value.online,
      )
    }
    foreground?.cancel()
    requests.forEach { it.cancel() }
    interruptedScheduleRequest = null
    scheduleRepository.clearMemoryCache()
    profileRepository.clearMemoryCache()
    logoutJob = viewModelScope.launch {
      try {
        foreground?.join()
        requests.forEach { it.join() }
        pendingSubgroups.forEach { it.join() }
        operations.withLock { authRepository.logout() }
        scheduleRepository.clearMemoryCache()
        screen.update {
          ScreenState(ready = true, offline = !connections.value.online)
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        screen.update {
          ScreenState(
            ready = true,
            logoutPending = true,
            offline = !connections.value.online,
            message = "Не удалось удалить данные аккаунта. Повторите выход.",
          )
        }
      }
    }
  }

    fun retryProfile() = profileController.retryProfile()

    fun selectSection(section: ScheduleSection) {
        val current = screen.value
        if (!current.hasSession || current.logoutPending) return
        if (current.section == section) {
            if (section == ScheduleSection.OWN && !current.showScheduleSearch) closeSchedule()
            return
        }
        updateSection(section)
    }

    fun syncSectionFromNavigation(section: ScheduleSection) {
        val current = screen.value
        if (!current.hasSession || current.logoutPending || current.section == section) return
        updateSection(section)
    }

    private fun updateSection(section: ScheduleSection) {
        if (section != ScheduleSection.OWN) cancelScheduleLoadingOperations()
        screen.update { it.withNavigationSection(section) }
        if (section == ScheduleSection.PROFILE) profileController.refreshProfile(immediate = true)
    }

    fun loadCacheUsage() {
        if (screen.value.cacheClearing || cacheMeasurement?.isActive == true || screen.value.logoutPending) return
        val account = repository.session ?: return
    cacheMeasurement = viewModelScope.launch(accountStorageContextProvider()) {
            screen.update { it.copy(cacheUsageLoading = true) }
            try {
        val usage = settingsRepository.cacheUsage(account.login)
        if (!screen.value.logoutPending && repository.session?.login == account.login) {
          screen.update { it.copy(cacheUsage = usage) }
        }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!screen.value.logoutPending) screen.update { it.copy(cacheMessage = "Не удалось определить размер кеша.") }
            } finally {
                screen.update { it.copy(cacheUsageLoading = false) }
            }
        }
    }

    fun clearCache() {
        val current = screen.value
        val account = repository.session ?: return
        if (!current.hasSession || current.busy || current.logoutPending || current.cacheClearing) return
        screen.update { it.copy(cacheClearing = true, busy = true, cacheMessage = null) }
        val pendingSubgroups = subgroupWrites.values.toList()
        val loadingJobs = loads.cancelAll()
        warmedVisitId = null
        val producers = (loadingJobs +
            scheduleSearch.cancelDirectories() + listOfNotNull(accountOperation, localApplication,
                participantLookup) + profileController.activeRequests() + listOfNotNull(cacheMeasurement)).distinct()
        producers.forEach { it.cancel() }
    cacheCleanup = viewModelScope.launch(accountStorageContextProvider()) {
            var message = "Кеш очищен. Личное расписание будет получено обычным обновлением."
            try {
                producers.forEach { it.join() }
                pendingSubgroups.forEach { it.join() }
                // Foreground cancellation may have reset busy; cacheClearing remains the authoritative guard.
                screen.update { if (it.logoutPending) it else it.copy(busy = true) }
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
          operations.withLock {
            scheduleRepository.withStorageLock {
              try {
                settingsRepository.clearCachedData(account.login)
              } finally {
                scheduleRepository.clearMemoryCache()
                interruptedScheduleRequest = null
                if (!screen.value.logoutPending) {
                  screen.update {
                    it.copy(
                      saved = emptyList(),
                      schedule = null,
                      openedSchedule = null,
                      scheduleHistory = emptyList(),
                      scheduleVisit = null,
                      directories = emptyMap(),
                      directoryLoading = emptySet(),
                      directoryErrors = emptyMap(),
                      academicPeriod = null,
                      observedWeeks = emptyMap(),
                      profile = null,
                      profileStudies = null,
                      profileStudiesLoading = false,
                      profileLoading = false,
                      profileCacheReading = false,
                      pendingProfileParts = emptySet(),
                      profileMessage = null,
                      profileRetryable = false,
                      refreshMessages = emptyMap(),
                      dayMessages = emptyMap(),
                      refreshErrors = emptySet(),
                      manualRefreshes = emptyMap(),
                      openingSchedules = emptySet(),
                      dayLoadFailures = emptySet(),
                      dayLoads = emptyMap(),
                      partialScheduleUpdate = false,
                      personalSyncActive = false,
                      personalSyncOwner = null,
                      cacheUsage = null,
                    )
                  }
                }
              }
            }
          }
        }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message = "Кеш очищен не полностью. Попробуйте ещё раз."
            } finally {
                if (!screen.value.logoutPending) {
                    screen.update { it.copy(cacheClearing = false, busy = false, cacheMessage = message) }
                    loadCacheUsage()
                    if (repository.session?.login == account.login) {
                        synchronizeInBackground()
                        profileController.refreshProfile()
                        if (screen.value.scheduleSearchVisible) scheduleSearch.openScheduleSearch()
                    }
                }
            }
        }
    }

    fun openScheduleSearch() {
        scheduleSearch.openScheduleSearch()
    }

    fun closeScheduleSearch() {
        scheduleSearch.closeScheduleSearch()
    }

    fun updateScheduleSearchQuery(query: String) {
        scheduleSearch.updateScheduleSearchQuery(query)
    }

    fun updateScheduleSearchCategory(category: ScheduleSearchCategory) {
        scheduleSearch.updateScheduleSearchCategory(category)
    }

    fun resetScheduleSearch() {
        scheduleSearch.resetScheduleSearch()
    }

    fun retryDirectories(category: ScheduleSearchCategory) {
        scheduleSearch.retryDirectories(category)
    }

  fun closeSchedule() {
    if (screen.value.openedSchedule == null) {
      return
    }
    cancelScheduleLoadingOperations()
    val cachedSchedules = scheduleRepository.localCache.value.schedules
    screen.update { it.withClosedSchedule(cachedSchedules) }
  }

  fun returnToOwnSchedule() {
    cancelScheduleLoadingOperations()
    val cachedSchedules = scheduleRepository.localCache.value.schedules
    screen.update { it.withOwnScheduleRestored(cachedSchedules) }
  }

  fun updateScheduleVisitDay(visitId: Long, day: Int) {
    screen.update { it.withScheduleVisitDay(visitId, day) }
  }

  fun chooseSearchResult(choice: Choice, day: Int) {
    val current = screen.value
    if (!current.showScheduleSearch) {
      return
    }
    val catalog = when (choice.kind) {
      ScheduleKind.TEACHER -> Catalog.TEACHERS
      ScheduleKind.GROUP -> Catalog.GROUPS
      else -> return
    }
    if (current.directories[catalog]?.any { it.choice.key == choice.key } == true) {
      navigateToSchedule(choice, day)
    }
  }

  fun saveProfileSubgroup(groupId: Int, subgroupId: Int?) {
    val current = screen.value
    val account = authRepository.session ?: return
    if (current.cacheClearing ||
      current.accountType != AccountType.STUDENT ||
      account.role != AccountType.STUDENT ||
      !current.hasSession ||
      current.logoutPending ||
      groupId in subgroupWrites
    ) {
      return
    }
    val group = current.personalSchedules.singleOrNull { it.choice.id == groupId } ?: return
    if (subgroupId != null && subgroupId !in group.subgroupNamesById) {
      return
    }
    val job = viewModelScope.launch(accountStorageContextProvider(), start = CoroutineStart.LAZY) {
      screen.update {
        it.copy(subgroupWrites = it.subgroupWrites + groupId, subgroupMessage = null)
      }
      try {
        scheduleRepository.withStorageLock {
          if (!account.matchesScheduleAccount(authRepository.session)) {
            return@withStorageLock
          }
          val savedSubgroups = settingsRepository.saveSelectedSubgroup(groupId, subgroupId)
          screen.update {
            if (it.logoutPending ||
              !it.hasSameAccount(account) ||
              !account.matchesScheduleAccount(authRepository.session)
            ) {
              it
            } else {
              it.copy(
                savedSubgroups = savedSubgroups,
                subgroupMessage = "Выбор подгруппы сохранён.",
              )
            }
          }
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        screen.update {
          if (it.logoutPending || !it.hasSameAccount(account)) {
            it
          } else {
            it.copy(subgroupMessage = "Не удалось сохранить подгруппу. Попробуйте ещё раз.")
          }
        }
      } finally {
        if (subgroupWrites[groupId] === coroutineContext[Job]) {
          subgroupWrites.remove(groupId)
          screen.update { it.copy(subgroupWrites = it.subgroupWrites - groupId) }
        }
      }
    }
    subgroupWrites[groupId] = job
    job.start()
  }

  fun openLessonParticipant(source: Choice, name: String, day: Int, kind: ScheduleKind) {
    val origin = screen.value
    if (origin.visibleSchedule?.choice?.key != source.key ||
      origin.logoutPending ||
      kind == ScheduleKind.ROOM ||
      kind == source.kind
    ) {
      return
    }
    val account = authRepository.session ?: return
    participantLookup?.cancel()
    participantLookup = viewModelScope.launch {
      val choices = try {
        scheduleSearch.lookupParticipant(kind) {
          val cached = scheduleRepository.localCache.value.schedules
          directoryRepository.relatedSchedules(name, kind, origin.saved + cached)
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        emptyList()
      }
      val current = screen.value
      coroutineContext.ensureActive()
      if (!account.matchesScheduleAccount(authRepository.session) ||
        !current.hasSameAccount(account) ||
        current.logoutPending ||
        current.scheduleSearchVisible ||
        current.section != origin.section ||
        current.scheduleVisit != origin.scheduleVisit ||
        current.visibleSchedule?.choice?.key != source.key
      ) {
        return@launch
      }
      val target = choices.singleOrNull()
      if (target != null) {
        navigateToSchedule(target, day)
      } else {
        screen.update {
          it.copy(message = "Не удалось однозначно определить расписание для «$name».")
        }
      }
    }
  }

  private fun navigateToSchedule(choice: Choice, day: Int? = null) {
    val current = screen.value
    if (!current.hasSession || current.cacheClearing || current.logoutPending) {
      return
    }
    cancelScheduleLoadingOperations()
    val history = current.scheduleHistoryForVisit(day)
    val visit = ScheduleVisit(++nextVisitId, day ?: kemerovoDay())
    val cached = scheduleRepository.localCache.value.schedules
    val snapshot = (current.saved + cached).firstOrNull { it.choice.key == choice.key }
    screen.update { it.withOpenedSchedule(choice, snapshot, visit, history) }
    readOpenedSchedule(choice)
  }

  fun ensureScheduleDay(choice: Choice, selectedDay: Int, retry: Boolean = false) {
    val current = screen.value
    val key = choice.key
    if (!current.hasSession ||
      current.section != ScheduleSection.OWN ||
      current.scheduleSearchVisible ||
      current.cacheClearing ||
      current.logoutPending ||
      current.refreshableSchedule?.key != key ||
      !current.hasSameAccount(authRepository.session)
    ) {
      return
    }
    val target = ScheduleDayRequest(key, mondayOf(selectedDay))
    if (scheduleRepository.isDayCovered(
        current.visibleSchedule,
        selectedDay,
        current.academicCalendar,
      )
    ) {
      if (current.openedSchedule?.key == key) {
        warmOpenedSemester(choice, selectedDay)
      }
      return
    }
    if (key in current.openingSchedules ||
      current.dayLoads[key] == target ||
      current.manualRefreshes[key] == target
    ) {
      return
    }
    val cachedCache = scheduleRepository.localCache.value
    val cached = cachedCache.scheduleFor(key)
    if (scheduleRepository.isDayCovered(cached, selectedDay, cachedCache.calendar)) {
      screen.update {
        it.copy(
          schedule = cached,
          academicPeriod = cachedCache.academicPeriod,
          observedWeeks = cachedCache.observedWeeks,
        )
      }
      return
    }
    if (!connections.value.online ||
      authRepository.authorization.value.phase.waitsForUser ||
      (!retry && target in current.dayLoadFailures)
    ) {
      return
    }
    requestScheduleRefresh(choice, selectedDay, missingDay = target, userRequested = retry)
  }

  fun refreshVisibleSchedule(selectedDay: Int, missingDay: Boolean) {
    val current = screen.value
    if (!canRefreshSchedule(current)) {
      return
    }
    val choice = current.refreshableSchedule ?: return retryInitialSchedule()
    val refresh: () -> Unit = {
      if (missingDay) {
        ensureScheduleDay(choice, selectedDay, retry = true)
      } else {
        requestScheduleRefresh(choice, selectedDay)
      }
    }
    if (!restoreSessionForRefresh { refresh() }) {
      refresh()
    }
  }

  private fun requestScheduleRefresh(
    choice: Choice,
    selectedDay: Int,
    missingDay: ScheduleDayRequest? = null,
    userRequested: Boolean = missingDay == null,
  ) {
    val current = screen.value
    val key = choice.key
    val target = ScheduleDayRequest(key, mondayOf(selectedDay))
    val slot = if (missingDay == null) ScheduleRefreshSlot.MANUAL else ScheduleRefreshSlot.DAY
    val slotKey = ScheduleRefreshSlotKey(key, slot)
    if (!canStartScheduleRefresh(current, key, target, slotKey, missingDay)) {
      return
    }
    val account = authRepository.session ?: return
    val cachedSchedules = scheduleRepository.localCache.value.schedules
    val knownPersonal = (listOfNotNull(current.visibleSchedule) + current.saved + cachedSchedules)
      .any { it.choice.key == key && it.snapshot.personal }
    val visit = current.scheduleVisit
    val requestOwner = current.section
    val requestToken = Any()
    val context = ScheduleRefreshContext(
      choice = choice,
      selectedDay = selectedDay,
      target = target,
      slot = slot,
      missingDay = missingDay,
      userRequested = userRequested,
      knownPersonal = knownPersonal,
      account = account,
      failedOperation = resolveFailedOperation(missingDay, knownPersonal, choice.kind),
      isCurrent = {
        loads.ownsRefresh(
          slotKey,
          requestToken,
          account,
          authRepository.session,
          requestOwner,
          visit?.id,
        )
      },
    )
    val operation = if (knownPersonal) NetworkOperation.PERSONAL_SCHEDULE else null
    val job = viewModelScope.launch(
      NetworkWork(NetworkPriority.INTERACTIVE, operation) + accountStorageContextProvider(),
      start = CoroutineStart.LAZY,
    ) {
      executeScheduleRefresh(context)
    }
    loads.startRefresh(slotKey, target, userRequested, requestToken, job)
  }

  private fun canStartScheduleRefresh(
    current: ScreenState,
    key: Pair<ScheduleKind, Int>,
    target: ScheduleDayRequest,
    slotKey: ScheduleRefreshSlotKey,
    missingDay: ScheduleDayRequest?,
  ): Boolean {
    if (!current.hasSession ||
      !current.hasSameAccount(authRepository.session) ||
      !connections.value.online ||
      current.cacheClearing ||
      current.logoutPending ||
      current.refreshableSchedule?.key != key
    ) {
      return false
    }
    if (missingDay != null) {
      return true
    }
    val manualMatchesTarget = scheduleRefreshRequests.contains(slotKey) &&
      (current.manualRefreshes[key] ?: target) == target
    return current.dayLoads[key] != target && !manualMatchesTarget
  }

  private fun resolveFailedOperation(
    missingDay: ScheduleDayRequest?,
    knownPersonal: Boolean,
    kind: ScheduleKind?,
  ): FailedOperation = when {
    missingDay != null -> FailedOperation.DAY
    knownPersonal -> FailedOperation.PERSONAL
    kind == ScheduleKind.TEACHER -> FailedOperation.TEACHER
    else -> FailedOperation.GROUP
  }

  private suspend fun executeScheduleRefresh(context: ScheduleRefreshContext) {
    if (!context.isCurrent()) {
      return
    }
    localApplication?.cancel()
    try {
      val timeout = if (!context.userRequested && context.missingDay == null) 180_000L else 60_000L
      val table = awaitScheduleResult(timeout) {
        val loaded = scheduleRepository.loadRequestedSchedule(
          context.choice,
          context.knownPersonal,
          context.selectedDay,
        )
        if (context.isCurrent()) {
          if (persistSchedules(listOf(loaded), context.isCurrent).isEmpty()) {
            throw EiosTransientFailure()
          }
          if (context.isCurrent()) {
            refreshCalendarIntoState(
              apply = false,
              account = context.account,
              current = context.isCurrent,
            )
          }
        }
        loaded
      }
      if (!context.isCurrent()) {
        return
      }
      publishScheduleRefreshResult(context, table)
      networkTriggers.onManualScheduleRefreshFinished()
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (error: Exception) {
      kotlinx.coroutines.currentCoroutineContext().ensureActive()
      handleScheduleRefreshFailure(context, error)
    }
  }

  private fun publishScheduleRefreshResult(context: ScheduleRefreshContext, table: TimeTable) {
    val key = context.choice.key
    val cache = scheduleRepository.localCache.value
    val cached = cache.scheduleFor(key)
    val calendar = cache.calendar
    val freshCovered = scheduleRepository.isDayCovered(table, context.selectedDay, calendar)
    val cachedCovered = scheduleRepository.isDayCovered(cached, context.selectedDay, calendar)
    val saved = when {
      cachedCovered -> cached ?: table
      freshCovered -> table
      else -> cached ?: table
    }
    diagnosticLog(
      "SCHEDULE_DISPLAY kind=${context.choice.kind} " +
        "freshAvailable=$freshCovered " +
        "cachedAvailable=$cachedCovered " +
        "directAvailable=$freshCovered " +
        "selectedDay=${context.selectedDay} targetMonday=${mondayOf(context.selectedDay)} " +
        "slot=${context.slot} userRequested=${context.userRequested} " +
        "weekCount=${table.snapshot.weekIds.size}",
    )
    val savedCovered = scheduleRepository.isDayCovered(saved, context.selectedDay, calendar)
    screen.update {
      if (!context.isCurrent()) {
        return@update it
      }
      val updated = it.copy(
        schedule = saved,
        saved = (listOf(saved) + it.saved).distinctBy { item -> item.choice.key },
        scheduleHistory = it.scheduleHistory.map { entry ->
          val entryKey = (entry.choice ?: entry.table?.choice)?.key
          if (entryKey == key) entry.copy(table = saved) else entry
        },
        academicPeriod = cache.academicPeriod,
        observedWeeks = cache.observedWeeks,
      )
      val cleared = if (context.missingDay == null) {
        updated.withRefreshWarning(key, null)
      } else {
        updated
      }
      if (savedCovered) {
        cleared.withDayResult(context.target, null)
      } else {
        cleared.withDayResult(context.target, "ЭИОС не вернула расписание на выбранную дату.")
      }
    }
  }

  private fun handleScheduleRefreshFailure(context: ScheduleRefreshContext, error: Exception) {
    if (!context.isCurrent()) {
      return
    }
    val failure = error.failureFor(
      context.failedOperation,
      screen.value.visibleSchedule != null,
      authRepository.authorization.value.phase,
    ).record()
    if (failure.recovery != null) {
      if (context.userRequested) {
        restoreSessionForRefresh {
          requestScheduleRefresh(
            context.choice,
            context.selectedDay,
            context.missingDay,
            userRequested = true,
          )
        }
      }
      return
    }
    screen.update {
      if (!context.isCurrent()) {
        it
      } else {
        it.withScheduleFailure(context.target, context.selectedDay, context.slot, failure.message)
      }
    }
  }

  private fun refreshOpenedIfStale(choice: Choice, table: TimeTable?, selectedDay: Int) {
    if (table == null || table.snapshot.personal) {
      return
    }
    val current = screen.value
    if (!current.hasSession ||
      current.section != ScheduleSection.OWN ||
      current.cacheClearing ||
      current.logoutPending ||
      current.refreshableSchedule?.key != choice.key ||
      !connections.value.online ||
      authRepository.authorization.value.phase.waitsForUser ||
      hasActiveScheduleRefresh(choice.key)
    ) {
      return
    }
    if (!scheduleRepository.shouldRefreshOnOpen(table, selectedDay, current.academicCalendar)) {
      return
    }
    requestScheduleRefresh(choice, selectedDay, missingDay = null, userRequested = false)
  }

  private fun readOpenedSchedule(choice: Choice) {
    val key = choice.key
    if (openRequests.contains(key) || hasActiveScheduleRefresh(key)) {
      return
    }
    val account = authRepository.session ?: return
    val current = screen.value
    if (!current.hasSameAccount(account) || current.openedSchedule?.key != key) {
      return
    }
    val visit = current.scheduleVisit
    val requestSection = current.section
    val token = Any()
    val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
      var shared: TimeTable? = null
      fun currentVisit(state: ScreenState) = openRequests.isOwner(key, token) &&
        account.matchesScheduleAccount(authRepository.session) &&
        state.hasSameAccount(account) &&
        !state.logoutPending &&
        !state.cacheClearing &&
        state.scheduleVisit?.id == visit?.id &&
        state.section == requestSection &&
        state.openedSchedule?.key == key &&
        !hasActiveScheduleRefresh(key)
      loads.readOpeningCache(::currentVisit) {
        val loaded = scheduleRepository.loadOpenedFromStorage(
          choice = choice,
          stillCurrent = {
            openRequests.isOwner(key, token) &&
              account.matchesScheduleAccount(authRepository.session) &&
              !hasActiveScheduleRefresh(key)
          },
        ) ?: return@readOpeningCache
        shared = loaded
        screen.update {
          if (it.openedSchedule?.key != key ||
            it.scheduleVisit?.id != visit?.id ||
            it.section != requestSection ||
            it.logoutPending ||
            it.cacheClearing ||
            !it.hasSameAccount(account)
          ) {
            it
          } else {
            it.copy(
              schedule = loaded,
              saved = (listOf(loaded) + it.saved).distinctBy { table -> table.choice.key },
            )
          }
        }
      }
      if (!currentVisit(screen.value)) {
        return@launch
      }
      val table = shared ?: screen.value.visibleSchedule?.takeIf { it.choice.key == key }
      refreshOpenedIfStale(choice, table, screen.value.scheduleVisit?.selectedDay ?: kemerovoDay())
    }
    loads.startOpening(key, token, job)
  }

  private fun warmOpenedSemester(choice: Choice, selectedDay: Int) {
    if (!scheduleRepository.supportsPerWeekDownload) {
      return
    }
    val current = screen.value
    val visit = current.scheduleVisit ?: return
    val key = choice.key
    if (warmedVisitId == visit.id ||
      openRequests.contains(key) ||
      hasActiveScheduleRefresh(key) ||
      !connections.value.online ||
      authRepository.authorization.value.phase.waitsForUser ||
      !current.hasSameAccount(authRepository.session)
    ) {
      return
    }
    val account = authRepository.session ?: return
    warmedVisitId = visit.id
    val token = Any()
    val ownerSection = current.section
    val job = viewModelScope.launch(
      NetworkWork(NetworkPriority.PREFETCH) + accountStorageContextProvider(),
      start = CoroutineStart.LAZY,
    ) {
      try {
        val cached = scheduleRepository.localCache.value.scheduleFor(key)
        val semester = awaitScheduleResult(180_000L) {
          scheduleRepository.loadMissingSemester(choice, cached, selectedDay)
        }
        val stillCurrent = {
          openRequests.isOwner(key, token) &&
            account.matchesScheduleAccount(authRepository.session) &&
            screen.value.hasSameAccount(account) &&
            !screen.value.logoutPending &&
            !screen.value.cacheClearing &&
            screen.value.scheduleVisit?.id == visit.id &&
            screen.value.section == ownerSection &&
            screen.value.refreshableSchedule?.key == key
        }
        if (!stillCurrent()) {
          return@launch
        }
        persistSchedules(semester.tables, stillCurrent)
        if (stillCurrent()) {
          publishSemesterCoverage(choice, account = account, visit = visit)
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: EiosRecoveryCodeRequired) {
        // Recovery starts on a manual schedule refresh.
      } catch (_: Exception) {
        // A missing date can still be requested directly.
      }
    }
    openRequests.register(key, token, job) {}?.cancel()
    job.start()
  }
}
