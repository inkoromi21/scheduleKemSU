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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.schedulekemsu.app.data.auth.LocalSessionRestorer
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.data.profile.ProfileRepository
import ru.schedulekemsu.app.data.settings.SettingsRepository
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
import ru.schedulekemsu.app.ui.state.toAuthUiState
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
  private val composedState = combine(
    screen,
    repository.authorization,
    settingsRepository.theme,
  ) { current, authorization, theme ->
        current.copy(authorization = authorization, themeMode = theme)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, screen.value)
    val appState = composedState.map(ScreenState::toAppUiState).distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, screen.value.toAppUiState())
    val authState = composedState.map(ScreenState::toAuthUiState).distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, screen.value.toAuthUiState())
    val scheduleState = composedState.map(ScreenState::toScheduleUiState).distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, screen.value.toScheduleUiState())
    val searchState = composedState.map(ScreenState::toSearchUiState).distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, screen.value.toSearchUiState())
    val profileState = composedState.map(ScreenState::toProfileUiState).distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, screen.value.toProfileUiState())
    val cacheSettingsState = composedState.map(ScreenState::toCacheSettingsUiState).distinctUntilChanged()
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

    private var pendingPassword: String? = null
    private var interruptedScheduleRequest: (suspend () -> Unit)? = null
    private val operations = Mutex()
    private val scheduleStorage = Mutex()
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
    private var screenStarted = false
    private var cachedSchedules = emptyList<TimeTable>()
    private var cachedAcademicPeriod: AcademicPeriod? = null
    private var cachedObservedWeeks = emptyMap<Int, ObservedAcademicWeek>()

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
        onAccountChanged = { resetAccountLoadingOperations() }
    )

    private val networkTriggers = ScheduleNetworkTriggers(
        synchronizeSchedule = { synchronizeInBackground() },
        refreshProfile = { immediate -> profileController.refreshProfile(immediate = immediate) }
    )

    private val restoration = viewModelScope.launch { restoreStoredSession() }

    init {
        profileController.observeProfileStudies()
        viewModelScope.launch {
            restoration.join()
            var wasWaiting = repository.authorization.value.phase.waitsForUser
            repository.authorization.map { it.phase.waitsForUser }.distinctUntilChanged().collect { waitsForUser ->
                if (wasWaiting && !waitsForUser && connections.value.online) {
                    scheduleSearch.refreshVisibleDirectories()
                }
                wasWaiting = waitsForUser
                if (!waitsForUser && screen.value.section == ScheduleSection.PROFILE && connections.value.online) {
                    profileController.refreshProfile(immediate = true)
                }
            }
        }
        viewModelScope.launch {
            restoration.join()
            var wasOnline = connections.value.online
            connections.collect { connection ->
                screen.update {
                    it.copy(
                        offline = !connection.online,
                        dayMessages = if (!wasOnline && connection.online) emptyMap() else it.dayMessages,
                        dayLoadFailures = if (!wasOnline && connection.online) emptySet() else it.dayLoadFailures
                    )
                }
                if (!wasOnline && connection.online && screen.value.hasSession) {
                    scheduleSearch.refreshVisibleDirectories()
                    loads.sync.activeJobs().forEach { it.join() }
                    networkTriggers.onReconnect(
                        online = connections.value.online,
                        hasSession = screen.value.hasSession,
                        section = screen.value.section
                    )
                }
                wasOnline = connection.online
            }
        }
    }

    private suspend fun restoreStoredSession() {
        var message: String? = null
        var storageUnavailable = false
        var savedSubgroups = emptyMap<Int, Int>()
        var observedWeeks = emptyMap<Int, ObservedAcademicWeek>()
        try {
      localSessionRestorer.restoreLocalData()?.let { restored ->
                if (screen.value.hasSession && !screen.value.hasSameAccount(restored.session) &&
                    !screen.value.resolvesStudent(restored.session)
                ) resetAccountLoadingOperations()
                savedSubgroups = restored.selectedSubgroups
                cachedSchedules = restored.schedules
                cachedAcademicPeriod = restored.academicPeriod
                observedWeeks = restored.observedWeeks
                cachedObservedWeeks = observedWeeks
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
        val account = repository.session
        if (account == null && screen.value.hasSession) resetAccountLoadingOperations()
        val cachedProfile = repository.cachedProfile()
        screen.update {
            it.withAccount(account).copy(
                ready = true, hasSession = account != null, offline = !connections.value.online,
                authStorageUnavailable = storageUnavailable, message = message,
                academicPeriod = cachedAcademicPeriod, savedSubgroups = savedSubgroups,
                observedWeeks = observedWeeks, profile = cachedProfile
            )
                .withSavedSchedules(cachedSchedules)
                .let { restored ->
                    restored.copy(preparingSchedule = restored.hasSession && restored.personalSchedules.isEmpty())
                }
        }
    }

    fun retrySessionRestore() = runOperation {
        restoreStoredSession()
        synchronizeInBackground()
        profileController.refreshProfile()
    }

    fun onScreenStarted() {
        if (screenStarted) return
        screenStarted = true
        profileController.applySavedProfile()
        applySavedSchedules()
        applyLocalSchedules()
        networkTriggers.onScreenStarted()
    }

    fun onScreenStopped() {
        screenStarted = false
        profileController.applySavedProfile()
        applySavedSchedules()
        applyLocalSchedules()
        networkTriggers.onScreenStopped()
    }

    private fun applyLocalSchedules() {
        if (!screen.value.ready || screen.value.cacheClearing || screen.value.logoutPending) return
        localApplication?.cancel()
        val account = repository.session ?: return
        val origin = screen.value
    localApplication = viewModelScope.launch(accountStorageContextProvider()) {
            try {
                scheduleStorage.withLock {
                    val schedules = repository.mergeLocalSchedules(cachedSchedules) {
                        val current = screen.value
                        (cachedSchedules.map { it.choice } + current.saved.map { it.choice } +
                            current.scheduleHistory.mapNotNull { it.choice ?: it.table?.choice } +
                            listOfNotNull(current.refreshableSchedule)).distinctBy { it.key }
                    }
                    val calendar = repository.readLocalAcademicCalendar()
                    val currentAccount = repository.session
                    coroutineContext.ensureActive()
                    if (currentAccount?.login != account.login || currentAccount.role != account.role ||
                        currentAccount.teacherName != account.teacherName || screen.value.logoutPending || screen.value.cacheClearing
                    ) return@withLock
                    cachedSchedules = schedules
                    cachedAcademicPeriod = calendar.period
                    cachedObservedWeeks = calendar.observedWeeks
                    val latest = screen.value
                    if (!screenStarted || (latest.scheduleVisit == origin.scheduleVisit &&
                            latest.refreshableSchedule?.key == origin.refreshableSchedule?.key)
                    ) applySavedSchedules()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Retain the displayed versions when local storage is unavailable.
            }
        }
    }

    private fun applySavedSchedules() {
        if (!screen.value.ready || screen.value.cacheClearing || screen.value.logoutPending) return
        val account = repository.session
        if (!screen.value.hasSameAccount(account)) {
            if (screen.value.hasSession && !screen.value.resolvesStudent(account)) resetAccountLoadingOperations()
            screen.update { it.withAccount(account) }
        }
        val activeKeys = scheduleRefreshRequests.keys().map { it.scheduleKey }.toSet()
        screen.update {
            val displayed = listOfNotNull(it.schedule) + it.saved
            val available = cachedSchedules.mapNotNull { table ->
                if (table.choice.key in activeKeys) displayed.firstOrNull { old -> old.choice.key == table.choice.key }
                else table
            }
            val updatingVisible = it.refreshableSchedule?.key in activeKeys
            it.withAccount(account).withSavedSchedules(available).copy(
                academicPeriod = if (updatingVisible) it.academicPeriod else cachedAcademicPeriod,
                observedWeeks = if (updatingVisible) it.observedWeeks else cachedObservedWeeks
            )
        }
    }

    private fun resetAccountLoadingOperations() {
        scheduleSearch.cancelDirectories()
        interruptedScheduleRequest = null
        warmedVisitId = null
        loads.cancelAll()
        val previousWrites = subgroupWrites.values.toList()
        subgroupWrites.clear()
        previousWrites.forEach { it.cancel() }
        cachedSchedules = emptyList()
        cachedAcademicPeriod = null
        cachedObservedWeeks = emptyMap()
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

    private fun isCurrentPersonalSync(token: Any): Boolean = loads.sync.isOwner(Unit, token) &&
        !screen.value.logoutPending && !screen.value.cacheClearing

    private fun synchronizeInBackground(userRequested: Boolean = false) {
        if (!restoration.isCompleted) {
            viewModelScope.launch {
                restoration.join()
                if (screenStarted) synchronizeInBackground(userRequested)
            }
            return
        }
        val account = repository.session ?: return
        val current = screen.value
        if (!current.hasSession || !current.hasSameAccount(account) || current.cacheClearing ||
            current.logoutPending || loads.sync.contains(Unit)
        ) return
        val priority = if (userRequested) NetworkPriority.INTERACTIVE else NetworkPriority.SYNC
        val syncToken = Any()
        val job = viewModelScope.launch(
      NetworkWork(priority, NetworkOperation.PERSONAL_SCHEDULE) + accountStorageContextProvider(),
            start = CoroutineStart.LAZY
        ) {
            if (!isCurrentPersonalSync(syncToken) || !account.matchesScheduleAccount(repository.session) ||
                repository.authorization.value.phase.waitsForUser || !connections.value.online ||
                (!userRequested && !repository.shouldRefreshPersonalSchedule(cachedSchedules))
            ) return@launch
            val received = mutableSetOf<Pair<ScheduleKind, Int>>()
            val unavailable = mutableSetOf<Pair<ScheduleKind, Int>>()
            var completed = false
            var recoveryRequired = false
            val personalKey = current.schedule?.takeIf { it.snapshot.personal }?.choice?.key
                ?: current.personalSchedules.firstOrNull()?.choice?.key
            val stillCurrent = {
                isCurrentPersonalSync(syncToken) && account.matchesScheduleAccount(repository.session)
            }
            fun syncAccount(): Session = repository.session?.takeIf { account.matchesScheduleAccount(it) } ?: account
            try {
                val result = awaitScheduleResult(if (userRequested) 60_000L else 180_000L) {
                    repository.synchronizeSchedules(
                        cached = cachedSchedules,
                        stillCurrent = stillCurrent,
                        persist = { fresh, current ->
                            saveSchedules(fresh) { current() && fresh.all { loads.syncCanPublish(it.choice.key) } }
                        },
                        onUnavailable = { choice, error ->
                            unavailable += choice.key
                            if (userRequested) throw error
                            val failure = error.failureFor(FailedOperation.PERSONAL,
                                cachedSchedules.any { it.choice.key == choice.key }, repository.authorization.value.phase).record()
                            if (stillCurrent()) {
                                markRefreshFailed(choice.key, syncAccount(), failure.message)
                                initialScheduleFailed(failure.message, syncAccount())
                            }
                        },
                        onSemester = { choice -> publishSemesterCoverage(choice, syncToken, syncAccount()) },
                        onTable = { table ->
                            if (stillCurrent() && loads.syncCanPublish(table.choice.key)) {
                                received += table.choice.key
                                val owner = syncAccount()
                                screen.update {
                                    if (!it.hasSameAccount(owner) && !it.resolvesStudent(owner)) it
                                    else it.withAccount(owner).withRefreshWarning(table.choice.key, null)
                                }
                                updateAcademicPeriod(apply = false, account = syncAccount(), current = stillCurrent)
                                screen.update {
                                    if (it.logoutPending || it.cacheClearing ||
                                        !stillCurrent() || !it.hasSameAccount(syncAccount())
                                    ) return@update it
                                    val status = it.copy(preparingSchedule = false, personalScheduleError = null)
                                    if (screenStarted && it.visibleSchedule != null) status
                                    else status.afterSynchronization(cachedSchedules, screenStarted, syncAccount())
                                        .copy(academicPeriod = cachedAcademicPeriod, observedWeeks = cachedObservedWeeks)
                                }
                            }
                        }
                    )
                }
                received += result.received
                unavailable += result.unavailable
                completed = result.completed
                screen.update {
                    if (!stillCurrent() || !it.hasSameAccount(syncAccount())) it
                    else if (it.preparingSchedule && unavailable.isEmpty()) it.copy(personalScheduleError = "ЭИОС пока не вернула личное расписание.")
                    else it.afterSynchronization(cachedSchedules, screenStarted, syncAccount())
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                coroutineContext.ensureActive()
                if (stillCurrent()) {
                    val key = if (userRequested) unavailable.lastOrNull() ?: personalKey else personalKey
                    val failure = error.failureFor(FailedOperation.PERSONAL, key != null &&
                        cachedSchedules.any { it.choice.key == key }, repository.authorization.value.phase).record()
                    recoveryRequired = failure.recovery != null
                    if (!recoveryRequired) {
                        if (key != null && key !in received && (userRequested || key !in unavailable)) {
                            markRefreshFailed(key, syncAccount(), failure.message)
                        }
                        initialScheduleFailed(failure.message, syncAccount())
                    }
                }
            } finally {
                screen.update {
                    if (it.logoutPending || !stillCurrent() || !it.hasSameAccount(syncAccount())) it
                    else it.copy(partialScheduleUpdate = received.isNotEmpty() &&
                        (unavailable.isNotEmpty() || !completed))
                }
            }
            if (stillCurrent()) {
                refreshPrivateCache(syncAccount())
                if (!stillCurrent()) return@launch
                updateAcademicPeriod(apply = !screenStarted, account = syncAccount(), current = stillCurrent)
                if (stillCurrent() && !screenStarted) applySavedSchedules()
            }
            if (!stillCurrent()) return@launch
            if (userRequested && recoveryRequired && restoreSessionForRefresh { synchronizeInBackground(userRequested = true) }) return@launch
            networkTriggers.onScheduleSynchronized()
        }
        loads.startSync(syncToken, job)
    }

    private fun publishSemesterCoverage(
        choice: Choice, token: Any? = null, account: Session? = null, visit: ScheduleVisit? = null
    ) {
        if (token != null && (!isCurrentPersonalSync(token) || !loads.syncCanPublish(choice.key))) return
        val downloaded = cachedSchedules.firstOrNull { it.choice.key == choice.key } ?: return
        val active = hasActiveScheduleRefresh(choice.key)
        screen.update {
            if (it.logoutPending || it.cacheClearing || (account != null && !it.hasSameAccount(account)) ||
                (visit != null && it.scheduleVisit?.id != visit.id) || active
            ) return@update it
            val shown = it.schedule
            val updated = when {
                shown == null || shown.choice.key != choice.key -> shown
                shown.snapshot.periodKey == downloaded.snapshot.periodKey -> shown.withMissingWeeksFrom(downloaded)
                it.openedSchedule?.key == choice.key -> downloaded
                else -> shown
            }
            it.copy(schedule = updated, saved = (listOf(downloaded) + it.saved).distinctBy { table -> table.choice.key })
        }
    }

    private suspend fun updateAcademicPeriod(apply: Boolean, account: Session? = null, current: () -> Boolean = { true }) {
        val currentAccount = account ?: repository.session ?: return
        try {
            val calendar = repository.readLocalAcademicCalendar()
            val latestAccount = repository.session
            if (!current() || latestAccount?.login != currentAccount.login || latestAccount.role != currentAccount.role ||
                latestAccount.teacherName != currentAccount.teacherName || screen.value.logoutPending ||
                screen.value.cacheClearing
            ) return
            cachedAcademicPeriod = calendar.period
            cachedObservedWeeks = calendar.observedWeeks
            screen.update {
                if (!it.hasSession || it.logoutPending || it.cacheClearing || !it.hasSameAccount(currentAccount) ||
                    !currentAccount.matchesScheduleAccount(repository.session)
                ) it
                else if (apply && (!screenStarted || it.visibleSchedule == null))
                    it.copy(academicPeriod = cachedAcademicPeriod, observedWeeks = cachedObservedWeeks)
                else it
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep the last known calendar if local storage is unavailable.
        }
    }

    private fun markRefreshFailed(key: Pair<ScheduleKind, Int>, account: Session, warning: String) = screen.update {
        if (!loads.syncCanPublish(key) || it.logoutPending ||
            (!it.hasSameAccount(account) || !account.matchesScheduleAccount(repository.session))
        ) it
        else it.withRefreshWarning(key, warning)
    }

    private suspend fun refreshPrivateCache(account: Session? = null) {
        val session = account ?: repository.session ?: return
        try {
            scheduleStorage.withLock {
                if (screen.value.logoutPending || screen.value.cacheClearing ||
                    !screen.value.hasSameAccount(session) || !session.matchesScheduleAccount(repository.session) ||
                    repository.session?.login != session.login
                ) return@withLock
                val refreshed = repository.refreshLocalSchedules(session.login, cachedSchedules)
                if (session.matchesScheduleAccount(repository.session) && screen.value.hasSameAccount(session) &&
                    !screen.value.cacheClearing && !screen.value.logoutPending
                ) cachedSchedules = refreshed
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep the data already available in memory.
        }
    }

    private fun initialScheduleFailed(message: String?, account: Session? = null) = screen.update {
        if ((it.preparingSchedule || it.personalSchedules.isEmpty() && it.refreshableSchedule == null) &&
            (account == null || (it.hasSameAccount(account) && account.matchesScheduleAccount(repository.session)))
        )
            it.copy(personalScheduleError = message ?: "Не удалось загрузить личное расписание.")
        else it
    }

    fun retryInitialSchedule() {
        val current = screen.value
        if (!canRefreshSchedule(current) || current.refreshableSchedule != null || current.personalSyncActive) return
        if (!restoreSessionForRefresh { synchronizeInBackground(userRequested = true) }) {
            synchronizeInBackground(userRequested = true)
        }
    }

    private suspend fun saveSchedules(
        fresh: List<TimeTable>,
        stillCurrent: () -> Boolean = { true }
    ): List<TimeTable> = scheduleStorage.withLock {
        if (fresh.isEmpty() || !stillCurrent()) return@withLock emptyList()
        val updated = repository.saveSchedules(
            fresh, stillCurrent,
            canWrite = { !screen.value.logoutPending && !screen.value.cacheClearing }
        )
        if (updated.isNotEmpty() && stillCurrent() && !screen.value.logoutPending && !screen.value.cacheClearing) {
            cachedSchedules = (updated + cachedSchedules).distinctBy { it.choice.key }
            updated
        } else emptyList()
    }

    fun setLogin(login: String) = screen.update { it.copy(login = login) }

    fun login(password: String) {
        val current = screen.value
        val login = current.login.trim()
        if (current.hasSession || current.authStorageUnavailable || current.pendingLogin != null ||
            login.isEmpty() || password.isEmpty()
        ) return
        runOperation {
            val session = repository.login(login, password)
            if (session == null) {
                pendingPassword = password
                screen.update { it.copy(pendingLogin = login, codeError = null, codeExpired = false) }
            } else {
                finishLogin(session)
            }
        }
    }

    fun confirm(code: String) {
        val login = screen.value.pendingLogin ?: return
        val password = pendingPassword ?: return
        val trimmed = code.trim()
        if (trimmed.isEmpty() || screen.value.codeExpired) return
        runCodeOperation {
            val session = try {
                repository.confirm(login, trimmed, password)
            } catch (error: AuthStorageUnavailable) {
                clearPendingLogin()
                throw error
            }
            finishLogin(session)
        }
    }

    fun confirmRecovery(code: String) {
        val trimmed = code.trim()
        if (!screen.value.recoveryDialogVisible || screen.value.codeExpired || trimmed.isEmpty() ||
            repository.authorization.value.phase != EiosAuthPhase.CODE_REQUIRED
        ) return
        runCodeOperation {
            finishRecovery(repository.confirmRecovery(trimmed))
        }
    }

    fun resendCode() {
        if (repository.authorization.value.resendSecondsRemaining > 0) return
        val login = screen.value.pendingLogin ?: return
        val password = pendingPassword ?: return
        runCodeOperation {
            val session = repository.login(login, password)
            if (session != null) finishLogin(session)
            else screen.update { it.copy(codeExpired = false) }
        }
    }

    fun requestRecoveryCode() {
        val authorization = repository.authorization.value
        if (!screen.value.recoveryDialogVisible || authorization.phase != EiosAuthPhase.CODE_REQUIRED ||
            authorization.resendSecondsRemaining > 0
        ) return
        runCodeOperation { sendRecoveryCode() }
    }

    private suspend fun sendRecoveryCode() {
        val session = try {
            repository.requestRecoveryCode()
        } catch (error: EiosAuthFailure) {
            if (repository.authorization.value.phase != EiosAuthPhase.PASSWORD_REQUIRED) throw error
            openPasswordDialog()
            return
        }
        if (session == null) requireRecoveryCode() else finishRecovery(session)
    }

    private fun requireRecoveryCode() = screen.update {
        it.copy(
            recoveryDialogVisible = true, passwordDialogVisible = false,
            codeError = null, codeExpired = false
        )
    }

    fun closeRecoveryDialog() = screen.update {
        if (it.busy) it else it.copy(recoveryDialogVisible = false)
    }

    private fun canRefreshSchedule(state: ScreenState): Boolean =
        state.hasSession && state.section == ScheduleSection.OWN && !state.scheduleSearchVisible &&
            !state.busy && !state.cacheClearing && !state.logoutPending && connections.value.online

    private fun restoreSessionForRefresh(resume: suspend () -> Unit): Boolean {
        val auth = repository.authorization.value
        if (!auth.phase.waitsForUser) return false
        val current = screen.value
        if (!canRefreshSchedule(current) || current.recoveryDialogVisible || current.passwordDialogVisible) return true
        val owner = repository.session ?: return true
        interruptedScheduleRequest = {
            val latest = screen.value
            if (owner.matchesScheduleAccount(repository.session) && latest.section == current.section &&
                latest.scheduleVisit?.id == current.scheduleVisit?.id &&
                latest.refreshableSchedule?.key == current.refreshableSchedule?.key
            ) resume()
        }
        when (auth.phase) {
            EiosAuthPhase.CODE_REQUIRED -> screen.update { it.copy(recoveryDialogVisible = true, message = null) }
            EiosAuthPhase.PASSWORD_REQUIRED -> openPasswordDialog()
            EiosAuthPhase.RECOVERY_REQUIRED -> runOperation {
                try {
                    sendRecoveryCode()
                } catch (error: EiosAuthFailure) {
                    val warning = error.authNotice()
                    screen.update {
                        if (!owner.matchesScheduleAccount(repository.session) || it.logoutPending ||
                            it.scheduleVisit?.id != current.scheduleVisit?.id || it.section != current.section ||
                            it.refreshableSchedule?.key != current.refreshableSchedule?.key
                        ) it else it.copy(message = warning)
                    }
                }
            }
            else -> Unit
        }
        return true
    }

    private fun openPasswordDialog() = screen.update {
        if (repository.authorization.value.phase == EiosAuthPhase.PASSWORD_REQUIRED) {
            it.copy(passwordDialogVisible = true, recoveryDialogVisible = false, message = null)
        } else it
    }

    fun closePasswordDialog() = screen.update {
        if (it.busy) it else it.copy(passwordDialogVisible = false, message = null)
    }

    fun submitNewPassword(password: String) {
        if (password.isEmpty() || !screen.value.passwordDialogVisible) return
        runOperation {
            val session = repository.replacePassword(password)
            if (session == null) requireRecoveryCode() else finishRecovery(session)
        }
    }

    private suspend fun finishRecovery(session: Session) {
        if (!screen.value.hasSameAccount(session)) {
            if (!screen.value.resolvesStudent(session)) resetAccountLoadingOperations()
            screen.update { it.withAccount(session) }
        }
        screen.update {
            it.copy(
                recoveryDialogVisible = false, passwordDialogVisible = false, message = null,
                codeError = null, codeExpired = false
            )
                .withAccount(session)
        }
        val resume = interruptedScheduleRequest
        interruptedScheduleRequest = null
        if (resume != null) resume() else {
            synchronizeInBackground()
            profileController.refreshProfile()
        }
    }

    private fun runCodeOperation(action: suspend () -> Unit) = runOperation {
        screen.update { it.copy(codeError = null) }
        try {
            action()
        } catch (error: EiosAuthFailure) {
            if (error.problem == EiosAuthProblem.CODE_EXPIRED) screen.update { it.copy(codeExpired = true) }
            screen.update { it.copy(codeError = error.authNotice()) }
        } catch (error: AuthStorageUnavailable) {
            if (screen.value.pendingLogin != null || screen.value.recoveryDialogVisible) {
                screen.update { it.copy(codeError = error.message) }
            } else throw error
        } catch (error: EiosError) {
            if (error is EiosRecoveryCodeRequired) throw error
            if (screen.value.pendingLogin != null || screen.value.recoveryDialogVisible) {
                screen.update { it.copy(codeError = error.authNotice()) }
            } else throw error
        }
    }

    fun cancelCode() = runOperation {
        repository.cancelLogin()
        clearPendingLogin()
    }

    private fun clearPendingLogin() {
        pendingPassword = null
        screen.update { it.copy(pendingLogin = null, message = null, codeError = null, codeExpired = false) }
    }

    private suspend fun finishLogin(session: Session) {
        resetAccountLoadingOperations()
        pendingPassword = null
        repository.discardCachedProfile()
        val savedSubgroups = try {
      settingsRepository.selectedSubgroups()
        } catch (_: AuthStorageUnavailable) {
            emptyMap()
        }
        screen.update {
            it.copy(
                hasSession = true, preparingSchedule = true, login = "", pendingLogin = null, section = ScheduleSection.OWN,
                message = null, codeError = null, codeExpired = false,
                profile = null, profileStudies = null, profileStudiesLoading = false,
                profileLoading = false, profileCacheReading = false, pendingProfileParts = emptySet(),
                profileMessage = null, profileRetryable = false,
                savedSubgroups = savedSubgroups
            )
                .withAccount(session)
                .withSavedSchedules(cachedSchedules)
        }
        networkTriggers.onLogin()
    }

    fun logout() {
        val current = screen.value
        if (logoutJob?.isActive == true || (!current.hasSession && !current.logoutPending)) return
        val foreground = accountOperation
        val loadingJobs = loads.cancelAll()
        warmedVisitId = null
        val pendingSubgroups = subgroupWrites.values.toList()
        val requests = loadingJobs + scheduleSearch.cancelDirectories() +
            profileController.activeRequests() + listOfNotNull(cacheCleanup, cacheMeasurement)
        participantLookup?.cancel()
        localApplication?.cancel()
        screen.value = ScreenState(ready = true, busy = true, logoutPending = true)
        foreground?.cancel()
        requests.forEach { it.cancel() }
        pendingPassword = null
        interruptedScheduleRequest = null
        cachedSchedules = emptyList()
        repository.discardCachedProfile()
        logoutJob = viewModelScope.launch {
            try {
                foreground?.join()
                requests.forEach { it.join() }
                pendingSubgroups.forEach { it.join() }
                operations.withLock { repository.logout() }
                cachedSchedules = emptyList()
                screen.value = ScreenState(ready = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                screen.value = ScreenState(
                    ready = true, logoutPending = true,
                    message = "Не удалось удалить данные аккаунта. Повторите выход."
                )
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
                        scheduleStorage.withLock {
                            try {
                settingsRepository.clearCachedData(account.login)
                            } finally {
                                cachedSchedules = emptyList()
                                cachedAcademicPeriod = null
                                cachedObservedWeeks = emptyMap()
                                interruptedScheduleRequest = null
                                if (!screen.value.logoutPending) screen.update {
                                    it.copy(saved = emptyList(), schedule = null, openedSchedule = null,
                                        scheduleHistory = emptyList(), scheduleVisit = null, directories = emptyMap(),
                                        directoryLoading = emptySet(), directoryErrors = emptyMap(),
                                        academicPeriod = null, observedWeeks = emptyMap(),
                                        profile = null, profileStudies = null, profileStudiesLoading = false,
                                        profileLoading = false, profileCacheReading = false, pendingProfileParts = emptySet(),
                                        profileMessage = null, profileRetryable = false,
                                        refreshMessages = emptyMap(), dayMessages = emptyMap(),
                                        refreshErrors = emptySet(), manualRefreshes = emptyMap(), openingSchedules = emptySet(),
                                        dayLoadFailures = emptySet(), dayLoads = emptyMap(),
                                        partialScheduleUpdate = false,
                                        personalSyncActive = false, personalSyncOwner = null, cacheUsage = null)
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
        if (screen.value.openedSchedule == null) return
        cancelScheduleLoadingOperations()
        screen.update { it.withClosedSchedule(cachedSchedules) }
    }

    fun returnToOwnSchedule() {
        cancelScheduleLoadingOperations()
        screen.update { it.withOwnScheduleRestored(cachedSchedules) }
    }

    fun updateScheduleVisitDay(visitId: Long, day: Int) {
        screen.update { it.withScheduleVisitDay(visitId, day) }
    }

    fun chooseSearchResult(choice: Choice, day: Int) {
        val current = screen.value
        if (!current.showScheduleSearch) return
        val catalog = when (choice.kind) {
            ScheduleKind.TEACHER -> Catalog.TEACHERS
            ScheduleKind.GROUP -> Catalog.GROUPS
            else -> return
        }
        if (current.directories[catalog]?.any { it.choice.key == choice.key } == true) navigateToSchedule(choice, day)
    }

    fun saveProfileSubgroup(groupId: Int, subgroupId: Int?) {
        val current = screen.value
        val account = repository.session ?: return
        if (current.cacheClearing || current.accountType != AccountType.STUDENT || account.role != AccountType.STUDENT ||
            !current.hasSession || current.logoutPending || groupId in subgroupWrites) return
        val group = current.personalSchedules.singleOrNull { it.choice.id == groupId } ?: return
        if (subgroupId != null && subgroupId !in group.subgroupNamesById) return
    val job = viewModelScope.launch(accountStorageContextProvider(), start = CoroutineStart.LAZY) {
            screen.update { it.copy(subgroupWrites = it.subgroupWrites + groupId, subgroupMessage = null) }
            try {
                scheduleStorage.withLock {
                    if (!account.matchesScheduleAccount(repository.session)) return@withLock
          val savedSubgroups = settingsRepository.saveSelectedSubgroup(groupId, subgroupId)
                    screen.update {
                        if (it.logoutPending || !it.hasSameAccount(account) || !account.matchesScheduleAccount(repository.session)) it
                        else it.copy(
                            savedSubgroups = savedSubgroups,
                            subgroupMessage = "Выбор подгруппы сохранён."
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                screen.update {
                    if (it.logoutPending || !it.hasSameAccount(account)) it
                    else it.copy(subgroupMessage = "Не удалось сохранить подгруппу. Попробуйте ещё раз.")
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
        if (origin.visibleSchedule?.choice?.key != source.key || origin.logoutPending ||
            kind == ScheduleKind.ROOM || kind == source.kind
        ) return
        val account = repository.session ?: return
        participantLookup?.cancel()
        participantLookup = viewModelScope.launch {
            val choices = try {
                scheduleSearch.lookupParticipant(kind) {
                    repository.relatedSchedules(name, kind, origin.saved + cachedSchedules)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
            val current = screen.value
            coroutineContext.ensureActive()
            if (!account.matchesScheduleAccount(repository.session) || !current.hasSameAccount(account) ||
                current.logoutPending || current.scheduleSearchVisible || current.section != origin.section ||
                current.scheduleVisit != origin.scheduleVisit || current.visibleSchedule?.choice?.key != source.key
            ) return@launch
            val target = choices.singleOrNull()
            if (target != null) {
                navigateToSchedule(target, day)
            } else {
                screen.update { it.copy(message = "Не удалось однозначно определить расписание для «$name».") }
            }
        }
    }

    private fun navigateToSchedule(choice: Choice, day: Int? = null) {
        val current = screen.value
        if (!current.hasSession || current.cacheClearing || current.logoutPending) return
        cancelScheduleLoadingOperations()
        val history = current.scheduleHistoryForVisit(day)
        val visit = ScheduleVisit(++nextVisitId, day ?: kemerovoDay())
        val snapshot = (current.saved + cachedSchedules).firstOrNull { it.choice.key == choice.key }
        screen.update { it.withOpenedSchedule(choice, snapshot, visit, history) }
        readOpenedSchedule(choice)
    }

    fun ensureScheduleDay(choice: Choice, selectedDay: Int, retry: Boolean = false) {
        val current = screen.value
        val key = choice.key
        if (!current.hasSession || current.section != ScheduleSection.OWN || current.scheduleSearchVisible ||
            current.cacheClearing || current.logoutPending || current.refreshableSchedule?.key != key ||
            !current.hasSameAccount(repository.session)
        ) return
        val target = ScheduleDayRequest(key, mondayOf(selectedDay))
        if (current.visibleSchedule?.dayDataOn(selectedDay, current.academicCalendar) != null) {
            if (current.openedSchedule?.key == key) warmOpenedSemester(choice, selectedDay)
            return
        }
        if (key in current.openingSchedules || current.dayLoads[key] == target ||
            current.manualRefreshes[key] == target
        ) return
        val cached = cachedSchedules.firstOrNull { it.choice.key == key }
        val cachedCalendar = LocalAcademicCalendar(cachedAcademicPeriod, cachedObservedWeeks)
        if (cached?.dayDataOn(selectedDay, cachedCalendar) != null) {
            screen.update {
                it.copy(schedule = cached, academicPeriod = cachedAcademicPeriod, observedWeeks = cachedObservedWeeks)
            }
            return
        }
        if (!connections.value.online || repository.authorization.value.phase.waitsForUser ||
            (!retry && target in current.dayLoadFailures)
        ) return
        requestScheduleRefresh(choice, selectedDay, missingDay = target, userRequested = retry)
    }

    fun refreshVisibleSchedule(selectedDay: Int, missingDay: Boolean) {
        val current = screen.value
        if (!canRefreshSchedule(current)) return
        val choice = current.refreshableSchedule ?: return retryInitialSchedule()
        val refresh: () -> Unit = {
            if (missingDay) ensureScheduleDay(choice, selectedDay, retry = true)
            else requestScheduleRefresh(choice, selectedDay)
        }
        if (!restoreSessionForRefresh { refresh() }) refresh()
    }

    private fun requestScheduleRefresh(
        choice: Choice, selectedDay: Int, missingDay: ScheduleDayRequest? = null,
        userRequested: Boolean = missingDay == null
    ) {
        val current = screen.value
        val key = choice.key
        val target = ScheduleDayRequest(key, mondayOf(selectedDay))
        if (!current.hasSession || !current.hasSameAccount(repository.session) || !connections.value.online ||
            current.cacheClearing || current.logoutPending || current.refreshableSchedule?.key != key
        ) return
        val account = repository.session ?: return
        val slot = if (missingDay == null) ScheduleRefreshSlot.MANUAL else ScheduleRefreshSlot.DAY
        val slotKey = ScheduleRefreshSlotKey(key, slot)
        if (missingDay == null && (current.dayLoads[key] == target ||
                (scheduleRefreshRequests.contains(slotKey) && (current.manualRefreshes[key] ?: target) == target))
        ) return
        val knownPersonal = (listOfNotNull(current.visibleSchedule) + current.saved + cachedSchedules)
            .any { it.choice.key == key && it.snapshot.personal }
        val visit = current.scheduleVisit
        val requestOwner = current.section
        val requestToken = Any()
        fun isCurrent() = loads.ownsRefresh(
            slotKey, requestToken, account, repository.session, requestOwner, visit?.id
        )
        val failedOperation = when {
            missingDay != null -> FailedOperation.DAY
            knownPersonal -> FailedOperation.PERSONAL
            choice.kind == ScheduleKind.TEACHER -> FailedOperation.TEACHER
            else -> FailedOperation.GROUP
        }
        val operation = if (knownPersonal) NetworkOperation.PERSONAL_SCHEDULE else null
        val job = viewModelScope.launch(
      NetworkWork(NetworkPriority.INTERACTIVE, operation) + accountStorageContextProvider(),
      start = CoroutineStart.LAZY,
        ) {
            if (!isCurrent()) return@launch
            localApplication?.cancel()
            try {
                val table = awaitScheduleResult(if (!userRequested && missingDay == null) 180_000L else 60_000L) {
                    val loaded = repository.loadRequestedSchedule(choice, knownPersonal, selectedDay)
                    if (isCurrent()) {
                        if (saveSchedules(listOf(loaded), ::isCurrent).isEmpty()) throw EiosTransientFailure()
                        if (isCurrent()) updateAcademicPeriod(apply = false, account = account, current = ::isCurrent)
                    }
                    loaded
                }
                if (!isCurrent()) return@launch
                val cached = cachedSchedules.firstOrNull { it.choice.key == key }
                val calendar = LocalAcademicCalendar(cachedAcademicPeriod, cachedObservedWeeks)
                val freshDay = table.dayDataOn(selectedDay, calendar)
                val cachedDay = cached?.dayDataOn(selectedDay, calendar)

                val saved = when {
                    cachedDay != null -> cached ?: table
                    freshDay != null -> table
                    else -> cached ?: table
                }

        diagnosticLog(
          "SCHEDULE_DISPLAY kind=${choice.kind} " +
            "freshAvailable=${freshDay != null} " +
            "cachedAvailable=${cachedDay != null} " +
            "directAvailable=${freshDay != null} " +
            "selectedDay=$selectedDay targetMonday=${mondayOf(selectedDay)} " +
            "slot=$slot userRequested=$userRequested " +
            "weekCount=${table.snapshot.weekIds.size}",
        )
                screen.update {
                    if (!isCurrent()) it
                    else it.copy(
                        schedule = saved,
                        saved = (listOf(saved) + it.saved).distinctBy { table -> table.choice.key },
                        scheduleHistory = it.scheduleHistory.map { entry ->
                            if ((entry.choice ?: entry.table?.choice)?.key == key) entry.copy(table = saved) else entry
                        },
                        academicPeriod = cachedAcademicPeriod,
                        observedWeeks = cachedObservedWeeks,
                    ).let { updated ->
                        val result = if (missingDay == null) updated.withRefreshWarning(key, null) else updated
                        if (saved.dayDataOn(selectedDay, calendar) != null) result.withDayResult(target, null)
                        else result.withDayResult(target, "ЭИОС не вернула расписание на выбранную дату.")
                    }
                }
                networkTriggers.onManualScheduleRefreshFinished()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                coroutineContext.ensureActive()
                if (!isCurrent()) return@launch
                val failure = error.failureFor(failedOperation, screen.value.visibleSchedule != null,
                    repository.authorization.value.phase).record()
                if (failure.recovery != null) {
                    if (userRequested) restoreSessionForRefresh {
                        requestScheduleRefresh(choice, selectedDay, missingDay, userRequested = true)
                    }
                    return@launch
                }
                screen.update {
                    if (!isCurrent()) return@update it
                    it.withScheduleFailure(target, selectedDay, slot, failure.message)
                }
            }
        }
        loads.startRefresh(slotKey, target, userRequested, requestToken, job)
    }

    private fun refreshOpenedIfStale(choice: Choice, table: TimeTable?, selectedDay: Int) {
        if (table == null || table.snapshot.personal) return
        val current = screen.value
        if (!current.hasSession || current.section != ScheduleSection.OWN ||
            current.cacheClearing || current.logoutPending ||
            current.refreshableSchedule?.key != choice.key ||
            !connections.value.online || repository.authorization.value.phase.waitsForUser ||
            hasActiveScheduleRefresh(choice.key)
        ) return
        if (!repository.shouldRefreshOnOpen(table, selectedDay, current.academicCalendar)) return
        requestScheduleRefresh(choice, selectedDay, missingDay = null, userRequested = false)
    }

    private fun readOpenedSchedule(choice: Choice) {
        val key = choice.key
        if (openRequests.contains(key) || hasActiveScheduleRefresh(key)) return
        val account = repository.session ?: return
        val current = screen.value
        if (!current.hasSameAccount(account) || current.openedSchedule?.key != key) return
        val visit = current.scheduleVisit
        val requestSection = current.section
        val token = Any()
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var shared: TimeTable? = null
            fun currentVisit(state: ScreenState) = openRequests.isOwner(key, token) &&
                account.matchesScheduleAccount(repository.session) && state.hasSameAccount(account) &&
                !state.logoutPending && !state.cacheClearing && state.scheduleVisit?.id == visit?.id &&
                state.section == requestSection && state.openedSchedule?.key == key && !hasActiveScheduleRefresh(key)
            loads.readOpeningCache(::currentVisit) {
                scheduleStorage.withLock {
                    if (!openRequests.isOwner(key, token)) return@withLock
                    val loaded = repository.readOpenedSchedule(choice, cachedSchedules) ?: return@withLock
                    if (!openRequests.isOwner(key, token) || !account.matchesScheduleAccount(repository.session) ||
                        hasActiveScheduleRefresh(key)
                    ) return@withLock
                    shared = loaded
                    cachedSchedules = (listOf(loaded) + cachedSchedules).distinctBy { it.choice.key }
                    screen.update {
                        if (it.openedSchedule?.key != key || it.scheduleVisit?.id != visit?.id || it.section != requestSection ||
                            it.logoutPending || it.cacheClearing || !it.hasSameAccount(account)
                        ) it
                        else it.copy(
                            schedule = loaded, saved = (listOf(loaded) + it.saved).distinctBy { table -> table.choice.key }
                        )
                    }
                }
            }
            if (!currentVisit(screen.value)) return@launch
            val table = shared ?: screen.value.visibleSchedule?.takeIf { it.choice.key == key }
            refreshOpenedIfStale(choice, table, screen.value.scheduleVisit?.selectedDay ?: kemerovoDay())
        }
        loads.startOpening(key, token, job)
    }

    private fun warmOpenedSemester(choice: Choice, selectedDay: Int) {
    if (!repository.supportsPerWeekDownload) {
      return
    }
        val current = screen.value
        val visit = current.scheduleVisit ?: return
        val key = choice.key
        if (warmedVisitId == visit.id || openRequests.contains(key) || hasActiveScheduleRefresh(key) ||
            !connections.value.online || repository.authorization.value.phase.waitsForUser ||
            !current.hasSameAccount(repository.session)
        ) return
        val account = repository.session ?: return
        warmedVisitId = visit.id
        val token = Any()
        val ownerSection = current.section
        val job = viewModelScope.launch(
      NetworkWork(NetworkPriority.PREFETCH) + accountStorageContextProvider(),
      start = CoroutineStart.LAZY,
        ) {
            try {
                val cached = cachedSchedules.firstOrNull { it.choice.key == key }
                val semester = awaitScheduleResult(180_000L) { repository.loadMissingSemester(choice, cached, selectedDay) }
                if (!account.matchesScheduleAccount(repository.session) || screen.value.logoutPending ||
                    screen.value.cacheClearing || !screen.value.hasSameAccount(account) ||
                    screen.value.scheduleVisit?.id != visit.id || screen.value.section != ownerSection ||
                    screen.value.refreshableSchedule?.key != key
                ) return@launch
                val stillCurrent = {
                    openRequests.isOwner(key, token) && account.matchesScheduleAccount(repository.session) && screen.value.hasSameAccount(account) &&
                        !screen.value.logoutPending && !screen.value.cacheClearing &&
                        screen.value.scheduleVisit?.id == visit.id && screen.value.section == ownerSection &&
                        screen.value.refreshableSchedule?.key == key
                }
                saveSchedules(semester.tables, stillCurrent)
                if (stillCurrent()) publishSemesterCoverage(choice, account = account, visit = visit)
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

    private fun Exception.authNotice() =
        failureFor(FailedOperation.AUTH, false, repository.authorization.value.phase).record().message

    private fun runOperation(action: suspend () -> Unit) {
        if (!screen.value.ready || screen.value.cacheClearing || screen.value.busy || screen.value.logoutPending) return
        screen.update { it.copy(busy = true, message = null) }
        accountOperation = viewModelScope.launch(NetworkWork(NetworkPriority.AUTH)) {
            var message: String? = null
            try {
                operations.withLock { action() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: EiosRecoveryCodeRequired) {
                // Recovery starts on a manual schedule refresh.
            } catch (error: EiosError) {
                message = error.authNotice()
            } catch (error: AuthStorageUnavailable) {
                message = error.message
            } catch (_: Exception) {
                message = "Не удалось прочитать или сохранить данные."
            } finally {
                screen.update { if (it.logoutPending) it else it.copy(busy = false, message = message ?: it.message) }
            }
        }
    }
}

internal fun <K> MutableMap<K, Any>.removeOwnedToken(key: K, token: Any): Boolean {
    if (this[key] !== token) return false
    remove(key)
    return true
}

internal fun <K> removeOwnedScheduleRefresh(
    key: K,
    token: Any,
    job: Job,
    tokens: MutableMap<K, Any>,
    requests: MutableMap<K, Job>
): Boolean {
    if (tokens[key] !== token || requests[key] !== job) return false
    tokens.remove(key)
    requests.remove(key)
    return true
}
