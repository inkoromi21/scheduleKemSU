package ru.schedulekemsu.app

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
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.schedule.external.ExternalScheduleRepository
import ru.schedulekemsu.app.data.schedule.own.OwnScheduleRepository
import ru.schedulekemsu.app.data.settings.SettingsRepository
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.presentation.schedule.ScheduleDayActions
import ru.schedulekemsu.app.presentation.schedule.ScheduleRefreshSlot
import ru.schedulekemsu.app.presentation.schedule.ScheduleSection
import ru.schedulekemsu.app.presentation.schedule.ScheduleUiState
import ru.schedulekemsu.app.presentation.schedule.ScheduleVisit
import ru.schedulekemsu.app.presentation.schedule.loading.ScheduleLoadState
import ru.schedulekemsu.app.presentation.schedule.loading.readOpeningCache
import ru.schedulekemsu.app.presentation.schedule.operation.ManualScheduleAction
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleAdmission
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleOperations
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleTask
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleWork
import ru.schedulekemsu.app.presentation.schedule.withOpenedSchedule
import ru.schedulekemsu.app.presentation.schedule.withOwnScheduleRestored
import ru.schedulekemsu.app.presentation.schedule.withRefreshWarning

internal class ScheduleViewModel(
  private val scheduleOperations: ScheduleOperations,
  private val authRepository: AuthRepository,
  private val ownScheduleRepository: OwnScheduleRepository,
  private val externalScheduleRepository: ExternalScheduleRepository,
  private val cacheStore: ScheduleCacheStore,
  directoryRepository: DirectoryRepository,
  private val settingsRepository: SettingsRepository,
  private val networkStatus: NetworkStatusProvider,
  private val accountStorageContextProvider: () -> CoroutineContext = { EmptyCoroutineContext },
  private val diagnosticLog: (String) -> Unit = {},
  coroutineScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) : ViewModel(coroutineScope) {
  private val screen = MutableStateFlow(ScheduleUiState())
  private val navigationRequestChannel =
    Channel<Pair<Long, ScheduleNavigationRequest>>(Channel.BUFFERED)
  val navigationRequests: Flow<ScheduleNavigationRequest> = navigationRequestChannel.receiveAsFlow()
    .mapNotNull { (generation, request) ->
      request.takeIf { authRepository.currentAccount()?.sessionGeneration == generation }
    }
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

  private val loads = ScheduleLoadState(screen, scheduleOperations)
  private var nextVisitId = 0L
  private var warmedVisitId: Long? = null
  private val started = MutableStateFlow(false)
  private val screenStarted get() = started.value
  private val connections = networkStatus.connections
    .stateIn(viewModelScope, SharingStarted.Eagerly, networkStatus.current())

  private val networkTriggers = ScheduleNetworkTriggers(
    synchronizeSchedule = { synchronizeInBackground() },
  )

  val dayActions = ScheduleDayActions(
    scope = viewModelScope,
    loads = loads,
    authRepository = authRepository,
    cacheStore = cacheStore,
    directoryRepository = directoryRepository,
    externalScheduleRepository = externalScheduleRepository,
    online = { connections.value.online },
    accountStorageContextProvider = accountStorageContextProvider,
    restoreSessionForRefresh = ::restoreSessionForRefresh,
    retryInitialSchedule = ::retryInitialSchedule,
    warmOpenedSemester = ::warmOpenedSemester,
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
            dayMessages = if (reconnected) emptyMap() else it.dayMessages,
            dayLoadFailures = if (reconnected) emptySet() else it.dayLoadFailures,
          )
        }
        if (!connection.online) {
          loads.cancelTask(ScheduleTask.RECONNECT)
        } else if (reconnected && screen.value.hasSession) {
          scheduleReconnectSync()
        }
      }
    }
  }

  /** Combine lifecycle with admission so either can arrive first without a second startup job. */
  private suspend fun observeAdmission() {
    var previous: ScheduleAdmission? = null
    var visible = false
    var waiting = false
    var startedFor: ScheduleAdmission.Prepared? = null
    combine(scheduleOperations.admission, started, authRepository.state, ::Triple)
      .collect { (access, active, auth) ->
        val changed = access != previous
        val becameVisible = active && !visible
        visible = active
        if (access !is ScheduleAdmission.Prepared) {
          previous = access
          startedFor = null
          if (changed) resetScreen(access)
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
          onSessionRecovered()
        } else if (active && (changed || becameVisible)) {
          applySavedSchedules()
          // Initial disk data came from LocalSessionRestorer. Reconcile only on a later start.
          if (startedFor == access) applyLocalSchedules()
          startedFor = access
          networkTriggers.onScreenStarted()
        } else if (changed && access.synchronize) {
          networkTriggers.onLogin()
        }
      }
  }

  private fun isCurrentAdmission(access: ScheduleAdmission.Prepared, account: AccountIdentity) =
    access.account.matchesScheduleAccount(account) && account == authRepository.currentAccount() &&
      access == scheduleOperations.admission.value

  /** A fast recovery can reach READY before the collector observes the challenge. */
  private fun shouldResume(phase: EiosAuthPhase, waiting: Boolean) = phase == EiosAuthPhase.READY &&
    (waiting || loads.destination()?.let(scheduleOperations::awaits) == true)

  private fun resetScreen(access: ScheduleAdmission) {
    warmedVisitId = null
    val current = screen.value
    val clearing = access == ScheduleAdmission.Clearing
    screen.value = ScheduleUiState(
      offline = !connections.value.online,
      logoutPending = access == ScheduleAdmission.SigningOut,
      cacheClearing = clearing,
      account = current.account.takeIf { clearing },
      hasSession = clearing && current.hasSession,
      selectedDay = if (clearing) current.selectedDay else kemerovoDay(),
      section = if (clearing) current.section else ScheduleSection.OWN,
    )
  }

  private fun installAccount(account: AccountIdentity) {
    warmedVisitId = null
    val snapshot = cacheStore.localCache.value
    val cache = snapshot.takeIf { it.owner?.matchesScheduleAccount(account) == true }
    screen.update { current ->
      val restored = ScheduleUiState(
        hasSession = true,
        account = account,
        offline = !connections.value.online,
        academicPeriod = cache?.academicPeriod,
        observedWeeks = cache?.observedWeeks.orEmpty(),
        selectedDay = if (current.account == account) current.selectedDay else kemerovoDay(),
        section = if (current.account == account) current.section else ScheduleSection.OWN,
      ).withSavedSchedules(cache?.schedules.orEmpty())
      restored.copy(preparingSchedule = restored.personalSchedules.isEmpty())
    }
  }

  private fun scheduleReconnectSync() {
    loads.launchTracked(viewModelScope, ScheduleTask.RECONNECT) { current ->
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
    if (screen.value.selectedDay == day) return
    val opening = screen.value.openedSchedule?.takeIf { it.key in screen.value.openingSchedules }
    cancelScheduleLoadingOperations()
    screen.update { current -> current.withSelectedDay(day) }
    if (opening != null) readOpenedSchedule(opening)
  }

  fun onScreenStarted() {
    started.value = true
  }

  fun onScreenStopped() {
    started.value = false
    loads.cancelTask(ScheduleTask.LOCAL)
    applySavedSchedules()
    networkTriggers.onScreenStopped()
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
    if (!screen.value.hasSession || screen.value.cacheClearing || screen.value.logoutPending) {
      return
    }
    val account = authRepository.currentAccount() ?: return
    if (screen.value.account?.matchesScheduleAccount(account) != true) return
    val activeKeys = scheduleOperations.active(loads.owner).mapNotNull { it.target?.key }.toSet()
    val cache = cacheStore.localCache.value
    if (cache.owner != null && !cache.owner.matchesScheduleAccount(account)) return
    screen.update {
      if (it.account?.matchesScheduleAccount(account) != true) return@update it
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
    if (!dayActions.canRefreshSchedule(current) ||
      current.refreshableSchedule != null ||
      current.personalSyncActive
    ) {
      return
    }
    if (!restoreSessionForRefresh(null, screen.value.selectedDay)) {
      synchronizeInBackground(userRequested = true)
    }
  }

  fun cancelPendingRefresh() {
    scheduleOperations.discard(loads.owner)
  }

  private fun restoreSessionForRefresh(slot: ScheduleRefreshSlot?, day: Int): Boolean {
    if (!authRepository.authorization.value.phase.waitsForUser) return false
    val destination = loads.destination() ?: return true
    if (dayActions.canRefreshSchedule(screen.value)) {
      scheduleOperations.defer(ManualScheduleAction(destination, slot, day))
    }
    return true
  }

  private fun onSessionRecovered() {
    val owner = authRepository.currentAccount() ?: return
    if (screen.value.logoutPending) {
      return
    }
    if (screen.value.account?.matchesScheduleAccount(owner) != true) return
    screen.update { it.copy(message = null).withAccount(owner) }
    val destination = loads.destination() ?: return
    val action = scheduleOperations.take(destination)
    if (action == null) {
      synchronizeInBackground()
      return
    }
    if (!dayActions.canRefreshSchedule(screen.value)) return
    when (action.slot) {
      null -> synchronizeInBackground(userRequested = true)

      ScheduleRefreshSlot.DAY -> dayActions.refreshVisibleSchedule(
        action.requestedDay,
        missingDay = true
      )

      ScheduleRefreshSlot.MANUAL -> dayActions.refreshVisibleSchedule(
        action.requestedDay,
        missingDay = false
      )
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
      dayActions.refreshOpenedIfStale(
        choice,
        table,
        screen.value.scheduleVisit?.selectedDay ?: kemerovoDay()
      )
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
