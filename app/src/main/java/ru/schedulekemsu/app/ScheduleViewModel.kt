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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.auth.LocalSessionRestorer
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.schedule.external.ExternalScheduleRepository
import ru.schedulekemsu.app.data.schedule.own.OwnScheduleRepository
import ru.schedulekemsu.app.data.settings.SettingsRepository
import ru.schedulekemsu.app.domain.calendar.DayScheduleResult
import ru.schedulekemsu.app.domain.calendar.ScheduleDateQuery
import ru.schedulekemsu.app.domain.calendar.ScheduleRangeResult
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.presentation.schedule.ScheduleDayRequest
import ru.schedulekemsu.app.presentation.schedule.ScheduleRefreshSlot
import ru.schedulekemsu.app.presentation.schedule.ScheduleRefreshSlotKey
import ru.schedulekemsu.app.presentation.schedule.ScheduleSection
import ru.schedulekemsu.app.presentation.schedule.ScheduleUiState
import ru.schedulekemsu.app.presentation.schedule.ScheduleVisit
import ru.schedulekemsu.app.presentation.schedule.loading.ScheduleLoadState
import ru.schedulekemsu.app.presentation.schedule.loading.readOpeningCache
import ru.schedulekemsu.app.presentation.schedule.loading.task
import ru.schedulekemsu.app.presentation.schedule.operation.ManualScheduleAction
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleOperations
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleTask
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleWork
import ru.schedulekemsu.app.presentation.schedule.withDayResult
import ru.schedulekemsu.app.presentation.schedule.withOpenedSchedule
import ru.schedulekemsu.app.presentation.schedule.withOwnScheduleRestored
import ru.schedulekemsu.app.presentation.schedule.withRefreshWarning
import ru.schedulekemsu.app.presentation.schedule.withScheduleFailure
import ru.schedulekemsu.app.ui.state.AppUiState

internal class ScheduleViewModel(
  private val scheduleOperations: ScheduleOperations,
  private val authRepository: AuthRepository,
  private val ownScheduleRepository: OwnScheduleRepository,
  private val externalScheduleRepository: ExternalScheduleRepository,
  private val cacheStore: ScheduleCacheStore,
  private val directoryRepository: DirectoryRepository,
  private val settingsRepository: SettingsRepository,
  private val localSessionRestorer: LocalSessionRestorer,
  private val networkStatus: NetworkStatusProvider,
  private val accountStorageContextProvider: () -> CoroutineContext = { EmptyCoroutineContext },
  private val diagnosticLog: (String) -> Unit = {},
  coroutineScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) : ViewModel(coroutineScope) {
  private val screen = MutableStateFlow(ScheduleUiState())
  private val appShell = MutableStateFlow(AppUiState())
  private val recoveryRequestChannel = Channel<Unit>(Channel.CONFLATED)
  val recoveryRequests: Flow<Unit> = recoveryRequestChannel.receiveAsFlow().mapNotNull {
    val destination = loads.destination()
    if (destination != null && authRepository.authorization.value.phase.waitsForUser &&
      scheduleOperations.awaits(destination)
    ) {
      Unit
    } else {
      null
    }
  }
  private val navigationRequestChannel =
    Channel<Pair<Long, ScheduleNavigationRequest>>(Channel.BUFFERED)
  val navigationRequests: Flow<ScheduleNavigationRequest> = navigationRequestChannel.receiveAsFlow()
    .mapNotNull { (generation, request) ->
      request.takeIf { authRepository.currentAccount()?.sessionGeneration == generation }
    }
  val appState: StateFlow<AppUiState> = appShell.asStateFlow()
  val scheduleState: StateFlow<ScheduleUiState> = combine(
    screen,
    authRepository.authorization,
    settingsRepository.cacheClearState,
    settingsRepository.selectedSubgroups,
  ) { current, authorization, clearState, selectedSubgroups ->
    current.copy(
      authorization = authorization,
      cacheClearing = clearState.clearing,
      savedSubgroups = if (current.hasSession) selectedSubgroups else emptyMap(),
    )
  }.stateIn(viewModelScope, SharingStarted.Eagerly, screen.value)

  private var lastHandledSessionGeneration: Long? = null
  private val operations = Mutex()
  private val loads = ScheduleLoadState(screen, scheduleOperations)
  private var nextVisitId = 0L
  private var warmedVisitId: Long? = null
  private var accountOperation: Job? = null
  private var logoutJob: Job? = null

  @Volatile
  private var screenStarted = false

  private val connections = networkStatus.connections
    .stateIn(viewModelScope, SharingStarted.Eagerly, networkStatus.current())

  private val networkTriggers = ScheduleNetworkTriggers(
    synchronizeSchedule = { synchronizeInBackground() },
  )

  private val restoration = viewModelScope.launch { restoreStoredSession() }

  init {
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
          if (lastHandledSessionGeneration != null) loads.cancelAll(revoke = true)
          lastHandledSessionGeneration = null
          wasWaiting = waitsForUser
          return@collect
        }
        if (wasWaiting && sessionState.authorization.phase == EiosAuthPhase.READY) {
          onSessionRecovered()
          wasWaiting = false
        } else if (waitsForUser) {
          wasWaiting = true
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
          cancelTask(ScheduleTask.RECONNECT)
        } else if (reconnected && screen.value.hasSession) {
          scheduleReconnectSync()
        }
      }
    }
    viewModelScope.launch {
      restoration.join()
      var lastClearGeneration = settingsRepository.cacheClearState.value.generation
      settingsRepository.cacheClearState.collect { clearState ->
        if (clearState.clearing) {
          onCacheClearingStarted()
        } else if (clearState.generation != lastClearGeneration) {
          lastClearGeneration = clearState.generation
          onCacheClearingFinished()
        }
      }
    }
  }

  private fun onCacheClearingStarted() {
    loads.cancelAll(revoke = true)
    warmedVisitId = null
    if (!screen.value.logoutPending) {
      screen.update { current ->
        current.copy(
          cacheClearing = true,
          saved = emptyList(),
          schedule = null,
          openedSchedule = null,
          scheduleVisit = null,
          academicPeriod = null,
          observedWeeks = emptyMap(),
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
        )
      }
    }
  }

  private fun onCacheClearingFinished() {
    if (screen.value.logoutPending) {
      return
    }
    loads.cancelAll(revoke = true)
    warmedVisitId = null
    screen.update { current ->
      current.copy(
        cacheClearing = false,
        saved = emptyList(),
        schedule = null,
        openedSchedule = null,
        scheduleVisit = null,
        academicPeriod = null,
        observedWeeks = emptyMap(),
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
      )
    }
    screen.value.account?.let(scheduleOperations::admit)
    if (screen.value.hasSession && authRepository.currentAccount() != null) {
      synchronizeInBackground()
    }
  }

  private fun cancelTask(task: ScheduleTask) {
    scheduleOperations.cancel(loads.owner, matches = { it == task })
  }

  private fun launchTracked(
    task: ScheduleTask,
    context: CoroutineContext = EmptyCoroutineContext,
    action: suspend CoroutineScope.(() -> Boolean) -> Unit,
  ) {
    val destination = if (task.visible) loads.destination() ?: return else null
    val account = destination?.account ?: screen.value.account
    val work = ScheduleWork(loads.owner, task, account, destination)
    val token = Any()
    val job = viewModelScope.launch(context, start = CoroutineStart.LAZY) {
      val isCurrent = { scheduleOperations.owns(loads.owner, task, token, loads.destination()) }
      if (task == ScheduleTask.STARTUP || isCurrent()) {
        action(isCurrent)
      }
    }
    scheduleOperations.start(work, token, job)
  }

  private fun scheduleReconnectSync() {
    launchTracked(ScheduleTask.RECONNECT) { current ->
      scheduleOperations.syncJob()?.join()
      coroutineContext.ensureActive()
      if (current()) {
        networkTriggers.onReconnect(
          online = connections.value.online,
          hasSession = screen.value.hasSession,
          section = screen.value.section,
        )
      }
    }
  }

  override fun onCleared() {
    loads.cancelAll()
    super.onCleared()
  }

  private suspend fun restoreStoredSession() {
    var message: String? = null
    var storageUnavailable = false
    var snapshot: RestoredLocalData? = null
    try {
      snapshot = localSessionRestorer.restoreLocalData()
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
    val account = authRepository.currentAccount()
    lastHandledSessionGeneration = account?.sessionGeneration
    if (screen.value.hasSession &&
      !screen.value.hasSameAccount(account) &&
      !screen.value.resolvesStudent(account)
    ) {
      resetAccountLoadingOperations()
    }
    screen.update {
      val restored = snapshot?.takeIf { data ->
        data.account.matchesAccount(account) && account == authRepository.currentAccount()
      }
      it.withAccount(account).copy(
        hasSession = account != null,
        offline = !connections.value.online,
        message = message,
        academicPeriod = restored?.academicPeriod,
        savedSubgroups = restored?.selectedSubgroups.orEmpty(),
        observedWeeks = restored?.observedWeeks.orEmpty(),
      )
        .withSavedSchedules(restored?.schedules.orEmpty())
        .let { state ->
          state.copy(
            preparingSchedule = state.hasSession && state.personalSchedules.isEmpty(),
          )
        }
    }
    account?.let(scheduleOperations::admit)
    syncAppState(ready = true, authStorageUnavailable = storageUnavailable)
  }

  private fun syncAppState(
    ready: Boolean = appShell.value.ready,
    authStorageUnavailable: Boolean = appShell.value.authStorageUnavailable,
  ) {
    val current = screen.value
    appShell.value = AppUiState(
      ready = ready,
      hasSession = current.hasSession,
      logoutPending = current.logoutPending,
      preparingSchedule = current.preparingSchedule,
      authStorageUnavailable = authStorageUnavailable,
      sessionBusy = current.busy,
      sessionMessage = current.message,
    )
  }

  fun retrySessionRestore() {
    if (!appShell.value.ready || screen.value.cacheClearing || screen.value.busy ||
      screen.value.logoutPending
    ) {
      return
    }
    screen.update { it.copy(busy = true, message = null) }
    syncAppState()
    accountOperation = viewModelScope.launch {
      try {
        operations.withLock {
          restoreStoredSession()
          synchronizeInBackground()
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } finally {
        screen.update { if (it.logoutPending) it else it.copy(busy = false) }
        syncAppState()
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
    syncAppState()
  }

  fun selectDay(day: Int) {
    if (screen.value.selectedDay == day) return
    val opening = screen.value.openedSchedule?.takeIf { it.key in screen.value.openingSchedules }
    cancelScheduleLoadingOperations()
    screen.update { current -> current.withSelectedDay(day) }
    if (opening != null) readOpenedSchedule(opening)
  }

  fun daySchedule(day: Int = scheduleState.value.selectedDay): DayScheduleResult {
    val current = scheduleState.value
    return ScheduleDateQuery.daySchedule(current.visibleSchedule, day, current.academicCalendar)
  }

  fun weekSchedule(day: Int = scheduleState.value.selectedDay): ScheduleRangeResult {
    val current = scheduleState.value
    return ScheduleDateQuery.weekSchedule(current.visibleSchedule, day, current.academicCalendar)
  }

  fun onScreenStarted() {
    if (screenStarted) {
      return
    }
    screenStarted = true
    if (!restoration.isCompleted) {
      if (scheduleOperations.active(loads.owner).none { it.task == ScheduleTask.STARTUP }) {
        launchTracked(ScheduleTask.STARTUP) {
          restoration.join()
          coroutineContext.ensureActive()
          if (!screenStarted) {
            return@launchTracked
          }
          applySavedSchedules()
          applyLocalSchedules()
          networkTriggers.onScreenStarted()
        }
      }
      return
    }
    applySavedSchedules()
    applyLocalSchedules()
    networkTriggers.onScreenStarted()
  }

  fun onScreenStopped() {
    screenStarted = false
    cancelTask(ScheduleTask.STARTUP)
    cancelTask(ScheduleTask.LOCAL)
    applySavedSchedules()
    networkTriggers.onScreenStopped()
  }

  private fun applyLocalSchedules() {
    if (!appShell.value.ready || screen.value.cacheClearing || screen.value.logoutPending) {
      return
    }
    val account = authRepository.currentAccount() ?: return
    val origin = screen.value
    launchTracked(ScheduleTask.LOCAL, accountStorageContextProvider()) { isCurrent ->
      try {
        val synced = cacheStore.syncLocalSchedules(
          choices = {
            val current = screen.value
            val cached = cacheStore.localCache.value.schedules
            val allChoices = cached.map { it.choice } +
              current.saved.map { it.choice } +
              listOfNotNull(current.refreshableSchedule)
            allChoices.distinctBy { it.key }
          },
          canPublish = {
            val currentAccount = authRepository.currentAccount()
            isCurrent() && account.matchesAccount(currentAccount) &&
              !screen.value.logoutPending &&
              !screen.value.cacheClearing
          },
        ) ?: return@launchTracked
        coroutineContext.ensureActive()
        if (!isCurrent()) return@launchTracked
        val latest = screen.value
        if (synced.schedules.isNotEmpty() || synced.academicPeriod != null ||
          synced.observedWeeks.isNotEmpty()
        ) {
          val sameView = latest.selectedDay == origin.selectedDay &&
            latest.scheduleVisit == origin.scheduleVisit &&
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
    if (!appShell.value.ready || screen.value.cacheClearing || screen.value.logoutPending) {
      return
    }
    val account = authRepository.currentAccount()
    if (!screen.value.hasSameAccount(account)) {
      if (screen.value.hasSession && !screen.value.resolvesStudent(account)) {
        resetAccountLoadingOperations()
      }
      screen.update { it.withAccount(account) }
    }
    val activeKeys = scheduleOperations.active(loads.owner).mapNotNull { it.target?.key }.toSet()
    val cache = cacheStore.localCache.value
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
    warmedVisitId = null
    loads.cancelAll(revoke = true)
    cacheStore.clearMemoryCache()
  }

  private fun hasActiveScheduleRefresh(key: Pair<ScheduleKind, Int>): Boolean =
    scheduleOperations.active(loads.owner).any { it.target?.key == key }

  private fun cancelScheduleLoadingOperations() {
    warmedVisitId = null
    loads.cancelVisible()
  }

  private fun isCurrentPersonalSync(token: Any): Boolean =
    scheduleOperations.owns(loads.owner, ScheduleTask.SYNC, token, null) &&
      !screen.value.logoutPending && !screen.value.cacheClearing

  private fun synchronizeInBackground(userRequested: Boolean = false) {
    if (!restoration.isCompleted) {
      return
    }
    val account = authRepository.currentAccount() ?: return
    val current = screen.value
    if (!current.hasSession ||
      !current.hasSameAccount(account) ||
      authRepository.authorization.value.phase.waitsForUser ||
      current.cacheClearing ||
      current.logoutPending ||
      scheduleOperations.syncJob() != null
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
    loads.startSync(syncToken, job, account)
  }

  private class PersonalSyncContext(
    val account: AccountIdentity,
    val syncToken: Any,
    val userRequested: Boolean,
    val personalKey: Pair<ScheduleKind, Int>?,
    val stillCurrent: () -> Boolean,
    val syncAccount: () -> AccountIdentity,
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
    val account: AccountIdentity,
    val failedOperation: FailedOperation,
    val isCurrent: () -> Boolean,
  )

  private suspend fun runPersonalSynchronization(
    account: AccountIdentity,
    current: ScheduleUiState,
    syncToken: Any,
    userRequested: Boolean,
  ) {
    if (!canRunPersonalSync(account, syncToken, userRequested)) {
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
        isCurrentPersonalSync(syncToken) &&
          account.matchesScheduleAccount(authRepository.currentAccount())
      },
      syncAccount = {
        authRepository.currentAccount()?.takeIf { account.matchesScheduleAccount(it) } ?: account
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
    account: AccountIdentity,
    syncToken: Any,
    userRequested: Boolean,
  ): Boolean = isCurrentPersonalSync(syncToken) &&
    account.matchesScheduleAccount(authRepository.currentAccount()) &&
    !authRepository.authorization.value.phase.waitsForUser &&
    connections.value.online &&
    ownScheduleRepository.shouldRefreshPersonalSchedule(force = userRequested)

  private suspend fun executePersonalSync(context: PersonalSyncContext): ScheduleSynchronization =
    awaitScheduleResult(if (context.userRequested) 60_000L else 180_000L) {
      ownScheduleRepository.synchronizeSchedules(
        stillCurrent = context.stillCurrent,
        persist = { fresh, isCurrent ->
          persistSchedules(fresh) {
            isCurrent() &&
              fresh.all { table -> scheduleOperations.syncCanPublish(table.choice.key) }
          }
        },
        onUnavailable = { choice, error ->
          context.unavailable += choice.key
          if (context.userRequested) {
            throw error
          }
          val hasCached = cacheStore.localCache.value.scheduleFor(choice.key) != null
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
    if (!context.stillCurrent() || !scheduleOperations.syncCanPublish(table.choice.key)) {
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
    val cache = cacheStore.localCache.value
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
    syncAppState()
  }

  private fun publishPersonalSyncCompletion(context: PersonalSyncContext) {
    val finalCache = cacheStore.localCache.value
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
    val hasCached = key != null && cacheStore.localCache.value.scheduleFor(key) != null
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
      restoreSessionForRefresh(null, screen.value.selectedDay)
    ) {
      return
    }
    networkTriggers.onScheduleSynchronized()
  }

  private fun publishSemesterCoverage(
    choice: Choice,
    token: Any? = null,
    account: AccountIdentity? = null,
    visit: ScheduleVisit? = null,
  ) {
    if (token != null &&
      (!isCurrentPersonalSync(token) || !scheduleOperations.syncCanPublish(choice.key))
    ) {
      return
    }
    val downloaded = cacheStore.localCache.value.scheduleFor(choice.key) ?: return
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
    account: AccountIdentity? = null,
    current: () -> Boolean = { true },
  ) {
    val currentAccount = account ?: authRepository.currentAccount() ?: return
    try {
      val calendar = cacheStore.refreshLocalCalendar(
        stillCurrent = {
          val latest = authRepository.currentAccount()
          current() &&
            currentAccount.matchesAccount(latest) &&
            !screen.value.logoutPending &&
            !screen.value.cacheClearing
        },
      ) ?: return
      screen.update {
        if (!it.hasSession ||
          it.logoutPending ||
          it.cacheClearing ||
          !it.hasSameAccount(currentAccount) ||
          !currentAccount.matchesScheduleAccount(authRepository.currentAccount())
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

  private fun markRefreshFailed(
    key: Pair<ScheduleKind, Int>,
    account: AccountIdentity,
    warning: String
  ) {
    screen.update {
      if (!scheduleOperations.syncCanPublish(key) ||
        it.logoutPending ||
        !it.hasSameAccount(account) ||
        !account.matchesScheduleAccount(authRepository.currentAccount())
      ) {
        it
      } else {
        it.withRefreshWarning(key, warning)
      }
    }
  }

  private suspend fun refreshPrivateCache(account: AccountIdentity? = null) {
    val owner = account ?: authRepository.currentAccount() ?: return
    ownScheduleRepository.refreshCachedPersonalSchedules(owner.login) {
      !screen.value.logoutPending &&
        !screen.value.cacheClearing &&
        screen.value.hasSameAccount(owner) &&
        owner.matchesScheduleAccount(authRepository.currentAccount())
    }
  }

  private suspend fun persistSchedules(
    fresh: List<TimeTable>,
    stillCurrent: () -> Boolean = { true },
  ): List<TimeTable> = cacheStore.persistSchedules(
    fresh = fresh,
    stillCurrent = stillCurrent,
    canWrite = { !screen.value.logoutPending && !screen.value.cacheClearing },
  )

  private fun initialScheduleFailed(message: String?, account: AccountIdentity? = null) {
    screen.update {
      val needsInitialError = it.preparingSchedule ||
        (it.personalSchedules.isEmpty() && it.refreshableSchedule == null)
      val matchesAccount = account == null ||
        (
          it.hasSameAccount(account) &&
            account.matchesScheduleAccount(authRepository.currentAccount())
          )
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
    if (!restoreSessionForRefresh(null, screen.value.selectedDay)) {
      synchronizeInBackground(userRequested = true)
    }
  }

  private fun canRefreshSchedule(state: ScheduleUiState): Boolean =
    state.hasSession && state.section == ScheduleSection.OWN &&
      !state.busy && !state.cacheClearing && !state.logoutPending && connections.value.online

  fun cancelPendingRefresh() {
    scheduleOperations.discard(loads.owner)
  }

  private fun restoreSessionForRefresh(slot: ScheduleRefreshSlot?, day: Int): Boolean {
    if (!authRepository.authorization.value.phase.waitsForUser) return false
    val destination = loads.destination() ?: return true
    if (canRefreshSchedule(screen.value) &&
      scheduleOperations.defer(ManualScheduleAction(destination, slot, day))
    ) {
      recoveryRequestChannel.trySend(Unit)
    }
    return true
  }

  private fun onSessionRecovered() {
    val owner = authRepository.currentAccount() ?: return
    if (screen.value.logoutPending) {
      return
    }
    if (!screen.value.hasSameAccount(owner)) {
      if (!screen.value.resolvesStudent(owner)) {
        resetAccountLoadingOperations()
      }
      screen.update { it.withAccount(owner) }
    }
    screen.update { it.copy(message = null).withAccount(owner) }
    syncAppState()
    scheduleOperations.admit(owner)
    val destination = loads.destination() ?: return
    val action = scheduleOperations.take(destination)
    if (action == null) {
      synchronizeInBackground()
      return
    }
    if (!canRefreshSchedule(screen.value)) return
    when (action.slot) {
      null -> synchronizeInBackground(userRequested = true)
      ScheduleRefreshSlot.DAY -> refreshVisibleSchedule(action.requestedDay, missingDay = true)
      ScheduleRefreshSlot.MANUAL -> refreshVisibleSchedule(action.requestedDay, missingDay = false)
    }
  }

  private suspend fun onSessionEstablished(account: AccountIdentity) {
    resetAccountLoadingOperations()
    val savedSubgroups = try {
      settingsRepository.selectedSubgroups()
    } catch (_: AuthStorageUnavailable) {
      emptyMap()
    }
    val currentOwner = authRepository.currentAccount() ?: return
    if (!account.matchesScheduleAccount(currentOwner) ||
      screen.value.logoutPending
    ) {
      return
    }
    val cachedSchedules = cacheStore.localCache.value.schedules
    screen.update {
      it.withAccount(currentOwner).copy(
        hasSession = true,
        preparingSchedule = true,
        section = ScheduleSection.OWN,
        message = null,
        savedSubgroups = savedSubgroups,
      ).withSavedSchedules(cachedSchedules)
    }
    scheduleOperations.admit(currentOwner)
    syncAppState(authStorageUnavailable = false)
    networkTriggers.onLogin()
  }

  fun logout() {
    val current = screen.value
    if (logoutJob?.isActive == true || (!current.hasSession && !current.logoutPending)) {
      return
    }
    val foreground = accountOperation
    val requests = loads.cancelAll(revoke = true)
    warmedVisitId = null
    screen.update {
      ScheduleUiState(
        busy = true,
        logoutPending = true,
        offline = !connections.value.online,
      )
    }
    syncAppState(ready = true, authStorageUnavailable = false)
    foreground?.cancel()
    cacheStore.clearMemoryCache()
    logoutJob = viewModelScope.launch {
      try {
        foreground?.join()
        requests.forEach { it.join() }
        operations.withLock { authRepository.logout() }
        cacheStore.clearMemoryCache()
        screen.update {
          ScheduleUiState(offline = !connections.value.online)
        }
        syncAppState(ready = true, authStorageUnavailable = false)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        screen.update {
          ScheduleUiState(
            logoutPending = true,
            offline = !connections.value.online,
            message = "Не удалось удалить данные аккаунта. Повторите выход.",
          )
        }
        syncAppState(ready = true, authStorageUnavailable = false)
      }
    }
  }

  fun syncSectionFromNavigation(section: ScheduleSection) {
    val current = screen.value
    if (!current.hasSession || current.logoutPending || current.section == section) {
      return
    }
    updateSection(section)
  }

  private fun updateSection(section: ScheduleSection) {
    if (section != ScheduleSection.OWN) {
      cancelScheduleLoadingOperations()
    }
    screen.update { it.withNavigationSection(section) }
  }

  fun allocateVisitId(): Long = ++nextVisitId

  fun returnToOwnSchedule() {
    if (screen.value.openedSchedule == null) {
      return
    }
    cancelScheduleLoadingOperations()
    val cachedSchedules = cacheStore.localCache.value.schedules
    screen.update { it.withOwnScheduleRestored(cachedSchedules) }
  }

  fun syncScheduleDestination(choice: Choice, day: Int?, visitId: Long) {
    val current = screen.value
    if (!current.hasSession || current.cacheClearing || current.logoutPending) {
      return
    }
    if (choice.kind != ScheduleKind.TEACHER && choice.kind != ScheduleKind.GROUP) {
      return
    }
    if (current.section != ScheduleSection.OWN) {
      updateSection(ScheduleSection.OWN)
    }
    val latest = screen.value
    val effectiveVisitId = if (visitId > 0L) visitId else allocateVisitId()
    nextVisitId = maxOf(nextVisitId, effectiveVisitId)
    if (latest.openedSchedule?.key == choice.key && latest.scheduleVisit?.id == effectiveVisitId) {
      return
    }
    cancelScheduleLoadingOperations()
    val visit = ScheduleVisit(effectiveVisitId, day ?: latest.selectedDay)
    val cached = cacheStore.localCache.value.schedules
    val snapshot = (latest.saved + cached).firstOrNull { it.choice.key == choice.key }
    screen.update { it.withOpenedSchedule(choice, snapshot, visit) }
    readOpenedSchedule(choice)
  }

  fun updateScheduleVisitDay(visitId: Long, day: Int) {
    if (screen.value.scheduleVisit?.id == visitId) selectDay(day)
  }

  fun openScheduleFromSearch(choice: Choice, day: Int) {
    if (screen.value.section != ScheduleSection.OWN) {
      return
    }
    syncScheduleDestination(choice, day, allocateVisitId())
  }

  fun cancelParticipantLookup() {
    cancelTask(ScheduleTask.PARTICIPANT)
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
    val account = authRepository.currentAccount() ?: return
    val generation = account.sessionGeneration
    launchTracked(ScheduleTask.PARTICIPANT) { isCurrent ->
      val choices = try {
        lookupParticipant(account, kind) {
          val cached = cacheStore.localCache.value.schedules
          directoryRepository.relatedSchedules(name, kind, origin.saved + cached)
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        emptyList()
      }
      val current = screen.value
      coroutineContext.ensureActive()
      if (!isCurrent() || !account.matchesScheduleAccount(authRepository.currentAccount()) ||
        !current.hasSameAccount(account) ||
        current.logoutPending ||
        current.section != origin.section ||
        current.scheduleVisit != origin.scheduleVisit ||
        current.visibleSchedule?.choice?.key != source.key
      ) {
        return@launchTracked
      }
      val target = choices.singleOrNull()
      if (target != null) {
        navigationRequestChannel.trySend(
          generation to ScheduleNavigationRequest.OpenSchedule(target, day),
        )
      } else {
        screen.update {
          it.copy(message = "Не удалось однозначно определить расписание для «$name».")
        }
      }
    }
  }

  private suspend fun lookupParticipant(
    account: AccountIdentity,
    kind: ScheduleKind,
    matches: suspend () -> List<Choice>,
  ): List<Choice> = awaitScheduleResult {
    val local = matches()
    if (local.isNotEmpty() ||
      !connections.value.online ||
      authRepository.authorization.value.phase.waitsForUser
    ) {
      local
    } else {
      val catalog = if (kind == ScheduleKind.GROUP) Catalog.GROUPS else Catalog.TEACHERS
      if (!account.matchesScheduleAccount(authRepository.currentAccount())) {
        return@awaitScheduleResult emptyList()
      }
      withContext(NetworkWork(NetworkPriority.INTERACTIVE) + accountStorageContextProvider()) {
        directoryRepository.loadScheduleDirectory(
          catalog = catalog,
          online = { connections.value.online },
        )
      }
      if (account.matchesScheduleAccount(authRepository.currentAccount())) {
        matches()
      } else {
        emptyList()
      }
    }
  }

  fun ensureScheduleDay(choice: Choice, selectedDay: Int, retry: Boolean = false) {
    val current = screen.value
    val key = choice.key
    if (!current.hasSession ||
      current.section != ScheduleSection.OWN ||
      current.cacheClearing ||
      current.logoutPending ||
      current.refreshableSchedule?.key != key ||
      !current.hasSameAccount(authRepository.currentAccount())
    ) {
      return
    }
    val target = ScheduleDayRequest(key, mondayOf(selectedDay))
    if (ScheduleDateQuery.isDayCovered(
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
    val cachedCache = cacheStore.localCache.value
    val cached = cachedCache.scheduleFor(key)
    if (ScheduleDateQuery.isDayCovered(cached, selectedDay, cachedCache.calendar)) {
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
    val slot = if (missingDay) ScheduleRefreshSlot.DAY else ScheduleRefreshSlot.MANUAL
    if (restoreSessionForRefresh(slot, selectedDay)) return
    if (missingDay) {
      ensureScheduleDay(choice, selectedDay, retry = true)
    } else {
      requestScheduleRefresh(choice, selectedDay)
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
    if (!canStartScheduleRefresh(current, key, target, missingDay)) {
      return
    }
    val account = authRepository.currentAccount() ?: return
    val cachedSchedules = cacheStore.localCache.value.schedules
    val knownPersonal = (listOfNotNull(current.visibleSchedule) + current.saved + cachedSchedules)
      .any { it.choice.key == key && it.snapshot.personal }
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
        scheduleOperations.owns(loads.owner, slot.task, requestToken, loads.destination())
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
    current: ScheduleUiState,
    key: Pair<ScheduleKind, Int>,
    target: ScheduleDayRequest,
    missingDay: ScheduleDayRequest?,
  ): Boolean {
    if (!current.hasSession ||
      !current.hasSameAccount(authRepository.currentAccount()) ||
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
    return current.dayLoads[key] != target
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
    cancelTask(ScheduleTask.LOCAL)
    try {
      val timeout = if (!context.userRequested && context.missingDay == null) 180_000L else 60_000L
      val table = awaitScheduleResult(timeout) {
        val loaded = externalScheduleRepository.refreshSelectedSchedule(
          choice = context.choice,
          knownPersonal = context.knownPersonal,
          selectedDay = context.selectedDay,
          stillCurrent = context.isCurrent,
          canWrite = { !screen.value.logoutPending && !screen.value.cacheClearing },
        ) ?: throw CancellationException("Schedule refresh revoked")
        if (context.isCurrent()) {
          refreshCalendarIntoState(
            apply = false,
            account = context.account,
            current = context.isCurrent,
          )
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
    val cache = cacheStore.localCache.value
    val cached = cache.scheduleFor(key)
    val calendar = cache.calendar
    val freshCovered = ScheduleDateQuery.isDayCovered(table, context.selectedDay, calendar)
    val cachedCovered = ScheduleDateQuery.isDayCovered(cached, context.selectedDay, calendar)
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
    val savedCovered = ScheduleDateQuery.isDayCovered(saved, context.selectedDay, calendar)
    screen.update {
      if (!context.isCurrent()) {
        return@update it
      }
      val updated = it.copy(
        schedule = saved,
        saved = (listOf(saved) + it.saved).distinctBy { item -> item.choice.key },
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
        restoreSessionForRefresh(context.slot, context.selectedDay)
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
    val calendar = current.academicCalendar
    if (!externalScheduleRepository.shouldRefreshOnOpen(table, selectedDay, calendar)) {
      return
    }
    requestScheduleRefresh(choice, selectedDay, missingDay = null, userRequested = false)
  }

  private fun isOpening(key: Pair<ScheduleKind, Int>): Boolean =
    scheduleOperations.active(loads.owner).any {
      (it.task == ScheduleTask.OPEN || it.task == ScheduleTask.WARM) && it.destination?.key == key
    }

  private fun readOpenedSchedule(choice: Choice) {
    val key = choice.key
    if (isOpening(key) || hasActiveScheduleRefresh(key)) {
      return
    }
    val account = authRepository.currentAccount() ?: return
    val current = screen.value
    if (!current.hasSameAccount(account) || current.openedSchedule?.key != key) {
      return
    }
    val token = Any()
    val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
      var shared: TimeTable? = null
      fun currentVisit(state: ScheduleUiState) =
        scheduleOperations.owns(loads.owner, ScheduleTask.OPEN, token, loads.destination(state)) &&
          state.openedSchedule?.key == key && !hasActiveScheduleRefresh(key)
      screen.readOpeningCache(::currentVisit) {
        val loaded = externalScheduleRepository.readCachedForOpen(
          choice = choice,
          stillCurrent = { currentVisit(screen.value) },
        ) ?: return@readOpeningCache
        shared = loaded
        screen.update {
          if (!currentVisit(it)) {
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
    if (!externalScheduleRepository.supportsPerWeekDownload) {
      return
    }
    val current = screen.value
    val visit = current.scheduleVisit ?: return
    val key = choice.key
    if (warmedVisitId == visit.id ||
      isOpening(key) ||
      hasActiveScheduleRefresh(key) ||
      !connections.value.online ||
      authRepository.authorization.value.phase.waitsForUser ||
      !current.hasSameAccount(authRepository.currentAccount())
    ) {
      return
    }
    val account = authRepository.currentAccount() ?: return
    warmedVisitId = visit.id
    val token = Any()
    val destination = loads.destination() ?: return
    val job = viewModelScope.launch(
      NetworkWork(NetworkPriority.PREFETCH) + accountStorageContextProvider(),
      start = CoroutineStart.LAZY,
    ) {
      try {
        val start = cacheStore.capture()
        val cached = cacheStore.localCache.value.scheduleFor(key)
        val stillCurrent = {
          cacheStore.isCalendarCurrent(start) &&
            scheduleOperations.owns(loads.owner, ScheduleTask.WARM, token, loads.destination()) &&
            !hasActiveScheduleRefresh(key)
        }
        val semester = awaitScheduleResult(180_000L) {
          externalScheduleRepository.loadOpenedSemester(choice, cached, selectedDay, stillCurrent)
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
    val work = ScheduleWork(loads.owner, ScheduleTask.WARM, account, destination)
    scheduleOperations.start(work, token, job)
  }
}
