package ru.schedulekemsu.app.presentation.schedule.own

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.FailedOperation
import ru.schedulekemsu.app.NetworkFailureKind
import ru.schedulekemsu.app.NetworkOperation
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.PersonalScheduleAvailability
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleNavigationRequest
import ru.schedulekemsu.app.ScheduleSynchronization
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.awaitScheduleResult
import ru.schedulekemsu.app.cacheReadFailure
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.data.schedule.cache.LocalScheduleCache
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.schedule.external.ExternalScheduleRepository
import ru.schedulekemsu.app.data.schedule.own.OwnScheduleRepository
import ru.schedulekemsu.app.data.settings.SettingsRepository
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.EiosAuthPhase
import ru.schedulekemsu.app.failureFor
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.presentation.schedule.ScheduleDisplay
import ru.schedulekemsu.app.presentation.schedule.ScheduleRefreshSlot
import ru.schedulekemsu.app.presentation.schedule.ScheduleSection
import ru.schedulekemsu.app.presentation.schedule.loading.ScheduleDayActions
import ru.schedulekemsu.app.presentation.schedule.loading.ScheduleLoadState
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleAdmission
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleOperations
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleTask
import ru.schedulekemsu.app.presentation.schedule.withRefreshWarning

/** The personal display and sync target are derived from the same immutable snapshot. */
internal data class OwnScheduleUiState(val schedule: ScheduleDisplay) {
  val personalKey get() = schedule.schedule?.takeIf { it.snapshot.personal }?.choice?.key
    ?: schedule.personalSchedules.firstOrNull()?.choice?.key
  val syncActive = schedule.hasSession && schedule.personalSyncActive && !schedule.logoutPending

  init {
    require(schedule.scheduleVisit == null)
  }
}

/** Activity owner. Visible work can stop independently of the account's semester sync. */
internal class OwnScheduleViewModel(
  private val scheduleOperations: ScheduleOperations,
  private val authRepository: AuthRepository,
  private val ownScheduleRepository: OwnScheduleRepository,
  externalScheduleRepository: ExternalScheduleRepository,
  private val cacheStore: ScheduleCacheStore,
  directoryRepository: DirectoryRepository,
  private val settingsRepository: SettingsRepository,
  networkStatus: NetworkStatusProvider,
  private val accountStorageContextProvider: () -> CoroutineContext = { EmptyCoroutineContext },
  private val diagnosticLog: (String) -> Unit = {},
  coroutineScope: CoroutineScope?,
) : ViewModel(coroutineScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)) {
  private val screen = MutableStateFlow(ScheduleDisplay())
  private val navigationRequestChannel =
    Channel<Pair<Long, ScheduleNavigationRequest>>(Channel.BUFFERED)
  val navigationRequests: Flow<ScheduleNavigationRequest> = navigationRequestChannel.receiveAsFlow()
    .mapNotNull { (generation, request) ->
      request.takeIf { authRepository.currentAccount()?.sessionGeneration == generation }
    }
  val uiState: StateFlow<OwnScheduleUiState> = combine(
    screen,
    authRepository.authorization,
    settingsRepository.cacheClearState,
    settingsRepository.selectedSubgroups,
  ) { current, authorization, clearState, selectedSubgroups ->
    OwnScheduleUiState(
      current.copy(
        authorization = authorization,
        cacheClearing = clearState.clearing,
        savedSubgroups = if (current.hasSession) {
          selectedSubgroups
        } else {
          emptyMap()
        },
      )
    )
  }.stateIn(viewModelScope, SharingStarted.Eagerly, OwnScheduleUiState(screen.value))

  private val loads = ScheduleLoadState(screen, scheduleOperations)

  @Volatile
  private var externalVisible = false

  @Volatile
  private var pendingBackgroundReconnect = false
  private data class ScreenVisibility(val active: Boolean = false, val startGeneration: Long = 0L)

  private val started = MutableStateFlow(ScreenVisibility())
  private val screenStarted get() = started.value.active
  private val connections = networkStatus.connections
    .stateIn(viewModelScope, SharingStarted.Eagerly, networkStatus.current())

  val dayActions = ScheduleDayActions(
    scope = viewModelScope,
    loads = loads,
    authRepository = authRepository,
    cacheStore = cacheStore,
    directoryRepository = directoryRepository,
    externalScheduleRepository = externalScheduleRepository,
    online = { connections.value.online },
    accountStorageContextProvider = accountStorageContextProvider,
    retryInitialSchedule = ::retryInitialSchedule,
    refreshCalendar = { account, current ->
      refreshCalendarIntoState(apply = false, account = account, current = current)
    },
    navigate = { generation, request -> navigationRequestChannel.trySend(generation to request) },
    diagnosticLog = diagnosticLog,
  )

  init {
    viewModelScope.launch { observeAdmission() }
    viewModelScope.launch {
      var wasOnline = connections.value.online
      connections.collect { connection ->
        val reconnected = !wasOnline && connection.online
        wasOnline = connection.online
        screen.update {
          it.copy(
            offline = !connection.online,
            dayMessages = if (reconnected) {
              emptyMap()
            } else {
              it.dayMessages
            },
            dayLoadFailures = if (reconnected) {
              emptySet()
            } else {
              it.dayLoadFailures
            },
          )
        }
        if (!connection.online) {
          pendingBackgroundReconnect = false
          loads.cancelTask(ScheduleTask.RECONNECT)
        } else if (reconnected && screen.value.hasSession) {
          if (screenStarted) {
            scheduleReconnectSync()
          } else {
            pendingBackgroundReconnect = true
          }
        }
      }
    }
  }

  /** Combine lifecycle with admission so either can arrive first without a second startup job. */
  private suspend fun observeAdmission() {
    var previous: ScheduleAdmission? = null
    var lastStartGeneration = 0L
    var waiting = false
    var startedFor: ScheduleAdmission.Prepared? = null
    combine(scheduleOperations.admission, started, authRepository.state, ::Triple)
      .collect { (access, visibility, auth) ->
        val active = visibility.active
        val changed = access != previous
        val becameVisible = active && visibility.startGeneration != lastStartGeneration
        lastStartGeneration = visibility.startGeneration
        if (access !is ScheduleAdmission.Prepared) {
          previous = access
          startedFor = null
          if (changed) {
            resetScreen(access)
          }
          waiting = false
          return@collect
        }
        val account = auth.account ?: return@collect
        if (!isCurrentAdmission(access, account)) {
          previous = null
          return@collect
        }
        previous = access
        val recovering = !changed && shouldResume(auth.authorization.phase, waiting)
        waiting = auth.authorization.phase.waitsForUser ||
          (!changed && waiting && auth.authorization.phase != EiosAuthPhase.READY)
        if (changed) {
          installAccount(account)
        } else if (screen.value.resolvesStudent(account)) {
          screen.update { it.withAccount(account) }
        }
        if (recovering) {
          pendingBackgroundReconnect = false
          onSessionRecovered()
        } else if (active && (changed || becameVisible)) {
          val hadBackgroundReconnect = pendingBackgroundReconnect
          pendingBackgroundReconnect = false
          applySavedSchedules()
          // Initial disk data came from LocalSessionRestorer. Reconcile only on a later start.
          if (startedFor == access) {
            applyLocalSchedules()
          }
          startedFor = access
          startVisibleSynchronization(auth.authorization.phase, hadBackgroundReconnect)
        } else if (changed && access.synchronize) {
          synchronizeInBackground()
        }
      }
  }

  private fun startVisibleSynchronization(phase: EiosAuthPhase, hadBackgroundReconnect: Boolean) {
    if (phase == EiosAuthPhase.READY && resumePendingAction()) {
      return
    }
    if (hadBackgroundReconnect && scheduleOperations.syncJob() != null) {
      scheduleReconnectSync()
    } else {
      synchronizeInBackground()
    }
  }

  private fun isCurrentAdmission(access: ScheduleAdmission.Prepared, account: AccountIdentity) =
    access.account.matchesScheduleAccount(account) && account == authRepository.currentAccount() &&
      access == scheduleOperations.admission.value

  /** A fast recovery can reach READY before the collector observes the challenge. */
  private fun shouldResume(phase: EiosAuthPhase, waiting: Boolean) = phase == EiosAuthPhase.READY &&
    (waiting || loads.destination()?.let(scheduleOperations::awaits) == true)

  private fun resetScreen(access: ScheduleAdmission) {
    pendingBackgroundReconnect = false
    val clearing = access == ScheduleAdmission.Clearing
    val defaultDay = kemerovoDay()
    screen.update { current ->
      ScheduleDisplay(
        offline = !connections.value.online,
        logoutPending = access == ScheduleAdmission.SigningOut,
        cacheClearing = clearing,
        account = current.account.takeIf { clearing },
        hasSession = clearing && current.hasSession,
        selectedDay = if (clearing) {
          current.selectedDay
        } else {
          defaultDay
        },
        section = if (clearing) {
          current.section
        } else {
          ScheduleSection.OWN
        },
      )
    }
  }

  private fun cacheFor(account: AccountIdentity): LocalScheduleCache? =
    cacheStore.localCache.value.takeIf { it.owner?.matchesScheduleAccount(account) == true }

  private fun installAccount(account: AccountIdentity) {
    val snapshot = cacheStore.localCache.value
    val cache = snapshot.takeIf { it.owner?.matchesScheduleAccount(account) == true }
    screen.update { current ->
      val restored = ScheduleDisplay(
        hasSession = true,
        account = account,
        offline = !connections.value.online,
        academicPeriod = cache?.academicPeriod,
        observedWeeks = cache?.observedWeeks.orEmpty(),
        selectedDay = if (current.account == account) {
          current.selectedDay
        } else {
          kemerovoDay()
        },
        section = if (current.account == account) {
          current.section
        } else {
          ScheduleSection.OWN
        },
      ).withSavedSchedules(cache?.schedules.orEmpty())
      restored.copy(sync = restored.sync.copy(preparing = restored.personalSchedules.isEmpty()))
    }
  }

  private fun scheduleReconnectSync() {
    loads.launchTracked(viewModelScope, ScheduleTask.RECONNECT) { current ->
      scheduleOperations.syncJob()?.join()
      coroutineContext.ensureActive()
      if (current() && connections.value.online && screen.value.hasSession && screenStarted) {
        if (authRepository.authorization.value.phase == EiosAuthPhase.READY &&
          resumePendingAction()
        ) {
          return@launchTracked
        }
        synchronizeInBackground()
      }
    }
  }

  override fun onCleared() {
    loads.cancelAll()
    super.onCleared()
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
    if (screen.value.selectedDay == day) {
      return
    }
    loads.cancelVisible()
    screen.update { current -> current.withSelectedDay(day) }
  }

  fun onScreenStarted() {
    started.update { current ->
      if (current.active) {
        current
      } else {
        ScreenVisibility(active = true, startGeneration = current.startGeneration + 1L)
      }
    }
  }

  fun onScreenStopped() {
    started.update { current ->
      if (!current.active) {
        current
      } else {
        current.copy(active = false)
      }
    }
    loads.cancelTask(ScheduleTask.LOCAL)
    loads.cancelTask(ScheduleTask.RECONNECT)
    applySavedSchedules()
  }

  private fun applyLocalSchedules() {
    if (!screen.value.hasSession || screen.value.cacheClearing || screen.value.logoutPending) {
      return
    }
    val account = authRepository.currentAccount() ?: return
    val origin = screen.value
    loads.launchTracked(
      viewModelScope,
      ScheduleTask.LOCAL,
      accountStorageContextProvider()
    ) { isCurrent ->
      try {
        val synced = cacheStore.syncLocalSchedules(
          choices = {
            val current = screen.value
            val activeAccount = authRepository.currentAccount()
              ?.takeIf { account.matchesScheduleAccount(it) }
            val cached = activeAccount?.let(::cacheFor)?.schedules.orEmpty()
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
        if (!isCurrent()) {
          return@launchTracked
        }
        val latest = screen.value
        if (synced.schedules.isNotEmpty() || synced.academicPeriod != null ||
          synced.observedWeeks.isNotEmpty()
        ) {
          val sameView = latest.selectedDay == origin.selectedDay &&
            latest.refreshableSchedule?.key == origin.refreshableSchedule?.key
          if (!screenStarted || sameView) {
            applySavedSchedules()
          }
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (error: Exception) {
        error.cacheReadFailure(screen.value.visibleSchedule != null).record()
      }
    }
  }

  private fun applySavedSchedules() {
    if (!screen.value.hasSession || screen.value.cacheClearing || screen.value.logoutPending) {
      return
    }
    val account = authRepository.currentAccount() ?: return
    if (screen.value.account?.matchesScheduleAccount(account) != true) {
      return
    }
    val activeKeys = scheduleOperations.active(loads.owner).mapNotNull { it.target?.key }.toSet()
    val cache = cacheFor(account) ?: return
    screen.update {
      if (!it.hasSession ||
        it.cacheClearing ||
        it.logoutPending ||
        it.account?.matchesScheduleAccount(account) != true ||
        !account.matchesScheduleAccount(authRepository.currentAccount())
      ) {
        return@update it
      }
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
        academicPeriod = if (updatingVisible) {
          it.academicPeriod
        } else {
          cache.academicPeriod
        },
        observedWeeks = if (updatingVisible) {
          it.observedWeeks
        } else {
          cache.observedWeeks
        },
      )
    }
  }

  private fun hasActiveScheduleRefresh(key: Pair<ScheduleKind, Int>): Boolean =
    scheduleOperations.active(loads.owner).any { it.target?.key == key }

  private fun isCurrentPersonalSync(token: Any): Boolean =
    scheduleOperations.owns(loads.owner, ScheduleTask.SYNC, token, null) &&
      !screen.value.logoutPending && !screen.value.cacheClearing

  private fun synchronizeInBackground(userRequested: Boolean = false) {
    val account = authRepository.currentAccount() ?: return
    val current = screen.value
    if (!current.hasSession ||
      !current.hasSameAccount(account) ||
      authRepository.authorization.value.phase.waitsForUser ||
      !connections.value.online ||
      current.cacheClearing ||
      current.logoutPending ||
      scheduleOperations.syncJob() != null ||
      !ownScheduleRepository.shouldRefreshPersonalSchedule(force = userRequested)
    ) {
      return
    }
    val priority = if (userRequested) {
      NetworkPriority.INTERACTIVE
    } else {
      NetworkPriority.SYNC
    }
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

  private suspend fun runPersonalSynchronization(
    account: AccountIdentity,
    current: ScheduleDisplay,
    syncToken: Any,
    userRequested: Boolean,
  ) {
    if (!canRunPersonalSync(account, syncToken, userRequested)) {
      return
    }
    val personalKey = OwnScheduleUiState(screen.value).personalKey
      ?: OwnScheduleUiState(current).personalKey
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
      publishPersonalSyncCompletion(context, result.personalAvailability)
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
    awaitScheduleResult(
      if (context.userRequested) {
        60_000L
      } else {
        180_000L
      }
    ) {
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
          val hasCached = cacheFor(context.syncAccount())?.scheduleFor(choice.key) != null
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
    val cache = cacheFor(context.syncAccount())
    screen.update {
      val latestOwner = context.syncAccount()
      if (!it.hasSession ||
        it.logoutPending ||
        it.cacheClearing ||
        !context.stillCurrent() ||
        (!it.hasSameAccount(latestOwner) && !it.resolvesStudent(latestOwner))
      ) {
        return@update it
      }
      val status = it.withAccount(latestOwner)
        .copy(
          sync = it.sync.copy(
            preparing = false,
            error = null,
            availability = PersonalScheduleAvailability.AVAILABLE,
          ),
        )
      if (screenStarted && it.visibleSchedule != null) {
        status
      } else {
        val snapshot = cache?.takeIf { candidate ->
          candidate.owner?.matchesScheduleAccount(latestOwner) == true
        } ?: cacheFor(latestOwner)
        if (snapshot == null) {
          status
        } else {
          status.afterSynchronization(snapshot.schedules, screenStarted, latestOwner)
            .copy(academicPeriod = snapshot.academicPeriod, observedWeeks = snapshot.observedWeeks)
        }
      }
    }
  }

  private fun publishPersonalSyncCompletion(
    context: PersonalSyncContext,
    personalAvailability: PersonalScheduleAvailability,
  ) {
    val finalCache = cacheFor(context.syncAccount())
    val confirmedUnavailable =
      personalAvailability == PersonalScheduleAvailability.NO_PERSONAL_SCHEDULE ||
        personalAvailability == PersonalScheduleAvailability.EMPTY_SCHEDULE
    screen.update {
      val latestOwner = context.syncAccount()
      if (!it.hasSession ||
        it.logoutPending ||
        it.cacheClearing ||
        !context.stillCurrent() ||
        (!it.hasSameAccount(latestOwner) && !it.resolvesStudent(latestOwner))
      ) {
        it
      } else if (confirmedUnavailable && context.received.isEmpty()) {
        it.withAccount(latestOwner).copy(
          sync = it.sync.copy(
            preparing = false,
            error = null,
            availability = personalAvailability,
          ),
        )
      } else if (it.sync.preparing && context.unavailable.isEmpty()) {
        it.copy(
          sync = it.sync.copy(
            preparing = false,
            error = "ЭИОС пока не вернула личное расписание.",
            availability = PersonalScheduleAvailability.TEMPORARILY_UNAVAILABLE,
          ),
        )
      } else {
        val snapshot = finalCache?.takeIf { candidate ->
          candidate.owner?.matchesScheduleAccount(latestOwner) == true
        } ?: cacheFor(latestOwner)
        if (snapshot == null) {
          it.copy(sync = it.sync.copy(preparing = false))
        } else {
          it.afterSynchronization(snapshot.schedules, screenStarted, latestOwner).let { updated ->
            updated.copy(
              sync = updated.sync.copy(
                preparing = false,
                availability = if (context.received.isNotEmpty()) {
                  PersonalScheduleAvailability.AVAILABLE
                } else {
                  updated.sync.availability
                },
              ),
            )
          }
        }
      }
    }
    if (context.stillCurrent() && !authRepository.authorization.value.phase.waitsForUser) {
      scheduleOperations.markPersonalScheduleSettled(context.syncAccount())
    }
  }

  private fun handlePersonalSyncFailure(context: PersonalSyncContext, error: Exception): Boolean {
    if (!context.stillCurrent()) {
      return false
    }
    val key = if (context.userRequested) {
      context.unavailable.lastOrNull()
        ?: context.personalKey
        ?: OwnScheduleUiState(screen.value).personalKey
    } else {
      context.personalKey ?: OwnScheduleUiState(screen.value).personalKey
    }
    val hasCached = key != null && (
      cacheFor(context.syncAccount())?.scheduleFor(key) != null ||
        screen.value.visibleSchedule?.choice?.key == key
      )
    val failure = error.failureFor(
      FailedOperation.PERSONAL,
      hasCached,
      authRepository.authorization.value.phase,
    ).record()
    if (failure.recovery != null) {
      return true
    }
    val availability = if (failure.category == NetworkFailureKind.FORBIDDEN) {
      PersonalScheduleAvailability.ACCESS_RESTRICTED
    } else {
      PersonalScheduleAvailability.TEMPORARILY_UNAVAILABLE
    }
    if (key != null && (context.userRequested || key !in context.unavailable)) {
      markRefreshFailed(key, context.syncAccount(), failure.message)
    }
    initialScheduleFailed(failure.message, context.syncAccount(), availability)
    if (!authRepository.authorization.value.phase.waitsForUser) {
      scheduleOperations.markPersonalScheduleSettled(context.syncAccount())
    }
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
          sync = it.sync.copy(
            partial = context.received.isNotEmpty() &&
              (context.unavailable.isNotEmpty() || !completed),
          )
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
    if (context.userRequested && recoveryRequired) {
      dayActions.restoreSessionForRefresh(null, screen.value.selectedDay)
    }
  }

  private fun canPublishSemesterCoverage(
    state: ScheduleDisplay,
    choiceKey: Pair<ScheduleKind, Int>,
    token: Any,
    activeAccount: AccountIdentity,
    cache: LocalScheduleCache,
  ): AccountIdentity? {
    val latestAccount = authRepository.currentAccount() ?: return null
    val valid = state.hasSession &&
      !state.logoutPending &&
      !state.cacheClearing &&
      activeAccount.matchesScheduleAccount(latestAccount) &&
      isCurrentPersonalSync(token) &&
      scheduleOperations.syncCanPublish(choiceKey) &&
      !hasActiveScheduleRefresh(choiceKey) &&
      (state.hasSameAccount(latestAccount) || state.resolvesStudent(latestAccount)) &&
      cache.owner?.matchesScheduleAccount(latestAccount) == true
    return latestAccount.takeIf { valid }
  }

  private fun publishSemesterCoverage(choice: Choice, token: Any, account: AccountIdentity) {
    if (!isCurrentPersonalSync(token) || !scheduleOperations.syncCanPublish(choice.key)) {
      return
    }
    val activeAccount = authRepository.currentAccount()
      ?.takeIf { account.matchesScheduleAccount(it) }
      ?: return
    val cache = cacheFor(activeAccount) ?: return
    val downloaded = cache.scheduleFor(choice.key) ?: return
    screen.update {
      val latestAccount = canPublishSemesterCoverage(it, choice.key, token, activeAccount, cache)
        ?: return@update it
      val shown = it.schedule
      val updated = when {
        shown == null || shown.choice.key != choice.key -> shown

        shown.snapshot.periodKey == downloaded.snapshot.periodKey ->
          shown.withMissingWeeksFrom(downloaded)

        else -> shown
      }
      it.withAccount(latestAccount).copy(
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
    } catch (error: Exception) {
      error.cacheReadFailure(screen.value.visibleSchedule != null).record()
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

  private fun initialScheduleFailed(
    message: String?,
    account: AccountIdentity? = null,
    availability: PersonalScheduleAvailability =
      PersonalScheduleAvailability.TEMPORARILY_UNAVAILABLE,
  ) {
    screen.update {
      val needsInitialError = it.sync.preparing ||
        (it.personalSchedules.isEmpty() && it.refreshableSchedule == null)
      val matchesAccount = account == null ||
        (
          it.hasSameAccount(account) &&
            account.matchesScheduleAccount(authRepository.currentAccount())
          )
      if (needsInitialError && matchesAccount) {
        it.copy(
          sync = it.sync.copy(
            preparing = false,
            error = message ?: "Не удалось загрузить личное расписание.",
            availability = availability,
          ),
        )
      } else {
        it
      }
    }
  }

  fun retryInitialSchedule() {
    val current = screen.value
    if (!dayActions.canRefreshSchedule(current) ||
      current.refreshableSchedule != null ||
      current.personalSyncActive
    ) {
      return
    }
    if (!dayActions.restoreSessionForRefresh(null, screen.value.selectedDay)) {
      synchronizeInBackground(userRequested = true)
    }
  }

  fun cancelPendingRefresh() {
    scheduleOperations.discard(loads.owner)
  }

  private fun onSessionRecovered() {
    val owner = authRepository.currentAccount() ?: return
    if (screen.value.logoutPending) {
      return
    }
    if (screen.value.account?.matchesScheduleAccount(owner) != true) {
      return
    }
    screen.update { it.copy(message = null).withAccount(owner) }
    val destination = loads.destination() ?: return
    if (scheduleOperations.awaits(destination)) {
      resumePendingAction()
    } else if (!externalVisible) {
      synchronizeInBackground()
    }
  }

  private fun resumePendingAction(): Boolean {
    if (!dayActions.canRefreshSchedule(screen.value)) {
      return false
    }
    val destination = loads.destination() ?: return false
    val action = scheduleOperations.take(destination) ?: return false
    when (action.slot) {
      null -> synchronizeInBackground(userRequested = true)

      ScheduleRefreshSlot.DAY -> dayActions.refreshVisibleSchedule(
        action.requestedDay,
        missingDay = true,
      )

      ScheduleRefreshSlot.MANUAL -> dayActions.refreshVisibleSchedule(
        action.requestedDay,
        missingDay = false,
      )
    }
    return true
  }

  fun syncSectionFromNavigation(section: ScheduleSection) {
    val current = screen.value
    if (!current.hasSession || current.logoutPending || current.section == section) {
      return
    }

    if (section != ScheduleSection.OWN) {
      loads.cancelVisible()
    }
    screen.update { it.withNavigationSection(section) }
  }

  fun setExternalVisible(visible: Boolean) {
    externalVisible = visible
    if (visible) {
      loads.cancelVisible()
    }
  }
}
