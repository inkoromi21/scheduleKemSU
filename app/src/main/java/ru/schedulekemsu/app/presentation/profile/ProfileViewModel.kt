package ru.schedulekemsu.app.presentation.profile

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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.schedulekemsu.app.FailedOperation
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkFailureKind
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.ProfileCache
import ru.schedulekemsu.app.ProfileDiagnostics
import ru.schedulekemsu.app.ProfileRequest
import ru.schedulekemsu.app.UserProfile
import ru.schedulekemsu.app.awaitScheduleResult
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.data.profile.ProfileRepository
import ru.schedulekemsu.app.data.study.StudyRepository
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.failureFor

/**
 * Owns user profile loading, progressive updates, own study metadata, offline profile fallback,
 * and retry handling without depending on other ViewModels.
 */
internal class ProfileViewModel(
  private val studyRepository: StudyRepository,
  private val profileRepository: ProfileRepository,
  private val authRepository: AuthRepository,
  private val network: NetworkCoordinator,
  networkStatus: NetworkStatusProvider,
  private val accountStorageContextProvider: () -> CoroutineContext = { EmptyCoroutineContext },
  coroutineScope: CoroutineScope? = null,
) : ViewModel(coroutineScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)) {
  private class ActiveProfileRequest(
    val job: Job,
    val work: NetworkWork,
    var applyImmediately: Boolean,
  )

  private val localState = MutableStateFlow(
    ProfileUiState(
      account = authRepository.currentAccount(),
      profile = profileRepository.cachedProfile()
    ),
  )
  private val connections = networkStatus.connections
    .stateIn(viewModelScope, SharingStarted.Eagerly, networkStatus.current())

  private val requestLock = Any()
  private var activeRequest: ActiveProfileRequest? = null

  @Volatile
  private var screenStarted = false

  @Volatile
  private var backgrounded = false

  @Volatile
  private var pendingBackgroundReconnect = false

  @Volatile
  private var profileScreenVisible = false

  val uiState: StateFlow<ProfileUiState> = combine(
    localState,
    authRepository.state,
    connections,
  ) { local, session, connection ->
    val owned = when {
      local.account == session.account -> local

      local.account?.matchesScheduleAccount(session.account) == true -> local.copy(
        account = session.account,
        profile = session.account?.let { current ->
          local.profile?.let { cached -> refineProfileForAccount(cached, current) }
        },
      )

      else -> ProfileUiState(account = session.account)
    }
    owned.copy(authorization = session.authorization, offline = !connection.online)
  }.stateIn(
    scope = viewModelScope,
    started = SharingStarted.Eagerly,
    initialValue = localState.value.copy(
      authorization = authRepository.state.value.authorization,
      offline = !connections.value.online,
    ),
  )

  init {
    observeSessionState()
    observeProfileRepositoryCache()
    observeProfileStudies()
    observeNetworkChanges()
  }

  fun onScreenStarted() {
    screenStarted = true
    backgrounded = false
    val shouldRefresh = pendingBackgroundReconnect
    pendingBackgroundReconnect = false
    applySavedProfile()
    if (shouldRefresh &&
      profileScreenVisible &&
      connections.value.online &&
      authRepository.currentAccount() != null
    ) {
      refreshProfile(immediate = true)
    }
  }

  fun onScreenStopped() {
    screenStarted = false
    backgrounded = true
    applySavedProfile()
  }

  fun onProfileScreenVisible(visible: Boolean) {
    val becameVisible = visible && !profileScreenVisible
    profileScreenVisible = visible
    if (becameVisible) {
      refreshProfile(immediate = true)
    }
  }

  fun retryProfile() {
    refreshProfile(immediate = true, userRequested = true)
  }

  fun refreshProfile(immediate: Boolean = false, userRequested: Boolean = false) {
    val account = authRepository.currentAccount() ?: return
    if (localState.value.account?.matchesScheduleAccount(account) != true) {
      return
    }
    if (promoteExistingRequest(immediate, userRequested)) {
      return
    }
    if (authRepository.authorization.value.phase.waitsForUser) {
      localState.update { current ->
        if (current.account != account) {
          return@update current
        }
        current.copy(
          profileMessage = AUTH_REQUIRED_MESSAGE,
          profileRetryable = false,
        )
      }
      return
    }
    if (immediate) {
      applySavedProfile()
    }
    startProfileRequest(account, immediate, userRequested)
  }

  override fun onCleared() {
    cancelProfileRequest()
    super.onCleared()
  }

  private fun observeSessionState() {
    viewModelScope.launch {
      var wasWaiting = authRepository.state.value.authorization.phase.waitsForUser
      authRepository.state.collect { sessionState ->
        val account = sessionState.account
        val waitsForUser = sessionState.authorization.phase.waitsForUser
        if (localState.value.account != account) {
          val continuingSession = account != null &&
            localState.value.account?.matchesScheduleAccount(account) == true
          if (continuingSession) {
            localState.update { current ->
              if (current.account?.matchesScheduleAccount(account) == true) {
                current.copy(
                  account = account,
                  profile = current.profile?.let { cached ->
                    refineProfileForAccount(cached, account)
                  },
                )
              } else {
                current
              }
            }
          } else {
            cancelProfileRequest()
            val cached = if (account != null) {
              profileRepository.cachedProfile()
            } else {
              null
            }
            localState.update { current ->
              if (current.account == account) {
                current
              } else {
                ProfileUiState(account = account, profile = cached)
              }
            }
            if (profileScreenVisible && account != null) {
              refreshProfile(immediate = true)
            }
          }
        } else if (wasWaiting && !waitsForUser && profileScreenVisible &&
          connections.value.online
        ) {
          refreshProfile(immediate = true)
        }
        wasWaiting = waitsForUser
      }
    }
  }

  private fun observeProfileRepositoryCache() {
    viewModelScope.launch {
      var previousGeneration = profileRepository.state.value.sessionGeneration
      profileRepository.state.collect { snapshot ->
        val account = authRepository.currentAccount()
        val clearedExternally = previousGeneration != null &&
          previousGeneration == account?.sessionGeneration &&
          snapshot.sessionGeneration == null &&
          snapshot.profile == null
        previousGeneration = snapshot.sessionGeneration
        if (account == null) {
          return@collect
        }
        if (clearedExternally) {
          cancelProfileRequest()
          localState.update {
            if (it.account == account) {
              ProfileUiState(account = account)
            } else {
              it
            }
          }
          return@collect
        }
        val matchingProfile = snapshot.profile?.takeIf { cached ->
          snapshot.sessionGeneration == account.sessionGeneration &&
            snapshot.login == account.login &&
            cached.matchesAccount(account.role, account.userId)
        }
        if (matchingProfile != null && (localState.value.profile == null || !screenStarted)) {
          localState.update { current ->
            if (current.account?.matchesScheduleAccount(account) == true &&
              isSameAccount(account)
            ) {
              current.copy(profile = matchingProfile)
            } else {
              current
            }
          }
        }
      }
    }
  }

  private fun observeProfileStudies() {
    viewModelScope.launch {
      val studentAccounts = localState
        .map { sessionState ->
          sessionState.account?.takeIf { account -> account.role == AccountType.STUDENT }
        }
        .distinctUntilChanged()
      val changes = studyRepository.profileStudyChanges.onStart { emit(0) }
      studentAccounts.combine(changes) { account, _ -> account }
        .collectLatest { account ->
          if (account == null || !isSameAccount(account)) {
            return@collectLatest
          }
          localState.update { current ->
            if (current.account == account && isSameAccount(account)) {
              current.copy(profileStudiesLoading = true)
            } else {
              current
            }
          }
          val studies = try {
            studyRepository.readProfileStudies(account.login)
          } catch (cancelled: CancellationException) {
            throw cancelled
          } catch (error: Exception) {
            ProfileDiagnostics.log(
              "own_groups",
              "cache_read_error=${ProfileDiagnostics.failure(error)}",
            )
            null
          }
          localState.update { current ->
            if (current.account != account || !isSameAccount(account)) {
              current
            } else {
              current.copy(
                profileStudies = studies ?: current.profileStudies.orEmpty(),
                profileStudiesLoading = false,
              )
            }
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
        if (!connection.online) {
          pendingBackgroundReconnect = false
        } else if (reconnected && profileScreenVisible && authRepository.currentAccount() != null) {
          if (backgrounded) {
            pendingBackgroundReconnect = true
          } else {
            refreshProfile(immediate = true)
          }
        }
      }
    }
  }

  private fun applySavedProfile() {
    val account = authRepository.currentAccount() ?: return
    val cached = profileRepository.cachedProfile() ?: return
    if (!cached.matchesAccount(account.role, account.userId)) {
      return
    }
    localState.update { current ->
      if (current.account?.matchesScheduleAccount(account) == true && isSameAccount(account)) {
        current.copy(profile = cached)
      } else {
        current
      }
    }
  }

  private fun promoteExistingRequest(immediate: Boolean, userRequested: Boolean): Boolean {
    val existing = synchronized(requestLock) {
      activeRequest?.also { request ->
        if (immediate) {
          request.applyImmediately = true
        }
      }
    } ?: return false
    if (userRequested) {
      network.promote(existing.work, NetworkPriority.INTERACTIVE)
    }
    if (immediate) {
      applySavedProfile()
    }
    return true
  }

  private fun startProfileRequest(
    account: AccountIdentity,
    immediate: Boolean,
    userRequested: Boolean,
  ) {
    val priority = if (userRequested) {
      NetworkPriority.INTERACTIVE
    } else {
      NetworkPriority.SYNC
    }
    val work = NetworkWork(priority)
    lateinit var job: Job
    job = viewModelScope.launch(
      context = work + accountStorageContextProvider(),
      start = CoroutineStart.LAZY,
    ) {
      runProfileRefresh(
        account = account,
        requestJob = job,
        immediate = immediate,
        userRequested = userRequested,
      )
    }
    var promotedWork: NetworkWork? = null
    val registered = synchronized(requestLock) {
      val existing = activeRequest
      when {
        existing != null -> {
          if (immediate) {
            existing.applyImmediately = true
          }
          if (userRequested) {
            promotedWork = existing.work
          }
          false
        }

        !isSameAccount(account) -> false

        else -> {
          activeRequest = ActiveProfileRequest(job, work, applyImmediately = immediate)
          true
        }
      }
    }
    if (!registered) {
      job.cancel()
      promotedWork?.let { activeWork ->
        network.promote(activeWork, NetworkPriority.INTERACTIVE)
      }
      return
    }
    job.invokeOnCompletion {
      synchronized(requestLock) {
        if (activeRequest?.job === job) {
          activeRequest = null
        }
      }
    }
    job.start()
  }

  private suspend fun runProfileRefresh(
    account: AccountIdentity,
    requestJob: Job,
    immediate: Boolean,
    userRequested: Boolean,
  ) {
    val stillCurrent = {
      synchronized(requestLock) { activeRequest?.job === requestJob } && isSameAccount(account)
    }
    ProfileDiagnostics.log("profile", "load_start")
    if (localState.value.profile == null) {
      localState.update { current ->
        if (!stillCurrent() || current.profile != null) {
          current
        } else {
          current.copy(profileCacheReading = true)
        }
      }
    }
    try {
      val timeout = if (immediate || userRequested) {
        FOREGROUND_TIMEOUT_MS
      } else {
        BACKGROUND_TIMEOUT_MS
      }
      awaitScheduleResult(timeout) {
        val localProfile = profileRepository.profileCache(stillCurrent)
        if (!stillCurrent()) {
          return@awaitScheduleResult
        }
        val cachedProfile = localProfile?.profile ?: localState.value.profile
        ProfileDiagnostics.log(
          "profile_cache",
          "read_ok cached=${cachedProfile != null} photo_cached=${cachedProfile?.photo != null}",
        )
        val handled = handleEarlyRefreshExit(
          stillCurrent = stillCurrent,
          cachedProfile = cachedProfile,
          localProfile = localProfile,
          userRequested = userRequested,
        )
        if (handled) {
          return@awaitScheduleResult
        }
        executeNetworkProfileLoad(
          account = account,
          requestJob = requestJob,
          cachedProfile = cachedProfile,
          immediate = immediate,
          userRequested = userRequested,
          stillCurrent = stillCurrent,
        )
        if (stillCurrent()) {
          localState.update { current ->
            if (!stillCurrent()) {
              return@update current
            }
            current.copy(profileMessage = null, profileRetryable = false)
          }
        }
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (error: Exception) {
      currentCoroutineContext().ensureActive()
      handleProfileRefreshError(error, stillCurrent)
    } finally {
      if (stillCurrent()) {
        localState.update { current ->
          if (!stillCurrent()) {
            return@update current
          }
          current.copy(
            profileLoading = false,
            profileCacheReading = false,
            pendingProfileParts = emptySet(),
            profile = profileRepository.cachedProfile() ?: current.profile,
          )
        }
      }
    }
  }

  private fun handleEarlyRefreshExit(
    stillCurrent: () -> Boolean,
    cachedProfile: UserProfile?,
    localProfile: ProfileCache?,
    userRequested: Boolean,
  ): Boolean {
    val offline = !connections.value.online
    val waiting = authRepository.authorization.value.phase.waitsForUser
    val fresh = !userRequested && cachedProfile != null && localProfile?.isFresh == true
    if (!offline && !waiting && !fresh) {
      return false
    }
    val hasLocalProfile = cachedProfile != null || localProfile?.hasLocalData == true
    localState.update { current ->
      if (!stillCurrent()) {
        return@update current
      }
      val message = when {
        offline && hasLocalProfile -> "Нет интернета. Показаны сохранённые данные."
        offline -> "Профиль ещё не загружен. Подключитесь к интернету."
        waiting -> AUTH_REQUIRED_MESSAGE
        else -> current.profileMessage.takeIf { current.profileRetryable }
      }
      current.copy(
        profile = cachedProfile,
        profileLoading = false,
        profileCacheReading = false,
        profileMessage = message,
        profileRetryable = if (offline) {
          !hasLocalProfile
        } else {
          !waiting && current.profileRetryable
        },
      )
    }
    return true
  }

  private suspend fun executeNetworkProfileLoad(
    account: AccountIdentity,
    requestJob: Job,
    cachedProfile: UserProfile?,
    immediate: Boolean,
    userRequested: Boolean,
    stillCurrent: () -> Boolean,
  ) {
    val pending = buildSet {
      add(ProfileRequest.IDENTITY)
      if (account.role == AccountType.STUDENT) {
        add(ProfileRequest.OWN_GROUPS)
      }
      if (account.role == AccountType.TEACHER) {
        add(ProfileRequest.EMPLOYEE_INFO)
      }
      if (cachedProfile?.photo == null) {
        add(ProfileRequest.USER_INFO)
      }
    }
    localState.update { current ->
      if (!stillCurrent()) {
        return@update current
      }
      current.copy(
        profile = cachedProfile,
        profileLoading = true,
        profileCacheReading = false,
        pendingProfileParts = pending,
      )
    }
    profileRepository.profile(
      previous = cachedProfile,
      refreshOwnGroups = immediate,
      onPartFinished = { part ->
        if (stillCurrent()) {
          localState.update { current ->
            if (!stillCurrent()) {
              return@update current
            }
            current.copy(pendingProfileParts = current.pendingProfileParts - part)
          }
        }
      },
      stillCurrent = stillCurrent,
      forceRefresh = userRequested,
      onPart = { updated ->
        if (!stillCurrent()) {
          throw CancellationException()
        }
        ProfileDiagnostics.log("profile_cache", "saved photo_present=${updated.photo != null}")
        localState.update { current ->
          if (!stillCurrent()) {
            return@update current
          }
          val parts = resolvePendingParts(current.pendingProfileParts, updated.role)
          val applyNow = shouldApplyImmediately(requestJob)
          val displayedProfile = if (applyNow || !screenStarted || cachedProfile == null) {
            updated
          } else {
            current.profile
          }
          current.copy(profile = displayedProfile, pendingProfileParts = parts)
        }
      },
    )
  }

  private fun shouldApplyImmediately(requestJob: Job): Boolean = synchronized(requestLock) {
    val active = activeRequest
    active != null && active.job === requestJob && active.applyImmediately
  }

  private fun resolvePendingParts(
    currentParts: Set<ProfileRequest>,
    role: AccountType?,
  ): Set<ProfileRequest> {
    if (ProfileRequest.IDENTITY !in currentParts) {
      return currentParts
    }
    val base = currentParts - ProfileRequest.OWN_GROUPS - ProfileRequest.EMPLOYEE_INFO
    return when (role) {
      AccountType.STUDENT -> base + ProfileRequest.OWN_GROUPS
      AccountType.TEACHER -> base + ProfileRequest.EMPLOYEE_INFO
      null -> base
    }
  }

  private fun handleProfileRefreshError(error: Exception, stillCurrent: () -> Boolean) {
    if (!stillCurrent()) {
      return
    }
    val hasProfile = localState.value.profile != null ||
      !localState.value.profileStudies.isNullOrEmpty()
    val failure = error.failureFor(
      FailedOperation.PROFILE,
      hasProfile,
      authRepository.authorization.value.phase,
    ).record()
    val message = when {
      failure.recovery != null -> AUTH_REQUIRED_MESSAGE

      hasProfile && failure.category == NetworkFailureKind.OTHER ->
        "Не удалось полностью обновить профиль. Доступные сохранённые данные показаны ниже."

      else -> failure.message
    }
    localState.update { current ->
      if (!stillCurrent()) {
        current
      } else {
        current.copy(
          profileMessage = message,
          profileRetryable = failure.retryable,
        )
      }
    }
  }

  private fun cancelProfileRequest() {
    val active = synchronized(requestLock) {
      activeRequest?.also { activeRequest = null }
    }
    active?.job?.cancel()
  }

  private fun refineProfileForAccount(
    cached: UserProfile,
    account: AccountIdentity,
  ): UserProfile? {
    if (!cached.matchesAccount(account.role, account.userId)) {
      return null
    }
    val refinedRole = if (cached.role == null && account.role == AccountType.STUDENT) {
      AccountType.STUDENT
    } else {
      cached.role
    }
    val refinedUserId = cached.userId ?: account.userId
    return if (refinedRole == cached.role && refinedUserId == cached.userId) {
      cached
    } else {
      cached.copy(role = refinedRole, userId = refinedUserId)
    }
  }

  private fun isSameAccount(expected: AccountIdentity): Boolean =
    expected.matchesScheduleAccount(authRepository.currentAccount())

  private companion object {
    const val AUTH_REQUIRED_MESSAGE = "Восстановите вход, чтобы загрузить данные профиля."
    const val FOREGROUND_TIMEOUT_MS = 60_000L
    const val BACKGROUND_TIMEOUT_MS = 180_000L
  }
}
