package ru.schedulekemsu.app.presentation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.EiosRecoveryCodeRequired
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.ProfileDiagnostics
import ru.schedulekemsu.app.ProfileRequest
import ru.schedulekemsu.app.ScheduleRepository
import ru.schedulekemsu.app.ui.state.ScreenState
import kotlin.coroutines.CoroutineContext

internal class ProfileController(
    private val screen: MutableStateFlow<ScreenState>,
    private val scope: CoroutineScope,
    private val repository: ScheduleRepository,
    private val network: NetworkCoordinator,
    private val accountContext: () -> CoroutineContext,
    private val online: () -> Boolean,
    private val screenStarted: () -> Boolean
) {
    private class NetworkJob(val job: Job, val work: NetworkWork)

    private var profileRequest: NetworkJob? = null
    private var applyProfileImmediately = false
    private val profileRequestLock = Any()

    fun activeRequests(): List<Job> = listOfNotNull(profileRequest?.job)

    fun retryProfile() = refreshProfile(immediate = true, userRequested = true)

    private fun profileStudiesLogin(state: ScreenState): String? =
        repository.session?.login.takeIf {
            state.hasSession && state.accountType == AccountType.STUDENT && !state.logoutPending && !state.cacheClearing
        }

    fun observeProfileStudies() {
        scope.launch {
            val accounts = screen.map(::profileStudiesLogin).distinctUntilChanged()
            accounts.combine(repository.profileStudyChanges) { login, _ -> login }.collectLatest { login ->
                if (login == null || profileStudiesLogin(screen.value) != login) return@collectLatest
                screen.update { it.copy(profileStudiesLoading = true) }
                val studies = try {
                    repository.readProfileStudies(login)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    ProfileDiagnostics.log("own_groups", "cache_read_error=${ProfileDiagnostics.failure(error)}")
                    null
                }
                screen.update {
                    if (profileStudiesLogin(it) != login) it
                    else it.copy(profileStudies = studies ?: it.profileStudies.orEmpty(), profileStudiesLoading = false)
                }
            }
        }
    }

    fun applySavedProfile() {
        val profile = repository.cachedProfile() ?: return
        screen.update {
            if (it.logoutPending || it.cacheClearing || repository.session?.role != profile.role) it
            else it.copy(profile = profile)
        }
    }

    fun refreshProfile(immediate: Boolean = false, userRequested: Boolean = false) {
        if (screen.value.cacheClearing || !screen.value.hasSession || screen.value.logoutPending) return
        val account = repository.session ?: return
        if (screen.value.profile?.role != account.role && screen.value.profile != null) {
            screen.update { if (it.logoutPending) it else it.copy(profile = null, profileStudies = null) }
        }
        synchronized(profileRequestLock) {
            profileRequest?.let { active ->
                if (userRequested) network.promote(active.work, NetworkPriority.INTERACTIVE)
                if (immediate) {
                    applyProfileImmediately = true
                    applySavedProfile()
                }
                return
            }
        }
        if (repository.authorization.value.phase.waitsForUser) {
            if (screen.value.profile == null) screen.update {
                it.copy(
                    profileMessage = repository.authorization.value.problem?.message ?: "Восстановите вход, чтобы загрузить данные профиля.",
                    profileRetryable = true
                )
            }
            return
        }
        applyProfileImmediately = immediate
        if (immediate) applySavedProfile()
        lateinit var request: Job
        val work = NetworkWork(if (userRequested) NetworkPriority.INTERACTIVE else NetworkPriority.SYNC)
        request = scope.launch(work + accountContext(), start = CoroutineStart.LAZY) {
            val stillCurrent = {
                val current = repository.session
                current?.login == account.login && current.role == account.role &&
                    current.teacherName == account.teacherName && !screen.value.logoutPending &&
                    !screen.value.cacheClearing
            }
            ProfileDiagnostics.log("profile", "load_start")
            try {
                val localProfile = repository.profileCache(stillCurrent)
                if (!stillCurrent()) return@launch
                val profileCache = localProfile?.profile
                ProfileDiagnostics.log("profile_cache", "read_ok cached=${profileCache != null} photo_cached=${profileCache?.photo != null}")
                if (!online()) {
                    ProfileDiagnostics.log("profile", "offline_skip")
                    val hasLocalProfile = localProfile?.hasLocalData == true
                    screen.update { if (stillCurrent()) it.copy(
                        profile = profileCache,
                        profileLoading = false,
                        profileCacheReading = false,
                        profileMessage = if (hasLocalProfile)
                            "Нет интернета. Показаны сохранённые данные."
                        else "Профиль ещё не загружен. Подключитесь к интернету.",
                        profileRetryable = !hasLocalProfile
                    ) else it }
                    return@launch
                }
                if (repository.authorization.value.phase.waitsForUser) {
                    screen.update { if (stillCurrent()) it.copy(
                        profile = profileCache,
                        profileLoading = false,
                        profileCacheReading = false,
                        profileMessage = if (profileCache == null)
                            repository.authorization.value.problem?.message ?: "Восстановите вход, чтобы загрузить данные профиля."
                        else it.profileMessage,
                        profileRetryable = profileCache == null
                    ) else it }
                    return@launch
                }
                if (!userRequested && profileCache != null && localProfile?.isFresh == true) {
                    ProfileDiagnostics.log("profile", "fresh_skip")
                    screen.update { if (stillCurrent()) it.copy(
                        profile = profileCache,
                        profileLoading = false,
                        profileCacheReading = false,
                        profileMessage = null,
                        profileRetryable = false
                    ) else it }
                    return@launch
                }
                screen.update { it.copy(profileLoading = true, profileCacheReading = true, profileMessage = null, profileRetryable = false) }
                screen.update { if (stillCurrent()) it.copy(profile = profileCache, profileCacheReading = false) else it }
                val pending = buildSet {
                    add(ProfileRequest.IDENTITY)
                    if (account.role == AccountType.STUDENT) add(ProfileRequest.OWN_GROUPS)
                    if (account.role == AccountType.TEACHER) add(ProfileRequest.EMPLOYEE_INFO)
                    if (profileCache?.photo == null) add(ProfileRequest.USER_INFO)
                }
                screen.update { it.copy(pendingProfileParts = pending) }
                repository.profile(
                    previous = profileCache,
                    refreshOwnGroups = immediate,
                    onPartFinished = { part ->
                        if (stillCurrent()) screen.update { it.copy(pendingProfileParts = it.pendingProfileParts - part) }
                    },
                    stillCurrent = stillCurrent,
                    onPart = { updated ->
                        if (!stillCurrent()) throw CancellationException()
                        ProfileDiagnostics.log("profile_cache", "saved photo_present=${updated.photo != null}")
                        screen.update {
                            if (!stillCurrent()) return@update it
                            val current = if (updated.role == AccountType.STUDENT) it.withAccount(repository.session) else it
                            val parts = if (ProfileRequest.IDENTITY in current.pendingProfileParts) {
                                val base = current.pendingProfileParts - ProfileRequest.OWN_GROUPS - ProfileRequest.EMPLOYEE_INFO
                                when (updated.role) {
                                    AccountType.STUDENT -> base + ProfileRequest.OWN_GROUPS
                                    AccountType.TEACHER -> base + ProfileRequest.EMPLOYEE_INFO
                                    null -> base
                                }
                            } else current.pendingProfileParts
                            val profile = if (applyProfileImmediately || !screenStarted() || profileCache == null) updated
                                else current.profile
                            current.copy(profile = profile, pendingProfileParts = parts, profileRetryable = false)
                        }
                    }
                )
            } catch (cancelled: CancellationException) {
                ProfileDiagnostics.log("profile", "cancelled")
                throw cancelled
            } catch (_: EiosRecoveryCodeRequired) {
                // Recovery starts on a manual schedule refresh.
                if (stillCurrent() && screen.value.profile == null) {
                    screen.update { it.copy(
                        profileMessage = repository.authorization.value.problem?.message
                            ?: "Восстановите вход, чтобы загрузить данные профиля.",
                        profileRetryable = true
                    ) }
                }
            } catch (error: Exception) {
                ProfileDiagnostics.log("profile", "load_error=${ProfileDiagnostics.failure(error)}")
                if (stillCurrent()) screen.update {
                    val hasProfile = it.profile != null
                    it.copy(
                        profileMessage = if (hasProfile)
                            "Не удалось полностью обновить профиль. Доступные сохранённые данные показаны ниже."
                        else "Не удалось загрузить данные аккаунта.",
                        profileRetryable = !hasProfile
                    )
                }
            } finally {
                if (stillCurrent()) {
                    screen.update {
                        it.copy(
                            profileLoading = false, profileCacheReading = false, pendingProfileParts = emptySet(),
                            profile = repository.cachedProfile()
                        )
                    }
                }
            }
        }
        synchronized(profileRequestLock) {
            if (profileRequest != null) {
                request.cancel()
                return
            }
            profileRequest = NetworkJob(request, work)
        }
        request.invokeOnCompletion {
            synchronized(profileRequestLock) {
                if (profileRequest?.job === request) profileRequest = null
            }
        }
        request.start()
    }
}
