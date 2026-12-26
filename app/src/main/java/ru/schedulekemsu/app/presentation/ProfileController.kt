package ru.schedulekemsu.app.presentation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.FailedOperation
import ru.schedulekemsu.app.failureFor
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.ProfileDiagnostics
import ru.schedulekemsu.app.ProfileRequest
import ru.schedulekemsu.app.ScheduleRepository
import ru.schedulekemsu.app.data.profile.ProfileRepository
import ru.schedulekemsu.app.ui.state.ScreenState
import kotlin.coroutines.CoroutineContext

internal class ProfileController(
    private val screen: MutableStateFlow<ScreenState>,
    private val scope: CoroutineScope,
    private val repository: ScheduleRepository,
  private val profileRepository: ProfileRepository,
    private val network: NetworkCoordinator,
    private val accountContext: () -> CoroutineContext,
    private val online: () -> Boolean,
    private val screenStarted: () -> Boolean,
    private val onAccountChanged: () -> Unit = {}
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
      val changes = profileRepository.profileStudyChanges
      accounts
        .combine(changes) { login, _ -> login }
        .collectLatest { login ->
                if (login == null || profileStudiesLogin(screen.value) != login) return@collectLatest
                screen.update { it.copy(profileStudiesLoading = true) }
                val studies = try {
            profileRepository.readProfileStudies(login)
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
    val profile = profileRepository.cachedProfile()
    if (profile == null) {
      return
    }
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
            screen.update {
                it.copy(
                    profileMessage = "Восстановите вход, чтобы загрузить данные профиля.",
                    profileRetryable = false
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
                synchronized(profileRequestLock) { profileRequest?.job === request } &&
                    current?.login == account.login && current.role == account.role &&
                    current.teacherName == account.teacherName && !screen.value.logoutPending &&
                    !screen.value.cacheClearing
            }
            ProfileDiagnostics.log("profile", "load_start")
            try {
        val localProfile = profileRepository.profileCache(stillCurrent)
        if (!stillCurrent()) {
          return@launch
        }
                val profileCache = localProfile?.profile ?: screen.value.profile?.takeIf { screen.value.hasSameAccount(account) }
                ProfileDiagnostics.log("profile_cache", "read_ok cached=${profileCache != null} photo_cached=${profileCache?.photo != null}")
                if (!online()) {
                    ProfileDiagnostics.log("profile", "offline_skip")
                    val hasLocalProfile = profileCache != null || localProfile?.hasLocalData == true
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
                        profileMessage = "Восстановите вход, чтобы загрузить данные профиля.",
                        profileRetryable = false
                    ) else it }
                    return@launch
                }
                if (!userRequested && profileCache != null && localProfile?.isFresh == true) {
                    ProfileDiagnostics.log("profile", "fresh_skip")
                    screen.update { if (stillCurrent()) it.copy(
                        profile = profileCache,
                        profileLoading = false,
                        profileCacheReading = false,
                        profileMessage = if (it.profileRetryable) it.profileMessage else null
                    ) else it }
                    return@launch
                }
                screen.update { it.copy(profileLoading = true, profileCacheReading = true) }
                screen.update { if (stillCurrent()) it.copy(profile = profileCache, profileCacheReading = false) else it }
                val pending = buildSet {
                    add(ProfileRequest.IDENTITY)
                    if (account.role == AccountType.STUDENT) add(ProfileRequest.OWN_GROUPS)
                    if (account.role == AccountType.TEACHER) add(ProfileRequest.EMPLOYEE_INFO)
                    if (profileCache?.photo == null) add(ProfileRequest.USER_INFO)
                }
                screen.update { it.copy(pendingProfileParts = pending) }
        profileRepository.profile(
                    previous = profileCache,
                    refreshOwnGroups = immediate,
                    onPartFinished = { part ->
                        if (stillCurrent()) screen.update { it.copy(pendingProfileParts = it.pendingProfileParts - part) }
                    },
                    stillCurrent = stillCurrent,
          forceRefresh = userRequested,
                    onPart = { updated ->
                        if (!stillCurrent()) throw CancellationException()
                        ProfileDiagnostics.log("profile_cache", "saved photo_present=${updated.photo != null}")
                        val session = repository.session ?: throw CancellationException()
                        if (!screen.value.hasSameAccount(session) && !screen.value.resolvesStudent(session)) {
                            onAccountChanged()
                        }
                        screen.update {
                            if (!stillCurrent()) return@update it
                            val current = it.withAccount(session)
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
                            current.copy(profile = profile, pendingProfileParts = parts)
                        }
                    }
                )
                if (stillCurrent()) screen.update { it.copy(profileMessage = null, profileRetryable = false) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                coroutineContext.ensureActive()
                if (!stillCurrent()) return@launch
                val hasProfile = screen.value.profile != null || !screen.value.profileStudies.isNullOrEmpty()
                val failure = error.failureFor(FailedOperation.PROFILE, hasProfile, repository.authorization.value.phase).record()
                screen.update {
                    if (!stillCurrent()) it else it.copy(
                        profileMessage = when {
                            failure.recovery != null -> "Восстановите вход, чтобы загрузить данные профиля."
                            hasProfile -> "Не удалось полностью обновить профиль. Доступные сохранённые данные показаны ниже."
                            else -> failure.message
                        },
                        profileRetryable = failure.recovery == null
                    )
                }
            } finally {
                if (stillCurrent()) {
                    screen.update {
                        it.copy(
                            profileLoading = false, profileCacheReading = false, pendingProfileParts = emptySet(),
              profile = profileRepository.cachedProfile() ?: it.profile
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
