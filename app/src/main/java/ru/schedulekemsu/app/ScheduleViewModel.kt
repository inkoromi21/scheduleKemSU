package ru.schedulekemsu.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class ScheduleSection(val title: String, val catalog: Catalog? = null) {
    OWN("Моё расписание"),
    TEACHERS("Преподаватели", Catalog.TEACHERS),
    GROUPS("Группы", Catalog.GROUPS),
    PROFILE("Профиль")
}

internal data class ScheduleVisit(val id: Long, val selectedDay: Int?)

internal data class PreviousSchedule(val choice: Choice?, val table: TimeTable?, val visit: ScheduleVisit?)

internal data class RelatedScheduleOptions(val day: Int, val choices: List<Choice>)

internal data class ScreenState(
    val ready: Boolean = false,
    val busy: Boolean = false,
    val login: String = "",
    val pendingLogin: String? = null,
    val hasSession: Boolean = false,
    val accountType: AccountType? = null,
    val teacherName: String? = null,
    val section: ScheduleSection = ScheduleSection.OWN,
    val message: String? = null,
    val search: String = "",
    val schedule: TimeTable? = null,
    val saved: List<TimeTable> = emptyList(),
    val authStorageUnavailable: Boolean = false,
    val authorization: EiosAuthState = EiosAuthState(),
    val recoveryDialogVisible: Boolean = false,
    val passwordDialogVisible: Boolean = false,
    val logoutPending: Boolean = false,
    val codeError: String? = null,
    val codeExpired: Boolean = false,
    val preparingSchedule: Boolean = false,
    val personalSyncActive: Boolean = false,
    val favorites: List<Choice> = emptyList(),
    val pendingFavorites: Map<Pair<ScheduleKind, Int>, Choice?> = emptyMap(),
    val openedSchedule: Choice? = null,
    val scheduleVisit: ScheduleVisit? = null,
    val scheduleHistory: List<PreviousSchedule> = emptyList(),
    val relatedScheduleOptions: RelatedScheduleOptions? = null,
    val directory: List<ScheduleDirectoryEntry> = emptyList(),
    val hasLocalDirectory: Boolean = false,
    val academicPeriod: AcademicPeriod? = null,
    val observedWeeks: Map<Int, ObservedAcademicWeek> = emptyMap(),
    val refreshErrors: Set<Pair<ScheduleKind, Int>> = emptySet(),
    val manualRefreshes: Set<Pair<ScheduleKind, Int>> = emptySet(),
    val savedSubgroups: Map<Int, Int> = emptyMap(),
    val temporarySubgroups: Map<Int, Int?> = emptyMap()
) {
    val catalog: Catalog? get() = section.catalog

    val visibleFavorites: List<Choice>
        get() = if (pendingFavorites.isEmpty()) favorites
            else favorites.filterNot { it.key in pendingFavorites } + pendingFavorites.values.filterNotNull()

    val personalSchedules: List<TimeTable>
        get() = when {
            accountType == AccountType.TEACHER -> {
                val personal = saved.firstOrNull { table ->
                    table.snapshot.personal && table.choice.kind == ScheduleKind.TEACHER &&
                        teacherName?.let { table.choice.name.matchesTeacher(it) } == true
                }
                listOfNotNull(personal)
            }
            else -> {
                saved.filter { it.choice.kind == ScheduleKind.GROUP && it.snapshot.personal }
            }
        }

    val visibleSchedule: TimeTable?
        get() = if (section == ScheduleSection.OWN || openedSchedule != null) schedule else null

    val refreshableSchedule: Choice?
        get() = openedSchedule ?: visibleSchedule?.choice

    val personalStudentTimetable: TimeTable?
        get() = schedule?.takeIf {
            accountType == AccountType.STUDENT && section == ScheduleSection.OWN && openedSchedule == null &&
                it.snapshot.personal && it.choice.kind == ScheduleKind.GROUP
        }

    fun displayedSubgroup(groupId: Int): Int? =
        if (groupId in temporarySubgroups) temporarySubgroups[groupId] else savedSubgroups[groupId]

    fun withAccount(session: Session?): ScreenState {
        if (accountType == session?.role && teacherName == session?.teacherName) return this
        return copy(
            accountType = session?.role, teacherName = session?.teacherName,
            schedule = null, openedSchedule = null, scheduleVisit = null, scheduleHistory = emptyList(),
            relatedScheduleOptions = null, refreshErrors = emptySet()
        )
    }

    fun withSavedSchedules(tables: List<TimeTable>): ScreenState {
        openedSchedule?.let { opened ->
            val selected = tables.firstOrNull { it.choice.key == opened.key } ?: schedule
            val available = if (selected != null && tables.none { it.choice.key == opened.key }) tables + selected else tables
            return copy(saved = available, schedule = selected)
        }
        if (section != ScheduleSection.OWN) return copy(saved = tables, schedule = null)
        val currentKey = schedule?.choice?.key
        val available = copy(saved = tables).personalSchedules
        val selected = available.firstOrNull { it.choice.key == currentKey } ?: available.firstOrNull()
        return copy(saved = tables, schedule = selected)
    }

    fun afterSynchronization(tables: List<TimeTable>, screenStarted: Boolean, session: Session? = null): ScreenState {
        val updated = session?.let { withAccount(it) } ?: this
        if (screenStarted && (schedule != null || section != ScheduleSection.OWN)) {
            if (updated === this) return this
            val cachedForRole = updated.personalSchedules
            return updated.withSavedSchedules(if (cachedForRole.isEmpty()) tables else saved)
        }
        return updated.withSavedSchedules(tables)
    }
}

internal class ScheduleViewModel(application: Application) : AndroidViewModel(application) {
    private val runtime = ScheduleRuntime.get(application)
    private val data = runtime.data
    private val repository = runtime.repository
    private val connectivity = runtime.connectivity
    private val screen = MutableStateFlow(ScreenState())
    val state = combine(screen, repository.authorization) { current, authorization ->
        current.copy(authorization = authorization)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, screen.value)
    private var pendingPassword: String? = null
    private var interruptedScheduleRequest: (suspend () -> Unit)? = null
    private val operations = Mutex()
    private val scheduleStorage = Mutex()
    private val openRequests = mutableMapOf<Pair<ScheduleKind, Int>, Job>()
    private val manualRequests = mutableMapOf<Pair<ScheduleKind, Int>, Job>()
    private val favoriteWrites = mutableMapOf<Pair<ScheduleKind, Int>, Job>()
    private var nextVisitId = 0L
    private var participantLookup: Job? = null
    private var synchronization: Job? = null
    private var accountOperation: Job? = null
    private var logoutJob: Job? = null
    private var screenStarted = false
    private var cachedSchedules = emptyList<TimeTable>()
    private var cachedAcademicPeriod: AcademicPeriod? = null

    private val restoration = viewModelScope.launch { restoreStoredSession() }
    private val connections = (connectivity?.scheduleConnections() ?: flowOf(ScheduleConnection()))
        .stateIn(viewModelScope, SharingStarted.Eagerly, connectivity?.scheduleConnection() ?: ScheduleConnection())

    init {
        viewModelScope.launch {
            restoration.join()
            var wasOnline = connections.value.online
            connections.collect { connection ->
                if (!wasOnline && connection.online && screen.value.hasSession) {
                    synchronization?.join()
                    if (connections.value.online && screen.value.hasSession) {
                        screen.value.openedSchedule?.let(::refreshOpenedSchedule)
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
        var favorites = emptyList<Choice>()
        var savedSubgroups = emptyMap<Int, Int>()
        var observedWeeks = emptyMap<Int, ObservedAcademicWeek>()
        try {
            runtime.restoreLocalSession()?.let {
                cachedSchedules = data.readSchedules(it.login)
                favorites = data.favorites(it.login)
                savedSubgroups = data.selectedSubgroups(it.login)
                cachedAcademicPeriod = data.activeAcademicPeriod()
                observedWeeks = data.observedAcademicWeeks()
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
                ready = true, hasSession = repository.session != null,
                authStorageUnavailable = storageUnavailable, message = message, favorites = favorites,
                academicPeriod = cachedAcademicPeriod, savedSubgroups = savedSubgroups,
                observedWeeks = observedWeeks
            )
                .withAccount(repository.session)
                .withSavedSchedules(cachedSchedules)
                .let { restored ->
                    restored.copy(preparingSchedule = restored.hasSession && restored.personalSchedules.isEmpty())
                }
        }
        if (screen.value.hasSession) updateLocalDirectoryAvailability()
        if (screen.value.hasSession && !screen.value.preparingSchedule) runtime.enableUniversitySync()
    }

    fun retrySessionRestore() = runOperation {
        restoreStoredSession()
        synchronizeInBackground()
    }

    fun onScreenStarted() {
        if (screenStarted) return
        screenStarted = true
        applySavedSchedules()
        viewModelScope.launch { updateAcademicPeriod(apply = true) }
        val opened = screen.value.openedSchedule
        if (opened != null && screen.value.schedule?.snapshot?.personal != true) {
            viewModelScope.launch {
                try {
                    val fresh = data.universitySchedule(opened) ?: return@launch
                    scheduleStorage.withLock {
                        if (screen.value.openedSchedule?.key != opened.key || opened.key in manualRequests)
                            return@withLock
                        val displayed = screen.value.schedule?.snapshot
                        if (displayed?.personal == true || (displayed?.receivedAt ?: 0L) >= (fresh.snapshot.receivedAt ?: 0L))
                            return@withLock
                        val cached = cachedSchedules.firstOrNull { it.choice.key == opened.key }
                        if (cached == null || (!cached.snapshot.personal &&
                                (cached.snapshot.receivedAt ?: 0L) < (fresh.snapshot.receivedAt ?: 0L))
                        ) {
                            cachedSchedules = (listOf(fresh) + cachedSchedules).distinctBy { it.choice.key }
                        }
                        applySavedSchedules()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The current timetable stays visible if local storage is temporarily unavailable.
                }
            }
        }
        synchronizeInBackground()
    }

    fun onScreenStopped() {
        screenStarted = false
        applySavedSchedules()
    }

    private fun applySavedSchedules() {
        if (screen.value.logoutPending) return
        screen.update {
            it.withAccount(repository.session).withSavedSchedules(cachedSchedules).copy(academicPeriod = cachedAcademicPeriod)
        }
    }

    private fun synchronizeInBackground() {
        if (screen.value.logoutPending || synchronization?.isActive == true) return
        screen.update { it.copy(personalSyncActive = true) }
        synchronization = viewModelScope.launch {
            runtime.beginPriority()
            try {
                restoration.join()
                if (screen.value.hasSession) updateLocalDirectoryAvailability()
                operations.withLock {
                    if (screen.value.logoutPending || repository.session == null ||
                        repository.authorization.value.phase.waitsForUser
                    ) return@withLock
                    if (!connections.value.online && !screen.value.preparingSchedule) return@withLock
                    try {
                        repository.refreshSchedules(
                            selected = null, favorites = screen.value.favorites,
                            onUnavailable = { markRefreshFailed(it.key) }
                        ) { table ->
                            saveSchedules(listOf(table))
                            screen.update { it.copy(refreshErrors = it.refreshErrors - table.choice.key) }
                            if (table.snapshot.personal) {
                                updateAcademicPeriod(apply = !screenStarted || screen.value.preparingSchedule)
                                screen.update {
                                    if (!it.preparingSchedule) it
                                    else it.copy(preparingSchedule = false, message = null)
                                        .withAccount(repository.session)
                                        .withSavedSchedules(cachedSchedules)
                                }
                            }
                        }
                        screen.update {
                            if (it.preparingSchedule) it.copy(message = "ЭИОС пока не вернула личное расписание.")
                            else it.afterSynchronization(cachedSchedules, screenStarted, repository.session)
                        }
                        if (screen.value.hasSession && !screen.value.preparingSchedule && !screen.value.logoutPending) {
                            runtime.enableUniversitySync(authRecovered = true)
                        }
                    } catch (_: EiosRecoveryCodeRequired) {
                        markVisibleRefreshFailed()
                        requireRecoveryCode()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: EiosError) {
                        markVisibleRefreshFailed()
                        initialScheduleFailed(error.message)
                    } catch (_: Exception) {
                        markVisibleRefreshFailed()
                        initialScheduleFailed(null)
                    }
                    refreshPrivateCache()
                    updateAcademicPeriod(apply = !screenStarted)
                    if (!screenStarted) applySavedSchedules()
                }
            } finally {
                runtime.endPriority()
                screen.update { it.copy(personalSyncActive = false) }
            }
        }
    }

    private suspend fun updateAcademicPeriod(apply: Boolean) {
        try {
            cachedAcademicPeriod = data.activeAcademicPeriod()
            val observedWeeks = data.observedAcademicWeeks()
            screen.update {
                if (!it.hasSession || it.logoutPending) it
                else it.copy(
                    academicPeriod = if (apply) cachedAcademicPeriod else it.academicPeriod,
                    observedWeeks = observedWeeks
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep the last known calendar if local storage is unavailable.
        }
    }

    private suspend fun updateLocalDirectoryAvailability() {
        try {
            val available = data.hasScheduleDirectory()
            screen.update { if (it.hasSession && !it.logoutPending) it.copy(hasLocalDirectory = available) else it }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A temporary storage error should not block authentication or personal refresh.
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
                val tables = data.readSchedules(session.login)
                cachedSchedules = (tables.filter { it.snapshot.personal } + cachedSchedules + tables)
                    .distinctBy { it.choice.key }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep the data already available in memory.
        }
    }

    private fun initialScheduleFailed(message: String?) = screen.update {
        if (it.preparingSchedule) it.copy(message = message ?: "Не удалось загрузить личное расписание.") else it
    }

    fun retryInitialSchedule() {
        if (!screen.value.preparingSchedule || screen.value.personalSyncActive) return
        screen.update { it.copy(message = null) }
        synchronizeInBackground()
    }

    fun openLocalDirectory() {
        val current = screen.value
        if (!current.hasSession || !current.hasLocalDirectory || current.personalSyncActive || current.busy || current.logoutPending) return
        screen.update { it.copy(preparingSchedule = false) }
        selectSection(ScheduleSection.GROUPS)
    }

    private suspend fun saveSchedules(fresh: List<TimeTable>) = scheduleStorage.withLock {
        val session = repository.session ?: return@withLock
        data.saveSchedules(session.login, fresh)
        val savedPersonal = if (fresh.any { it.snapshot.personal }) data.readSchedules(session.login) else emptyList()
        val updated = fresh.map { table ->
            val stored = if (table.snapshot.personal) savedPersonal.firstOrNull { it.choice.key == table.choice.key }
                else data.universitySchedule(table.choice)
            stored ?: table
        }
        cachedSchedules = (updated + cachedSchedules).distinctBy { it.choice.key }
    }

    fun setFavorite(choice: Choice, favorite: Boolean) {
        if (choice.kind != ScheduleKind.GROUP && choice.kind != ScheduleKind.TEACHER) return
        val current = screen.value
        if (!current.hasSession || current.logoutPending) return
        val account = repository.session ?: return
        val key = choice.key
        if (key in favoriteWrites || current.favorites.any { it.key == key } == favorite) return

        val change = if (favorite) choice else null
        screen.update { it.copy(pendingFavorites = it.pendingFavorites + (key to change)) }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val saved = try {
                    data.setFavorite(account.login, choice, favorite)
                    true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                screen.update {
                    if (it.logoutPending || repository.session?.login != account.login) return@update it
                    val updated = if (saved) it.favorites.filterNot { entry -> entry.key == key } + listOfNotNull(change)
                        else it.favorites
                    it.copy(
                        favorites = updated, pendingFavorites = it.pendingFavorites - key,
                        message = if (saved) it.message else "Не удалось сохранить изменение избранного."
                    )
                }
            } finally {
                favoriteWrites.remove(key)
            }
        }
        favoriteWrites[key] = job
        job.start()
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
        if (!screen.value.recoveryDialogVisible || screen.value.codeExpired || trimmed.isEmpty()) return
        runCodeOperation {
            finishRecovery(repository.confirmRecovery(trimmed))
        }
    }

    fun resendCode() {
        val current = screen.value
        if (current.recoveryDialogVisible) {
            runCodeOperation {
                val session = repository.resendRecoveryCode()
                if (session != null) finishRecovery(session)
                else screen.update { it.copy(codeExpired = false) }
            }
        } else {
            val login = current.pendingLogin ?: return
            val password = pendingPassword ?: return
            runCodeOperation {
                val session = repository.login(login, password)
                if (session != null) finishLogin(session)
                else screen.update { it.copy(codeExpired = false) }
            }
        }
    }

    private fun requireRecoveryCode() = screen.update {
        it.copy(
            recoveryDialogVisible = true, passwordDialogVisible = false,
            codeError = null, codeExpired = false
        )
    }

    fun openRecoveryDialog() = screen.update {
        if (repository.authorization.value.phase == EiosAuthPhase.CODE_REQUIRED) {
            it.copy(recoveryDialogVisible = true)
        } else it
    }

    fun closeRecoveryDialog() = screen.update {
        if (it.busy) it else it.copy(recoveryDialogVisible = false)
    }

    fun openPasswordDialog() = screen.update {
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
        try {
            if (resume != null) resume()
        } finally {
            synchronizeInBackground()
        }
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
        val savedSubgroups = try {
            data.selectedSubgroups(session.login)
        } catch (_: AuthStorageUnavailable) {
            emptyMap()
        }
        screen.update {
            it.copy(
                hasSession = true, preparingSchedule = true, login = "", pendingLogin = null, section = ScheduleSection.OWN,
                message = null, codeError = null, codeExpired = false,
                savedSubgroups = savedSubgroups, temporarySubgroups = emptyMap()
            )
                .withAccount(session)
                .withSavedSchedules(cachedSchedules)
        }
        synchronizeInBackground()
    }

    fun logout() {
        val current = screen.value
        if (logoutJob?.isActive == true || (!current.hasSession && !current.logoutPending)) return
        val foreground = accountOperation
        val background = synchronization
        val requests = openRequests.values.toList() + manualRequests.values + favoriteWrites.values
        participantLookup?.cancel()
        runtime.cancelUniversitySync()
        screen.value = ScreenState(ready = true, busy = true, logoutPending = true)
        foreground?.cancel()
        background?.cancel()
        requests.forEach { it.cancel() }
        pendingPassword = null
        interruptedScheduleRequest = null
        cachedSchedules = emptyList()
        logoutJob = viewModelScope.launch {
            try {
                foreground?.join()
                background?.join()
                requests.forEach { it.join() }
                operations.withLock { repository.logout(data::clearAccount) }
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

    fun selectSection(section: ScheduleSection) {
        val current = screen.value
        if (!current.hasSession || current.preparingSchedule || current.logoutPending || current.busy) return
        if (current.section == section) {
            closeSchedule()
            return
        }
        participantLookup?.cancel()
        screen.update {
            val next = it.copy(
                section = section, schedule = null, openedSchedule = null, message = null,
                directory = emptyList(), search = "", scheduleVisit = null, scheduleHistory = emptyList(),
                relatedScheduleOptions = null
            )
            if (section == ScheduleSection.OWN) {
                val available = if (next.personalSchedules.isEmpty()) cachedSchedules else next.saved
                next.withSavedSchedules(available)
            } else next
        }
        section.catalog?.let(::loadDirectory)
    }

    private fun loadDirectory(catalog: Catalog) {
        val kind = catalog.kind ?: return
        runScheduleOperation {
            var entries = data.scheduleDirectory(kind)
            if (entries.isEmpty() && catalog == Catalog.TEACHERS && connections.value.online &&
                !repository.authorization.value.phase.waitsForUser
            ) {
                repository.catalog(catalog)
                entries = data.scheduleDirectory(kind)
            }
            screen.update {
                if (it.catalog == catalog && !it.logoutPending) it.copy(directory = entries)
                else it
            }
        }
    }

    fun search(text: String) {
        if (screen.value.catalog == null) return
        screen.update { it.copy(search = text) }
    }

    fun closeSchedule() {
        if (screen.value.openedSchedule == null || screen.value.busy) return
        participantLookup?.cancel()
        screen.update {
            val previous = it.scheduleHistory.lastOrNull()
            it.copy(
                schedule = previous?.table, openedSchedule = previous?.choice, message = null,
                scheduleVisit = previous?.visit, scheduleHistory = it.scheduleHistory.dropLast(1),
                relatedScheduleOptions = null
            )
        }
    }

    fun choose(choice: Choice) {
        val current = screen.value
        if (current.catalog?.kind == choice.kind &&
            (current.directory.any { it.choice.key == choice.key } || current.visibleFavorites.any { it.key == choice.key })
        ) navigateToSchedule(choice)
    }

    fun showPersonalSchedule(schedule: TimeTable) = screen.update {
        if (it.section != ScheduleSection.OWN || it.openedSchedule != null || schedule !in it.personalSchedules) it
        else it.copy(schedule = schedule, message = null)
    }

    fun showSubgroup(groupId: Int, subgroupId: Int?) = screen.update {
        if (it.personalStudentTimetable?.choice?.id != groupId || it.logoutPending) it
        else it.copy(temporarySubgroups = it.temporarySubgroups + (groupId to subgroupId))
    }

    fun openLessonParticipant(source: Choice, lesson: Lesson, day: Int, kind: ScheduleKind) {
        val origin = screen.value
        if (origin.visibleSchedule?.choice?.key != source.key || origin.logoutPending ||
            kind == ScheduleKind.ROOM || kind == source.kind
        ) return
        participantLookup?.cancel()
        participantLookup = viewModelScope.launch {
            val choices = try {
                data.relatedSchedules(source, lesson, day, kind, origin.saved + cachedSchedules, origin.academicPeriod)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
            val current = screen.value
            if (current.logoutPending || current.section != origin.section ||
                current.scheduleVisit != origin.scheduleVisit || current.visibleSchedule?.choice?.key != source.key
            ) return@launch
            val multipleParticipants = lesson.participantLabel(kind)?.participantNameKeys().orEmpty().size > 1
            if (choices.size == 1 && !multipleParticipants) {
                navigateToSchedule(choices.single(), day)
            } else {
                screen.update { it.copy(relatedScheduleOptions = RelatedScheduleOptions(day, choices)) }
            }
        }
    }

    fun closeRelatedScheduleOptions() = screen.update { it.copy(relatedScheduleOptions = null) }

    fun chooseRelatedSchedule(choice: Choice) {
        val options = screen.value.relatedScheduleOptions ?: return
        if (choice in options.choices) navigateToSchedule(choice, options.day)
    }

    private fun navigateToSchedule(choice: Choice, day: Int? = null) {
        val current = screen.value
        if (!current.hasSession || current.preparingSchedule || current.logoutPending) return
        val history = if (day == null) emptyList() else current.scheduleHistory +
            PreviousSchedule(current.openedSchedule, current.visibleSchedule, current.scheduleVisit)
        val visit = ScheduleVisit(++nextVisitId, day)
        val snapshot = (current.saved + cachedSchedules).firstOrNull { it.choice.key == choice.key }
        screen.update {
            it.copy(
                openedSchedule = choice, schedule = snapshot, message = null, scheduleVisit = visit,
                scheduleHistory = history, relatedScheduleOptions = null
            )
        }
        refreshOpenedSchedule(choice)
    }

    fun refreshVisibleSchedule(choice: Choice, selectedDay: Int) {
        val current = screen.value
        val key = choice.key
        if (!current.hasSession || current.busy || current.logoutPending ||
            current.refreshableSchedule?.key != key || key in manualRequests
        ) return
        val account = repository.session ?: return
        val knownPersonal = (listOfNotNull(current.visibleSchedule) + current.saved + cachedSchedules)
            .any { it.choice.key == key && it.snapshot.personal }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            runtime.beginPriority()
            try {
                val table = repository.loadRequestedSchedule(choice, knownPersonal, selectedDay)
                if (repository.session?.login != account.login || screen.value.logoutPending) return@launch
                saveSchedules(listOf(table))
                updateAcademicPeriod(apply = false)
                val saved = cachedSchedules.firstOrNull { it.choice.key == key } ?: table
                screen.update {
                    if (it.logoutPending || repository.session?.login != account.login) it
                    else it.copy(
                        schedule = if (it.refreshableSchedule?.key == key) saved else it.schedule,
                        saved = (listOf(saved) + it.saved).distinctBy { table -> table.choice.key },
                        scheduleHistory = it.scheduleHistory.map { entry ->
                            if ((entry.choice ?: entry.table?.choice)?.key == key) entry.copy(table = saved) else entry
                        },
                        academicPeriod = if (it.refreshableSchedule?.key == key) cachedAcademicPeriod else it.academicPeriod,
                        refreshErrors = it.refreshErrors - key
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: EiosError) {
                openedScheduleFailed(key, error.message)
            } catch (_: Exception) {
                openedScheduleFailed(key, null)
            } finally {
                runtime.endPriority()
                manualRequests.remove(key)
                screen.update { it.copy(manualRefreshes = it.manualRefreshes - key) }
            }
        }
        manualRequests[key] = job
        screen.update { it.copy(manualRefreshes = it.manualRefreshes + key) }
        job.start()
    }

    private fun refreshOpenedSchedule(choice: Choice) {
        val current = screen.value
        if (!current.hasSession || current.preparingSchedule || current.logoutPending) return
        if (current.openedSchedule?.key != choice.key) return
        val account = repository.session ?: return
        val key = choice.key
        val snapshot = current.schedule ?: current.saved.firstOrNull { it.choice.key == key }
            ?: cachedSchedules.firstOrNull { it.choice.key == key }
        if (key in openRequests || key in manualRequests) return
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            runtime.beginPriority()
            try {
                val shared = if (snapshot?.snapshot?.personal == true) null else data.universitySchedule(choice)
                val newerLocal = shared?.takeIf { snapshot == null ||
                    (it.snapshot.receivedAt ?: 0L) > (snapshot.snapshot.receivedAt ?: 0L)
                }
                val cached = newerLocal ?: snapshot
                if (newerLocal != null) {
                    scheduleStorage.withLock {
                        if (cachedSchedules.none { it.choice.key == key && it.snapshot.personal })
                            cachedSchedules = (listOf(newerLocal) + cachedSchedules).distinctBy { it.choice.key }
                    }
                    showOpenedSchedule(newerLocal, replace = true)
                }
                if (cached?.snapshot?.personal != true && data.universityScheduleRefreshFailed(choice))
                    markRefreshFailed(key)
                if (!connections.value.online || repository.authorization.value.phase.waitsForUser) return@launch
                val table = repository.loadRequestedSchedule(choice, knownPersonal = cached?.snapshot?.personal == true)
                if (repository.session?.login != account.login || screen.value.logoutPending) return@launch
                saveSchedules(listOf(table))
                screen.update { it.copy(refreshErrors = it.refreshErrors - key) }
                updateAcademicPeriod(apply = !screenStarted || snapshot == null)
                val saved = cachedSchedules.firstOrNull { it.choice.key == key } ?: table
                showOpenedSchedule(saved)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: EiosRecoveryCodeRequired) {
                markRefreshFailed(key)
                interruptedScheduleRequest = { refreshOpenedSchedule(choice) }
                requireRecoveryCode()
            } catch (error: EiosAuthFailure) {
                if (error.problem == EiosAuthProblem.PASSWORD_REJECTED)
                    interruptedScheduleRequest = { refreshOpenedSchedule(choice) }
                openedScheduleFailed(key, error.message)
            } catch (error: EiosError) {
                openedScheduleFailed(key, error.message)
            } catch (_: Exception) {
                openedScheduleFailed(key, null)
            } finally {
                runtime.endPriority()
                openRequests.remove(key)
                val session = repository.session
                if (session != null && session.login == account.login && session.access != account.access &&
                    key !in manualRequests
                )
                    synchronizeInBackground()
            }
        }
        openRequests[key] = job
        job.start()
    }

    private fun showOpenedSchedule(table: TimeTable, replace: Boolean = false) = screen.update {
        if (it.openedSchedule?.key != table.choice.key || table.choice.key in manualRequests ||
            (!replace && screenStarted && it.schedule != null)
        ) it
        else it.copy(schedule = table, saved = (listOf(table) + it.saved).distinctBy { table -> table.choice.key })
    }

    private fun openedScheduleFailed(key: Pair<ScheduleKind, Int>, message: String?) = screen.update {
        if (it.logoutPending) it
        else it.copy(
            refreshErrors = it.refreshErrors + key,
            message = if (it.openedSchedule?.key == key && it.schedule == null) message else it.message
        )
    }

    private fun runScheduleOperation(action: suspend () -> Unit) = runOperation {
        val previous = repository.session
        try {
            action()
        } catch (error: EiosRecoveryCodeRequired) {
            interruptedScheduleRequest = action
            throw error
        } catch (error: EiosAuthFailure) {
            if (error.problem == EiosAuthProblem.PASSWORD_REJECTED) interruptedScheduleRequest = action
            throw error
        } finally {
            val current = repository.session
            if (current?.access != null && current.access != previous?.access) synchronizeInBackground()
        }
    }

    private fun runOperation(action: suspend () -> Unit) {
        if (!screen.value.ready || screen.value.busy || screen.value.logoutPending) return
        screen.update { it.copy(busy = true, message = null) }
        accountOperation = viewModelScope.launch {
            runtime.beginPriority()
            var message: String? = null
            try {
                operations.withLock { action() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: EiosRecoveryCodeRequired) {
                requireRecoveryCode()
            } catch (_: EiosAuthFailure) {
                // The shared authorization state already carries the error.
            } catch (error: EiosError) {
                message = error.message
            } catch (error: AuthStorageUnavailable) {
                message = error.message
            } catch (_: Exception) {
                message = "Не удалось прочитать или сохранить данные."
            } finally {
                runtime.endPriority()
                screen.update { if (it.logoutPending) it else it.copy(busy = false, message = message ?: it.message) }
            }
        }
    }
}
