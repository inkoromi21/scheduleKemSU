package ru.schedulekemsu.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.schedulekemsu.app.presentation.ProfileController
import ru.schedulekemsu.app.presentation.ScheduleSearchController
import ru.schedulekemsu.app.ui.design.AppThemeMode
import ru.schedulekemsu.app.ui.schedule.ScheduleSearchCategory
import ru.schedulekemsu.app.ui.state.ScheduleDayRequest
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
import ru.schedulekemsu.app.ui.state.withOpenedSchedule
import ru.schedulekemsu.app.ui.state.withOwnScheduleRestored
import ru.schedulekemsu.app.ui.state.withScheduleRefreshFinished

internal class ScheduleViewModel(application: Application) : AndroidViewModel(application) {
    private val runtime = ScheduleRuntime.get(application)
    private val repository = runtime.repository
    private val connectivity = runtime.connectivity
    private val screen = MutableStateFlow(ScreenState())
    private val composedState = combine(screen, repository.authorization, runtime.appearance.theme) { current, authorization, theme ->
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
    val theme = runtime.appearance.theme

    fun setTheme(mode: AppThemeMode) {
        viewModelScope.launch {
            try {
                runtime.appearance.setTheme(mode)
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
    private val openRequests = mutableMapOf<Pair<ScheduleKind, Int>, Job>()
    private val scheduleRefreshRequests = mutableMapOf<Pair<ScheduleKind, Int>, Job>()
    private val scheduleRefreshTokens = mutableMapOf<Pair<ScheduleKind, Int>, Any>()
    private val subgroupWrites = mutableMapOf<Int, Job>()
    private var nextVisitId = 0L
    private var warmedVisitId: Long? = null
    private var cacheCleanup: Job? = null
    private var cacheMeasurement: Job? = null
    private var participantLookup: Job? = null
    private var synchronization: Job? = null
    private var relatedPrefetch: Job? = null
    private var accountOperation: Job? = null
    private var logoutJob: Job? = null
    private var localApplication: Job? = null
    private var screenStarted = false
    private var cachedSchedules = emptyList<TimeTable>()
    private var cachedAcademicPeriod: AcademicPeriod? = null
    private var cachedObservedWeeks = emptyMap<Int, ObservedAcademicWeek>()

    private val connections = (connectivity?.scheduleConnections() ?: flowOf(ScheduleConnection()))
        .stateIn(viewModelScope, SharingStarted.Eagerly, connectivity?.scheduleConnection() ?: ScheduleConnection())

    private val scheduleSearch = ScheduleSearchController(
        screen = screen,
        scope = viewModelScope,
        repository = repository,
        network = runtime.network,
        accountContext = { runtime.accountStorageContext },
        online = { connections.value.online }
    )

    private val profileController = ProfileController(
        screen = screen,
        scope = viewModelScope,
        repository = repository,
        network = runtime.network,
        accountContext = { runtime.accountStorageContext },
        online = { connections.value.online },
        screenStarted = { screenStarted }
    )

    private val restoration = viewModelScope.launch { restoreStoredSession() }

    init {
        profileController.observeProfileStudies()
        viewModelScope.launch {
            restoration.join()
            repository.authorization.map { it.phase.waitsForUser }.distinctUntilChanged().collect { waitsForUser ->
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
                        dayLoadFailures = if (!wasOnline && connection.online) emptySet() else it.dayLoadFailures
                    )
                }
                if (!connection.online) relatedPrefetch?.cancel()
                if (!wasOnline && connection.online && screen.value.hasSession) {
                    scheduleSearch.warmDirectories()
                    synchronization?.join()
                    if (connections.value.online && screen.value.section == ScheduleSection.PROFILE) profileController.refreshProfile(immediate = true)
                    if (connections.value.online && screen.value.hasSession) {
                        synchronizeInBackground()
                    }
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
            repository.restoreLocalData()?.let { restored ->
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
        screen.update {
            it.copy(
                ready = true, hasSession = repository.session != null, offline = !connections.value.online,
                authStorageUnavailable = storageUnavailable, message = message,
                academicPeriod = cachedAcademicPeriod, savedSubgroups = savedSubgroups,
                observedWeeks = observedWeeks, profile = repository.cachedProfile()
            )
                .withAccount(repository.session)
                .withSavedSchedules(cachedSchedules)
                .let { restored ->
                    restored.copy(preparingSchedule = restored.hasSession && restored.personalSchedules.isEmpty())
                }
        }
        scheduleSearch.warmDirectories()
    }

    fun retrySessionRestore() = runOperation {
        restoreStoredSession()
        synchronizeInBackground()
    }

    fun onScreenStarted() {
        if (screenStarted) return
        screenStarted = true
        profileController.applySavedProfile()
        applySavedSchedules()
        applyLocalSchedules()
        synchronizeInBackground()
        scheduleSearch.warmDirectories()
    }

    fun onScreenStopped() {
        screenStarted = false
        profileController.applySavedProfile()
        applySavedSchedules()
        applyLocalSchedules()
        if (screen.value.hasSession) synchronizeInBackground()
    }

    private fun applyLocalSchedules() {
        if (screen.value.cacheClearing) return
        localApplication?.cancel()
        val account = repository.session ?: return
        val origin = screen.value
        localApplication = viewModelScope.launch(runtime.accountStorageContext) {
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
        if (screen.value.cacheClearing || screen.value.logoutPending) return
        screen.update {
            val displayed = listOfNotNull(it.schedule) + it.saved
            val available = cachedSchedules.mapNotNull { table ->
                if (table.choice.key in scheduleRefreshRequests) displayed.firstOrNull { old -> old.choice.key == table.choice.key }
                else table
            }
            val updatingVisible = it.refreshableSchedule?.key in scheduleRefreshRequests
            it.withAccount(repository.session).withSavedSchedules(available).copy(
                academicPeriod = if (updatingVisible) it.academicPeriod else cachedAcademicPeriod,
                observedWeeks = if (updatingVisible) it.observedWeeks else cachedObservedWeeks
            )
        }
    }

    private fun synchronizeInBackground(userRequested: Boolean = false) {
        if (screen.value.cacheClearing || screen.value.logoutPending || synchronization?.isActive == true) return
        relatedPrefetch?.cancel()
        screen.update { it.copy(personalSyncActive = true, personalScheduleError = null) }
        val priority = if (userRequested) NetworkPriority.INTERACTIVE else NetworkPriority.SYNC
        synchronization = viewModelScope.launch(NetworkWork(priority, NetworkOperation.PERSONAL_SCHEDULE)) {
            var personal = emptyList<TimeTable>()
            try {
                restoration.join()
                withContext(runtime.accountStorageContext) {
                    if (screen.value.logoutPending || repository.session == null ||
                        repository.authorization.value.phase.waitsForUser
                    ) return@withContext
                    if (!connections.value.online) return@withContext
                    val received = mutableSetOf<Pair<ScheduleKind, Int>>()
                    val unavailable = mutableSetOf<Pair<ScheduleKind, Int>>()
                    var completed = false
                    val account = repository.session ?: return@withContext
                    val stillCurrent = {
                        !screen.value.logoutPending && !screen.value.cacheClearing &&
                            account.matchesScheduleAccount(repository.session)
                    }
                    try {
                        val result = repository.synchronizeSchedules(
                            cached = cachedSchedules,
                            stillCurrent = stillCurrent,
                            persist = { fresh, current -> saveSchedules(fresh, current) },
                            onUnavailable = {
                                unavailable += it.key
                                markRefreshFailed(it.key)
                                if (userRequested) throw EiosTransientFailure()
                            },
                            onSemester = ::publishSemesterCoverage,
                            onTable = { table ->
                                screen.update { it.copy(
                                    refreshErrors = it.refreshErrors - table.choice.key,
                                    authorization = it.authorization.copy(problem = null)
                                ) }
                                updateAcademicPeriod(apply = false)
                                screen.update {
                                    if (it.logoutPending || it.cacheClearing) return@update it
                                    val status = it.copy(preparingSchedule = false, personalScheduleError = null)
                                    if (screenStarted && it.visibleSchedule != null) status
                                    else status.afterSynchronization(cachedSchedules, screenStarted, repository.session)
                                        .copy(academicPeriod = cachedAcademicPeriod, observedWeeks = cachedObservedWeeks)
                                }
                            }
                        )
                        received += result.received
                        unavailable += result.unavailable
                        personal = result.personal
                        completed = result.completed
                        screen.update {
                            if (it.preparingSchedule) it.copy(personalScheduleError = "ЭИОС пока не вернула личное расписание.")
                            else it.afterSynchronization(cachedSchedules, screenStarted, repository.session)
                        }
                    } catch (_: EiosRecoveryCodeRequired) {
                        markVisibleRefreshFailed()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: EiosError) {
                        markVisibleRefreshFailed()
                        initialScheduleFailed(error.message)
                    } catch (error: Exception) {
                        if (BuildConfig.DEBUG) {
                            android.util.Log.d(
                                "KemsuSync",
                                "Failure: " + error.javaClass.simpleName
                            )
                        }
                        markVisibleRefreshFailed()
                        initialScheduleFailed(null)
                    } finally {
                        screen.update {
                            if (it.logoutPending) it
                            else it.copy(partialScheduleUpdate = received.isNotEmpty() &&
                                (unavailable.isNotEmpty() || !completed))
                        }
                    }
                    refreshPrivateCache()
                    updateAcademicPeriod(apply = !screenStarted)
                    if (!screenStarted) applySavedSchedules()
                }
            } finally {
                screen.update { it.copy(personalSyncActive = false) }
            }
            if (userRequested && restoreSessionForRefresh { synchronizeInBackground(userRequested = true) }) return@launch
            profileController.refreshProfile()
            if (personal.isNotEmpty()) prefetchRelatedSchedules(personal)
        }
    }

    private fun prefetchRelatedSchedules(personal: List<TimeTable>) {
        val account = repository.session ?: return
        val kind = when (account.role) {
            AccountType.STUDENT -> ScheduleKind.TEACHER
            AccountType.TEACHER -> ScheduleKind.GROUP
            null -> return
        }
        val catalog = if (kind == ScheduleKind.TEACHER) Catalog.TEACHERS else Catalog.GROUPS
        val subgroups = screen.value.savedSubgroups
        val work = NetworkWork(NetworkPriority.PREFETCH, NetworkOperation.RELATED_SCHEDULE)
        relatedPrefetch = viewModelScope.launch(work + runtime.accountStorageContext) {
            try {
                val names = withContext(Dispatchers.Default) {
                    personal.asSequence().flatMap { table ->
                        val subgroup = subgroups[table.choice.id].takeIf { kind == ScheduleKind.TEACHER }
                        (sequenceOf(table) + table.weekTables.values.asSequence())
                            .flatMap { it.days.asSequence() }.flatMap { it.lessons.asSequence() }
                            .filter { subgroup == null || it.audience.includesSubgroup(subgroup) != false }
                            .flatMap { it.participantLabel(kind)?.participantNameKeys().orEmpty().asSequence() }
                    }.toSet()
                }
                if (names.isEmpty()) return@launch
                scheduleSearch.loadDirectory(catalog, NetworkPriority.PREFETCH)?.join()
                val entries = screen.value.directories[catalog].orEmpty()
                val choices = withContext(Dispatchers.Default) {
                    entries.asSequence().map(ScheduleDirectoryEntry::choice)
                        .groupBy { it.name.participantNameKey() }.filterKeys { it in names }
                        .values.mapNotNull { it.singleOrNull() }
                }
                val stillCurrent = {
                    val current = repository.session
                    connections.value.online && current != null && current.login == account.login &&
                        current.role == account.role && current.teacherName == account.teacherName &&
                        !repository.authorization.value.phase.waitsForUser && !screen.value.logoutPending &&
                        !screen.value.cacheClearing
                }
                repository.prefetchRelatedSchedules(
                    choices = choices,
                    cached = cachedSchedules,
                    stillCurrent = stillCurrent,
                    persist = { fresh, current -> saveSchedules(fresh, current) },
                    onLoaded = ::publishSemesterCoverage
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Directory loading can be retried on reconnect or when opened.
            }
        }
    }

    private fun publishSemesterCoverage(choice: Choice) {
        val downloaded = cachedSchedules.firstOrNull { it.choice.key == choice.key } ?: return
        screen.update {
            if (it.logoutPending || it.cacheClearing || choice.key in scheduleRefreshRequests) return@update it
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

    private suspend fun updateAcademicPeriod(apply: Boolean) {
        val account = repository.session ?: return
        try {
            val calendar = repository.readLocalAcademicCalendar()
            val currentAccount = repository.session
            if (currentAccount?.login != account.login || currentAccount.role != account.role ||
                currentAccount.teacherName != account.teacherName || screen.value.logoutPending || screen.value.cacheClearing
            ) return
            cachedAcademicPeriod = calendar.period
            cachedObservedWeeks = calendar.observedWeeks
            screen.update {
                if (!it.hasSession || it.logoutPending || it.cacheClearing || repository.session?.login != account.login ||
                    repository.session?.role != account.role || repository.session?.teacherName != account.teacherName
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

    private fun markVisibleRefreshFailed() {
        screen.value.visibleSchedule?.takeIf { it.snapshot.personal }?.let { markRefreshFailed(it.choice.key) }
    }

    private fun markRefreshFailed(key: Pair<ScheduleKind, Int>) = screen.update {
        if (it.logoutPending) it else it.copy(refreshErrors = it.refreshErrors + key)
    }

    private suspend fun refreshPrivateCache() {
        val session = repository.session ?: return
        try {
            scheduleStorage.withLock {
                if (screen.value.logoutPending || screen.value.cacheClearing || repository.session?.login != session.login) return@withLock
                cachedSchedules = repository.refreshLocalSchedules(session.login, cachedSchedules)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep the data already available in memory.
        }
    }

    private fun initialScheduleFailed(message: String?) = screen.update {
        if (it.preparingSchedule) it.copy(personalScheduleError = message ?: "Не удалось загрузить личное расписание.") else it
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
        interruptedScheduleRequest = resume
        when (auth.phase) {
            EiosAuthPhase.CODE_REQUIRED -> screen.update { it.copy(recoveryDialogVisible = true, message = null) }
            EiosAuthPhase.PASSWORD_REQUIRED -> openPasswordDialog()
            EiosAuthPhase.RECOVERY_REQUIRED -> runOperation {
                try {
                    sendRecoveryCode()
                } catch (error: EiosAuthFailure) {
                    screen.update { if (it.logoutPending) it else it.copy(message = error.message) }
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
        screen.update {
            it.copy(
                recoveryDialogVisible = false, passwordDialogVisible = false,
                codeError = null, codeExpired = false
            )
                .withAccount(session)
        }
        val resume = interruptedScheduleRequest
        interruptedScheduleRequest = null
        scheduleSearch.warmDirectories()
        if (resume != null) resume() else synchronizeInBackground()
    }

    private fun runCodeOperation(action: suspend () -> Unit) = runOperation {
        screen.update { it.copy(codeError = null) }
        try {
            action()
        } catch (error: EiosAuthFailure) {
            if (error.problem == EiosAuthProblem.CODE_EXPIRED) screen.update { it.copy(codeExpired = true) }
            throw error
        } catch (error: AuthStorageUnavailable) {
            if (screen.value.pendingLogin != null || screen.value.recoveryDialogVisible) {
                screen.update { it.copy(codeError = error.message) }
            } else throw error
        } catch (error: EiosError) {
            if (error is EiosRecoveryCodeRequired) throw error
            if (screen.value.pendingLogin != null || screen.value.recoveryDialogVisible) {
                screen.update { it.copy(codeError = error.message) }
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
        pendingPassword = null
        cachedSchedules = emptyList()
        repository.discardCachedProfile()
        val savedSubgroups = try {
            repository.selectedSubgroups()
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
        synchronizeInBackground()
        scheduleSearch.warmDirectories()
    }

    fun logout() {
        val current = screen.value
        if (logoutJob?.isActive == true || (!current.hasSession && !current.logoutPending)) return
        val foreground = accountOperation
        val background = synchronization
        val pendingSubgroups = subgroupWrites.values.toList()
        val requests = openRequests.values.toList() + scheduleRefreshRequests.values + scheduleSearch.activeRequests() +
            profileController.activeRequests() + listOfNotNull(cacheCleanup, cacheMeasurement, relatedPrefetch)
        participantLookup?.cancel()
        localApplication?.cancel()
        screen.value = ScreenState(ready = true, busy = true, logoutPending = true)
        foreground?.cancel()
        background?.cancel()
        requests.forEach { it.cancel() }
        pendingPassword = null
        interruptedScheduleRequest = null
        cachedSchedules = emptyList()
        repository.discardCachedProfile()
        logoutJob = viewModelScope.launch {
            try {
                foreground?.join()
                background?.join()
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
        screen.update { it.withNavigationSection(section) }
        if (section == ScheduleSection.PROFILE) profileController.refreshProfile(immediate = true, userRequested = true)
    }

    fun loadCacheUsage() {
        if (screen.value.cacheClearing || cacheMeasurement?.isActive == true || screen.value.logoutPending) return
        val account = repository.session ?: return
        cacheMeasurement = viewModelScope.launch(runtime.accountStorageContext) {
            screen.update { it.copy(cacheUsageLoading = true) }
            try {
                val usage = repository.cacheUsage(account.login)
                if (!screen.value.logoutPending && repository.session?.login == account.login)
                    screen.update { it.copy(cacheUsage = usage) }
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
        val producers = (openRequests.values.toList() + scheduleRefreshRequests.values +
            scheduleSearch.activeRequests() + listOfNotNull(accountOperation, synchronization, relatedPrefetch, localApplication,
                participantLookup) + profileController.activeRequests() + listOfNotNull(cacheMeasurement)).distinct()
        producers.forEach { it.cancel() }
        cacheCleanup = viewModelScope.launch(runtime.accountStorageContext) {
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
                                repository.clearCachedData(account.login)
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
                                        refreshErrors = emptySet(), manualRefreshes = emptyMap(), openingSchedules = emptySet(),
                                        dayLoadFailures = emptySet(), dayLoads = emptyMap(),
                                        partialScheduleUpdate = false,
                                        personalSyncActive = false, cacheUsage = null)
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
                        if (screen.value.scheduleSearchVisible) scheduleSearch.warmDirectories()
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
        screen.update { it.withClosedSchedule(cachedSchedules) }
    }

    fun returnToOwnSchedule() {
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
        val job = viewModelScope.launch(runtime.accountStorageContext, start = CoroutineStart.LAZY) {
            screen.update { it.copy(subgroupWrites = it.subgroupWrites + groupId, subgroupMessage = null) }
            try {
                scheduleStorage.withLock {
                    if (repository.session?.login != account.login) return@withLock
                    val savedSubgroups = repository.saveSelectedSubgroup(groupId, subgroupId)
                    screen.update {
                        if (it.logoutPending || repository.session?.login != account.login) it
                        else it.copy(
                            savedSubgroups = savedSubgroups,
                            subgroupMessage = "Выбор подгруппы сохранён."
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!screen.value.logoutPending) screen.update {
                    it.copy(subgroupMessage = "Не удалось сохранить подгруппу. Попробуйте ещё раз.")
                }
            } finally {
                subgroupWrites.remove(groupId)
                if (!screen.value.logoutPending) screen.update { it.copy(subgroupWrites = it.subgroupWrites - groupId) }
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
        participantLookup?.cancel()
        participantLookup = viewModelScope.launch {
            val choices = try {
                val localMatches = repository.relatedSchedules(name, kind, origin.saved + cachedSchedules)
                if (localMatches.isNotEmpty() || !connections.value.online ||
                    repository.authorization.value.phase.waitsForUser
                ) localMatches
                else {
                    val catalog = if (kind == ScheduleKind.GROUP) Catalog.GROUPS else Catalog.TEACHERS
                    scheduleSearch.loadDirectory(catalog)?.join()
                    repository.relatedSchedules(name, kind, origin.saved + cachedSchedules)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
            val current = screen.value
            if (current.logoutPending || current.scheduleSearchVisible || current.section != origin.section ||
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
            current.cacheClearing || current.logoutPending || current.refreshableSchedule?.key != key
        ) return
        val target = ScheduleDayRequest(key, mondayOf(selectedDay))
        if (current.visibleSchedule?.dayDataOn(selectedDay, current.academicCalendar) != null) {
            if (current.openedSchedule?.key == key) warmOpenedSemester(choice, selectedDay)
            return
        }
        if (key in current.openingSchedules || key in scheduleRefreshRequests) return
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

    private fun isCurrentScheduleRequest(
        login: String,
        role: AccountType?,
        teacherName: String?,
        section: ScheduleSection,
        key: Pair<ScheduleKind, Int>,
        visit: ScheduleVisit?
    ): Boolean {
        val account = repository.session
        val current = screen.value
        return account?.login == login && account.role == role && account.teacherName == teacherName &&
            !current.logoutPending && current.section == section && current.refreshableSchedule?.key == key &&
            current.scheduleVisit == visit
    }

    private fun requestScheduleRefresh(
        choice: Choice, selectedDay: Int, missingDay: ScheduleDayRequest? = null,
        userRequested: Boolean = missingDay == null
    ) {
        val current = screen.value
        val key = choice.key
        val target = ScheduleDayRequest(key, mondayOf(selectedDay))
        if (!current.hasSession || !connections.value.online || current.cacheClearing || current.logoutPending ||
            current.refreshableSchedule?.key != key || key in scheduleRefreshRequests
        ) return
        val account = repository.session ?: return
        val accountRole = account.role
        val accountTeacherName = account.teacherName
        val knownPersonal = (listOfNotNull(current.visibleSchedule) + current.saved + cachedSchedules)
            .any { it.choice.key == key && it.snapshot.personal }
        val visit = current.scheduleVisit
        val requestOwner = current.section
        val requestToken = Any()
        fun isCurrent() = scheduleRefreshTokens[key] === requestToken && isCurrentScheduleRequest(
                account.login, accountRole, accountTeacherName, requestOwner, key, visit
            )
        fun failed(message: String?) {
            if (!isCurrent()) return
            if (missingDay == null) {
                openedScheduleFailed(key, message, visit, requestOwner)
                screen.update {
                    if (it.logoutPending || it.scheduleVisit != visit || it.section != requestOwner ||
                        it.refreshableSchedule?.key != key || repository.session?.login != account.login ||
                        repository.session?.role != accountRole || repository.session?.teacherName != accountTeacherName ||
                        it.visibleSchedule?.dayDataOn(selectedDay, it.academicCalendar) != null
                    ) it else it.copy(dayLoadFailures = it.dayLoadFailures + target)
                }
            } else screen.update {
                if (it.logoutPending || it.scheduleVisit != visit || it.section != requestOwner ||
                    it.refreshableSchedule?.key != key || repository.session?.login != account.login ||
                    repository.session?.role != accountRole || repository.session?.teacherName != accountTeacherName
                ) it else it.copy(dayLoadFailures = it.dayLoadFailures + missingDay)
            }
        }
        lateinit var job: Job
        val operation = if (knownPersonal) NetworkOperation.PERSONAL_SCHEDULE else null
        job = viewModelScope.launch(
            NetworkWork(NetworkPriority.INTERACTIVE, operation) + runtime.accountStorageContext, start = CoroutineStart.LAZY
        ) {
            localApplication?.cancel()
            try {
                val table = repository.loadRequestedSchedule(choice, knownPersonal, selectedDay)
                if (!isCurrentScheduleRequest(account.login, accountRole, accountTeacherName, requestOwner, key, visit)) return@launch
                saveSchedules(listOf(table), ::isCurrent)
                if (!isCurrent()) return@launch
                updateAcademicPeriod(apply = false)
                if (!isCurrentScheduleRequest(account.login, accountRole, accountTeacherName, requestOwner, key, visit)) return@launch
                val cached = cachedSchedules.firstOrNull { it.choice.key == key }
                val calendar = LocalAcademicCalendar(cachedAcademicPeriod, cachedObservedWeeks)
                val freshDay = table.dayDataOn(selectedDay, calendar)
                val cachedDay = cached?.dayDataOn(selectedDay, calendar)

                val saved = when {
                    cachedDay != null -> cached ?: table
                    freshDay != null -> table
                    else -> cached ?: table
                }

                if (BuildConfig.DEBUG) {
                    android.util.Log.d(
                        "KemsuCheck",
                        "SCHEDULE_DISPLAY kind=${choice.kind} " +
                            "freshAvailable=${freshDay != null} " +
                            "cachedAvailable=${cachedDay != null} " +
                            "directAvailable=${table.dayDataOn(selectedDay, calendar) != null} " +
                            "period=${table.snapshot.periodKey}"
                    )
                }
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
                        refreshErrors = it.refreshErrors - key,
                        authorization = it.authorization.copy(problem = null),
                        dayLoadFailures = if (saved.dayDataOn(selectedDay, calendar) != null)
                            it.dayLoadFailures - target
                        else it.dayLoadFailures + target
                    )
                }
                if (missingDay == null) profileController.refreshProfile(immediate = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: EiosSessionUnavailable) {
                if (!isCurrentScheduleRequest(account.login, accountRole, accountTeacherName, requestOwner, key, visit)) return@launch
                val handled = userRequested && restoreSessionForRefresh {
                    requestScheduleRefresh(choice, selectedDay, missingDay, userRequested = true)
                }
                if (!handled && !repository.authorization.value.phase.waitsForUser &&
                    isCurrentScheduleRequest(account.login, accountRole, accountTeacherName, requestOwner, key, visit)
                ) failed(error.message)
            } catch (error: EiosError) {
                if (isCurrentScheduleRequest(account.login, accountRole, accountTeacherName, requestOwner, key, visit)) failed(error.message)
            } catch (_: Exception) {
                if (isCurrentScheduleRequest(account.login, accountRole, accountTeacherName, requestOwner, key, visit)) failed(null)
            } finally {
                if (removeOwnedScheduleRefresh(key, requestToken, job, scheduleRefreshTokens, scheduleRefreshRequests)) {
                    screen.update { it.withScheduleRefreshFinished(key, missingDay) }
                }
            }
        }
        scheduleRefreshTokens[key] = requestToken
        scheduleRefreshRequests[key] = job
        screen.update {
            if (it.scheduleVisit != visit || it.section != requestOwner ||
                it.refreshableSchedule?.key != key || repository.session?.login != account.login ||
                repository.session?.role != accountRole || repository.session?.teacherName != accountTeacherName
            ) it
            else if (missingDay == null) it.copy(manualRefreshes = it.manualRefreshes + (key to target))
            else it.copy(dayLoads = it.dayLoads + (key to missingDay), dayLoadFailures = it.dayLoadFailures - missingDay)
        }
        job.start()
    }

    private fun readOpenedSchedule(choice: Choice) {
        val key = choice.key
        if (key in openRequests || key in scheduleRefreshRequests) return
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                scheduleStorage.withLock {
                    val shared = repository.readOpenedSchedule(choice, cachedSchedules) ?: return@withLock
                    cachedSchedules = (listOf(shared) + cachedSchedules).distinctBy { it.choice.key }
                    screen.update {
                        if (it.openedSchedule?.key != key || it.logoutPending || it.cacheClearing) it
                        else it.copy(
                            schedule = shared, saved = (listOf(shared) + it.saved).distinctBy { table -> table.choice.key }
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed cache read still allows a request for the selected date.
            } finally {
                openRequests.remove(key)
                screen.update { it.copy(openingSchedules = it.openingSchedules - key) }
            }
        }
        openRequests[key] = job
        screen.update { it.copy(openingSchedules = it.openingSchedules + key) }
        job.start()
    }

    private fun warmOpenedSemester(choice: Choice, selectedDay: Int) {
        val current = screen.value
        val visit = current.scheduleVisit ?: return
        val key = choice.key
        if (warmedVisitId == visit.id || key in openRequests || key in scheduleRefreshRequests ||
            !connections.value.online || repository.authorization.value.phase.waitsForUser
        ) return
        val account = repository.session ?: return
        warmedVisitId = visit.id
        val job = viewModelScope.launch(
            NetworkWork(NetworkPriority.PREFETCH) + runtime.accountStorageContext, start = CoroutineStart.LAZY
        ) {
            try {
                val cached = cachedSchedules.firstOrNull { it.choice.key == key }
                val semester = repository.loadMissingSemester(choice, cached, selectedDay)
                if (repository.session?.login != account.login || screen.value.logoutPending) return@launch
                saveSchedules(semester.tables)
                publishSemesterCoverage(choice)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: EiosRecoveryCodeRequired) {
                // Recovery starts on a manual schedule refresh.
            } catch (_: Exception) {
                // A missing date can still be requested directly.
            } finally {
                openRequests.remove(key)
            }
        }
        openRequests[key] = job
        job.start()
    }

    private fun openedScheduleFailed(
        key: Pair<ScheduleKind, Int>, message: String?, visit: ScheduleVisit?, section: ScheduleSection
    ) = screen.update {
        if (it.logoutPending || it.scheduleVisit != visit || it.section != section || it.refreshableSchedule?.key != key) it
        else it.copy(
            refreshErrors = it.refreshErrors + key,
            message = if (it.openedSchedule?.key == key && it.schedule == null) message else it.message
        )
    }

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
            } catch (_: EiosAuthFailure) {
                // The shared authorization state already carries the error.
            } catch (error: EiosError) {
                message = error.message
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
