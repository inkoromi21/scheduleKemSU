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
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.FailedOperation
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.ProfileCache
import ru.schedulekemsu.app.ProfileDiagnostics
import ru.schedulekemsu.app.ProfileRequest
import ru.schedulekemsu.app.ProfileStudy
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.UserProfile
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.data.profile.ProfileRepository
import ru.schedulekemsu.app.data.schedule.ScheduleRepository as DomainScheduleRepository
import ru.schedulekemsu.app.data.settings.SettingsRepository
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.failureFor
import ru.schedulekemsu.app.matchesTeacher

/**
 * Owns user profile loading, progressive updates, own study metadata, offline profile fallback,
 * retry handling, and student subgroup selection without depending on other ViewModels.
 */
internal class ProfileViewModel(
  private val profileRepository: ProfileRepository,
  private val authRepository: AuthRepository,
  private val settingsRepository: SettingsRepository,
  private val scheduleRepository: DomainScheduleRepository,
  private val network: NetworkCoordinator,
  private val networkStatus: NetworkStatusProvider,
  private val accountStorageContextProvider: () -> CoroutineContext = { EmptyCoroutineContext },
  coroutineScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) : ViewModel(coroutineScope) {
  private class ActiveProfileRequest(val job: Job, val work: NetworkWork)

  private data class LocalProfileUiState(
    val profile: UserProfile? = null,
    val profileStudies: List<ProfileStudy>? = null,
    val profileStudiesLoading: Boolean = false,
    val profileLoading: Boolean = false,
    val profileCacheReading: Boolean = false,
    val pendingProfileParts: Set<ProfileRequest> = emptySet(),
    val profileMessage: String? = null,
    val profileRetryable: Boolean = false,
    val subgroupWrites: Set<Int> = emptySet(),
    val subgroupMessage: String? = null,
  )

  private val localState = MutableStateFlow(
    LocalProfileUiState(profile = profileRepository.cachedProfile()),
  )
  private val connections = networkStatus.connections
    .stateIn(viewModelScope, SharingStarted.Eagerly, networkStatus.current())

  private val requestLock = Any()
  private var activeRequest: ActiveProfileRequest? = null
  private var applyImmediately = false
  private val subgroupWriteJobs = mutableMapOf<Int, Job>()

  @Volatile
  private var screenStarted = false

  @Volatile
  private var profileScreenVisible = false

  val uiState: StateFlow<ProfileUiState> = combine(
    localState,
    authRepository.state,
    connections,
    scheduleRepository.localCache,
    settingsRepository.selectedSubgroups,
  ) { local, sessionState, connection, scheduleCache, savedSubgroups ->
    val account = sessionState.account
    val personalSchedules = filterPersonalSchedules(scheduleCache.schedules, account)
    ProfileUiState(
      hasSession = account != null,
      accountType = account?.role,
      authorization = sessionState.authorization,
      offline = !connection.online,
      profile = local.profile?.takeIf { cached -> account != null && cached.role == account.role },
      profileStudies = if (account?.role == AccountType.STUDENT) local.profileStudies else null,
      profileStudiesLoading = account?.role == AccountType.STUDENT && local.profileStudiesLoading,
      profileLoading = local.profileLoading,
      profileCacheReading = local.profileCacheReading,
      pendingProfileParts = local.pendingProfileParts,
      profileMessage = local.profileMessage,
      profileRetryable = local.profileRetryable,
      personalSchedules = personalSchedules,
      savedSubgroups = if (account != null) savedSubgroups else emptyMap(),
      subgroupWrites = local.subgroupWrites,
      subgroupMessage = local.subgroupMessage,
    )
  }.stateIn(
    scope = viewModelScope,
    started = SharingStarted.Eagerly,
    initialValue = buildInitialState(),
  )

  init {
    observeSessionState()
    observeProfileRepositoryCache()
    observeProfileStudies()
    observeNetworkChanges()
  }

  fun onScreenStarted() {
    screenStarted = true
    applySavedProfile()
  }

  fun onScreenStopped() {
    screenStarted = false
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
    if (localState.value.profile != null && localState.value.profile?.role != account.role) {
      localState.update { current -> current.copy(profile = null, profileStudies = null) }
    }
    if (promoteExistingRequest(immediate, userRequested)) {
      return
    }
    if (authRepository.authorization.value.phase.waitsForUser) {
      localState.update { current ->
        current.copy(
          profileMessage = AUTH_REQUIRED_MESSAGE,
          profileRetryable = false,
        )
      }
      return
    }
    applyImmediately = immediate
    if (immediate) {
      applySavedProfile()
    }
    startProfileRequest(account, immediate, userRequested)
  }

  fun selectSubgroup(groupId: Int, subgroupId: Int?) {
    val account = authRepository.currentAccount() ?: return
    if (account.role != AccountType.STUDENT) {
      return
    }
    val personal = filterPersonalSchedules(scheduleRepository.localCache.value.schedules, account)
    val group = personal.singleOrNull { table -> table.choice.id == groupId } ?: return
    if (subgroupId != null && subgroupId !in group.subgroupNamesById) {
      return
    }
    val job = createSubgroupWriteJob(account, groupId, subgroupId)
    synchronized(requestLock) {
      if (groupId in subgroupWriteJobs) {
        job.cancel()
        return
      }
      subgroupWriteJobs[groupId] = job
    }
    job.start()
  }

  override fun onCleared() {
    cancelAllOperations()
    super.onCleared()
  }

  private fun buildInitialState(): ProfileUiState {
    val sessionState = authRepository.state.value
    val account = sessionState.account
    return ProfileUiState(
      hasSession = account != null,
      accountType = account?.role,
      authorization = sessionState.authorization,
      offline = !connections.value.online,
      profile = localState.value.profile?.takeIf { cached ->
        account != null && cached.role == account.role
      },
      personalSchedules = filterPersonalSchedules(
        scheduleRepository.localCache.value.schedules,
        account,
      ),
      savedSubgroups = if (account != null) {
        settingsRepository.selectedSubgroups.value
      } else {
        emptyMap()
      },
    )
  }

  private fun observeSessionState() {
    viewModelScope.launch {
      var observedAccount = authRepository.state.value.account
      var wasWaiting = authRepository.state.value.authorization.phase.waitsForUser
      authRepository.state.collect { sessionState ->
        val previousAccount = observedAccount
        val account = sessionState.account
        val waitsForUser = sessionState.authorization.phase.waitsForUser
        val generationChanged = account?.sessionGeneration != previousAccount?.sessionGeneration
        val roleResolved = previousAccount != null &&
          account != null &&
          previousAccount.sessionGeneration == account.sessionGeneration &&
          previousAccount.role != account.role
        observedAccount = account
        if (account == null) {
          wasWaiting = waitsForUser
          cancelAllOperations()
          localState.value = LocalProfileUiState()
          return@collect
        }
        if (generationChanged || roleResolved) {
          cancelAllOperations()
          localState.value = LocalProfileUiState(profile = profileRepository.cachedProfile())
          wasWaiting = waitsForUser
          loadPersistedSubgroups(account)
          if (profileScreenVisible) {
            refreshProfile(immediate = true)
          }
          return@collect
        }
        if (wasWaiting && !waitsForUser && profileScreenVisible && connections.value.online) {
          refreshProfile(immediate = true)
        }
        wasWaiting = waitsForUser
      }
    }
  }

  private fun observeProfileRepositoryCache() {
    viewModelScope.launch {
      var hadCachedData = profileRepository.state.value.sessionGeneration != null
      profileRepository.state.collect { snapshot ->
        val account = authRepository.currentAccount()
        val clearedExternally = hadCachedData &&
          snapshot.sessionGeneration == null &&
          snapshot.profile == null
        hadCachedData = snapshot.sessionGeneration != null || snapshot.profile != null
        if (account == null) {
          return@collect
        }
        if (clearedExternally) {
          cancelProfileRequest()
          localState.update { current ->
            current.copy(
              profile = null,
              profileStudies = null,
              profileStudiesLoading = false,
              profileLoading = false,
              profileCacheReading = false,
              pendingProfileParts = emptySet(),
              profileMessage = null,
              profileRetryable = false,
            )
          }
          return@collect
        }
        val matchingProfile = snapshot.profile?.takeIf { cached ->
          snapshot.sessionGeneration == account.sessionGeneration &&
            snapshot.login == account.login &&
            cached.role == account.role
        }
        if (matchingProfile != null && (localState.value.profile == null || !screenStarted)) {
          localState.update { current -> current.copy(profile = matchingProfile) }
        }
      }
    }
  }

  private fun observeProfileStudies() {
    viewModelScope.launch {
      val studentAccounts = authRepository.state
        .map { sessionState ->
          sessionState.account?.takeIf { account -> account.role == AccountType.STUDENT }
        }
        .distinctUntilChanged()
      val changes = profileRepository.profileStudyChanges.onStart { emit(0) }
      studentAccounts.combine(changes) { account, _ -> account }
        .collectLatest { account ->
          if (account == null || !isSameAccount(account)) {
            return@collectLatest
          }
          localState.update { current -> current.copy(profileStudiesLoading = true) }
          val studies = try {
            profileRepository.readProfileStudies(account.login)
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
            if (!isSameAccount(account)) {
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
        if (reconnected && profileScreenVisible && authRepository.currentAccount() != null) {
          refreshProfile(immediate = true)
        }
      }
    }
  }

  private fun applySavedProfile() {
    val account = authRepository.currentAccount() ?: return
    val cached = profileRepository.cachedProfile() ?: return
    if (cached.role != account.role) {
      return
    }
    localState.update { current -> current.copy(profile = cached) }
  }

  private fun promoteExistingRequest(immediate: Boolean, userRequested: Boolean): Boolean {
    val existing = synchronized(requestLock) {
      activeRequest?.also {
        if (immediate) {
          applyImmediately = true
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
    val priority = if (userRequested) NetworkPriority.INTERACTIVE else NetworkPriority.SYNC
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
    synchronized(requestLock) {
      if (activeRequest != null) {
        job.cancel()
        return
      }
      activeRequest = ActiveProfileRequest(job, work)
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
    try {
      val localProfile = profileRepository.profileCache(stillCurrent)
      if (!stillCurrent()) {
        return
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
        return
      }
      executeNetworkProfileLoad(
        account = account,
        cachedProfile = cachedProfile,
        immediate = immediate,
        userRequested = userRequested,
        stillCurrent = stillCurrent,
      )
      if (stillCurrent()) {
        localState.update { current ->
          current.copy(profileMessage = null, profileRetryable = false)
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

  private suspend fun loadPersistedSubgroups(account: AccountIdentity) {
    if (account.role != AccountType.STUDENT) {
      return
    }
    try {
      settingsRepository.selectedSubgroups()
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: Exception) {
      // Keep last known subgroup map when local storage is temporarily unavailable.
    }
  }

  private fun handleEarlyRefreshExit(
    stillCurrent: () -> Boolean,
    cachedProfile: UserProfile?,
    localProfile: ProfileCache?,
    userRequested: Boolean,
  ): Boolean {
    if (!connections.value.online) {
      ProfileDiagnostics.log("profile", "offline_skip")
      val hasLocalProfile = cachedProfile != null || localProfile?.hasLocalData == true
      val message = if (hasLocalProfile) {
        "Нет интернета. Показаны сохранённые данные."
      } else {
        "Профиль ещё не загружен. Подключитесь к интернету."
      }
      localState.update { current ->
        if (!stillCurrent()) {
          current
        } else {
          current.copy(
            profile = cachedProfile,
            profileLoading = false,
            profileCacheReading = false,
            profileMessage = message,
            profileRetryable = !hasLocalProfile,
          )
        }
      }
      return true
    }
    if (authRepository.authorization.value.phase.waitsForUser) {
      localState.update { current ->
        if (!stillCurrent()) {
          current
        } else {
          current.copy(
            profile = cachedProfile,
            profileLoading = false,
            profileCacheReading = false,
            profileMessage = AUTH_REQUIRED_MESSAGE,
            profileRetryable = false,
          )
        }
      }
      return true
    }
    if (!userRequested && cachedProfile != null && localProfile?.isFresh == true) {
      ProfileDiagnostics.log("profile", "fresh_skip")
      localState.update { current ->
        if (!stillCurrent()) {
          current
        } else {
          current.copy(
            profile = cachedProfile,
            profileLoading = false,
            profileCacheReading = false,
            profileMessage = if (current.profileRetryable) current.profileMessage else null,
          )
        }
      }
      return true
    }
    return false
  }

  private suspend fun executeNetworkProfileLoad(
    account: AccountIdentity,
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
          val displayedProfile = if (applyImmediately || !screenStarted || cachedProfile == null) {
            updated
          } else {
            current.profile
          }
          current.copy(profile = displayedProfile, pendingProfileParts = parts)
        }
      },
    )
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

      hasProfile ->
        "Не удалось полностью обновить профиль. Доступные сохранённые данные показаны ниже."

      else -> failure.message
    }
    localState.update { current ->
      if (!stillCurrent()) {
        current
      } else {
        current.copy(
          profileMessage = message,
          profileRetryable = failure.recovery == null,
        )
      }
    }
  }

  private fun createSubgroupWriteJob(
    account: AccountIdentity,
    groupId: Int,
    subgroupId: Int?,
  ): Job {
    lateinit var job: Job
    job = viewModelScope.launch(accountStorageContextProvider(), start = CoroutineStart.LAZY) {
      localState.update { current ->
        current.copy(
          subgroupWrites = current.subgroupWrites + groupId,
          subgroupMessage = null,
        )
      }
      try {
        scheduleRepository.withStorageLock {
          if (!isSameAccount(account)) {
            return@withStorageLock
          }
          settingsRepository.saveSelectedSubgroup(groupId, subgroupId)
          if (isSameAccount(account)) {
            localState.update { current ->
              current.copy(subgroupMessage = "Выбор подгруппы сохранён.")
            }
          }
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        if (isSameAccount(account)) {
          localState.update { current ->
            current.copy(subgroupMessage = "Не удалось сохранить подгруппу. Попробуйте ещё раз.")
          }
        }
      } finally {
        val released = synchronized(requestLock) {
          if (subgroupWriteJobs[groupId] === job) {
            subgroupWriteJobs.remove(groupId)
            true
          } else {
            false
          }
        }
        if (released) {
          localState.update { current ->
            current.copy(subgroupWrites = current.subgroupWrites - groupId)
          }
        }
      }
    }
    return job
  }

  private fun cancelProfileRequest() {
    val active = synchronized(requestLock) {
      activeRequest?.also { activeRequest = null }
    }
    active?.job?.cancel()
  }

  private fun cancelAllOperations() {
    val jobsToCancel = synchronized(requestLock) {
      val profileJob = activeRequest?.job
      activeRequest = null
      val writes = subgroupWriteJobs.values.toList()
      subgroupWriteJobs.clear()
      listOfNotNull(profileJob) + writes
    }
    jobsToCancel.forEach { job -> job.cancel() }
  }

  private fun isSameAccount(expected: AccountIdentity): Boolean {
    val current = authRepository.currentAccount() ?: return false
    return current.sessionGeneration == expected.sessionGeneration &&
      current.login == expected.login &&
      current.role == expected.role &&
      current.teacherName == expected.teacherName
  }

  private fun filterPersonalSchedules(
    schedules: List<TimeTable>,
    account: AccountIdentity?,
  ): List<TimeTable> = when (account?.role) {
    AccountType.TEACHER -> {
      val personal = schedules.firstOrNull { table ->
        table.snapshot.personal &&
          table.choice.kind == ScheduleKind.TEACHER &&
          account.teacherName?.let { name -> table.choice.name.matchesTeacher(name) } == true
      }
      listOfNotNull(personal)
    }

    AccountType.STUDENT -> schedules.filter { table ->
      table.choice.kind == ScheduleKind.GROUP && table.snapshot.personal
    }

    null -> emptyList()
  }

  private companion object {
    const val AUTH_REQUIRED_MESSAGE = "Восстановите вход, чтобы загрузить данные профиля."
  }
}
