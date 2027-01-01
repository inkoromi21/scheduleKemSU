package ru.schedulekemsu.app.presentation.session

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.schedulekemsu.app.AuthSessionLost
import ru.schedulekemsu.app.AuthStorageUnavailable
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.schedule.cache.LocalScheduleCache
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.session.LocalSessionRestorer
import ru.schedulekemsu.app.data.settings.CacheClearState
import ru.schedulekemsu.app.data.settings.SettingsRepository
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleAdmission
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleOperations
import ru.schedulekemsu.app.presentation.schedule.personalSchedulesFor

/** Activity owner of startup, admission and sign-out. Schedule work stays with its screen. */
internal class AppSessionViewModel(
  private val authRepository: AuthRepository,
  private val localSessionRestorer: LocalSessionRestorer,
  private val settingsRepository: SettingsRepository,
  private val cacheStore: ScheduleCacheStore,
  private val scheduleOperations: ScheduleOperations,
  coroutineScope: CoroutineScope? = null,
) : ViewModel(coroutineScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)) {
  private val shell = MutableStateFlow(AppUiState())
  val appState = shell.asStateFlow()
  private val operations = Mutex()

  @Volatile
  private var retry: Job? = null
  private val startup = viewModelScope.launch { operations.withLock { restore() } }

  val recoveryRequests = scheduleOperations.recoveryRequests.filter {
    val current = shell.value
    current.hasSession && current.account.matchesCurrent() &&
      authRepository.authorization.value.phase.waitsForUser
  }

  init {
    viewModelScope.launch {
      startup.join()
      combine(
        authRepository.account,
        settingsRepository.cacheClearState,
        shell.map { it.logoutPending }.distinctUntilChanged(),
        ::Triple,
      ).collectLatest { (account, clear, signingOut) ->
        if (!signingOut) {
          operations.withLock { prepare(account, clear) }
        }
      }
    }
    viewModelScope.launch {
      cacheStore.localCache.collect { cache ->
        shell.update { state ->
          val account = state.account
          if (state.preparingSchedule && account != null && account.matchesCurrent() &&
            cache.hasPersonalSchedule(account)
          ) {
            state.copy(preparingSchedule = false)
          } else {
            state
          }
        }
      }
    }
    viewModelScope.launch {
      scheduleOperations.settledPersonalSchedule.collect { settled ->
        shell.update { state ->
          val account = state.account
          if (state.preparingSchedule &&
            account != null &&
            account.matchesCurrent() &&
            settled == account.sessionGeneration &&
            !authRepository.authorization.value.phase.waitsForUser
          ) {
            state.copy(preparingSchedule = false)
          } else {
            state
          }
        }
      }
    }
  }

  private fun LocalScheduleCache.hasPersonalSchedule(account: AccountIdentity): Boolean =
    owner?.matchesScheduleAccount(account) == true &&
      schedules.personalSchedulesFor(account).isNotEmpty()

  private fun AccountIdentity?.matchesCurrent(): Boolean =
    this != null && matchesScheduleAccount(authRepository.currentAccount())

  private suspend fun restore() {
    try {
      val restored = localSessionRestorer.restoreLocalData()
      currentCoroutineContext().ensureActive()
      if (shell.value.logoutPending) {
        return
      }
      val account = authRepository.currentAccount()
      when {
        account == null -> resetShellUnlessSigningOut(AppUiState(ready = true))

        restored?.account?.matchesScheduleAccount(account) == true -> publish(account, false)

        else -> {
          if (resetShellUnlessSigningOut(AppUiState())) {
            prepare(account, settingsRepository.cacheClearState.value)
          }
        }
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (error: Exception) {
      restoreFailure(error)
    }
  }

  private fun restoreFailure(error: Exception) {
    val message = when (error) {
      is AuthStorageUnavailable, is AuthSessionLost -> error.message
      else -> "Не удалось восстановить сохранённые данные."
    }
    shell.update {
      if (it.logoutPending) {
        it
      } else {
        AppUiState(
          ready = true,
          authStorageUnavailable = error !is AuthSessionLost,
          sessionMessage = message,
        )
      }
    }
  }

  /** A continuing account keeps its schedule, including across token and student role updates. */
  private suspend fun prepare(account: AccountIdentity?, clear: CacheClearState) {
    val state = shell.value
    if (state.logoutPending || state.authStorageUnavailable || state.sessionBusy ||
      account != authRepository.currentAccount()
    ) {
      return
    }
    if (account == null) {
      if (state.account != null) {
        scheduleOperations.revokeAll()
        resetShellUnlessSigningOut(AppUiState(ready = true))
      }
      return
    }
    val continuing = state.account?.matchesScheduleAccount(account) == true
    if (!continuing) {
      scheduleOperations.revokeAll()
      if (!resetShellUnlessSigningOut(AppUiState())) {
        return
      }
      try {
        settingsRepository.selectedSubgroups()
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (error: Exception) {
        if (account.matchesCurrent()) {
          restoreFailure(error)
        }
        return
      }
      currentCoroutineContext().ensureActive()
      val latest = authRepository.currentAccount() ?: return
      if (account.matchesScheduleAccount(latest)) {
        publish(latest, true)
      }
      return
    }
    shell.update {
      if (it.logoutPending) {
        it
      } else {
        it.copy(account = account)
      }
    }
    if (shell.value.logoutPending) {
      return
    }
    val admitted = scheduleOperations.admission.value as? ScheduleAdmission.Prepared
    if (clear.clearing) {
      scheduleOperations.revokeAll(ScheduleAdmission.Clearing)
    } else if (admitted?.generation != clear.generation) {
      scheduleOperations.revokeAll(ScheduleAdmission.Clearing)
      scheduleOperations.admit(account, synchronize = true)
    }
  }

  private fun resetShellUnlessSigningOut(next: AppUiState): Boolean {
    shell.update {
      if (it.logoutPending) {
        it
      } else {
        next
      }
    }
    return !shell.value.logoutPending
  }

  private fun publish(account: AccountIdentity, login: Boolean) {
    if (!account.matchesCurrent() || shell.value.logoutPending) {
      return
    }
    val cache = cacheStore.localCache.value
    val settled = scheduleOperations.settledPersonalSchedule.value == account.sessionGeneration &&
      !authRepository.authorization.value.phase.waitsForUser
    val ready = cache.hasPersonalSchedule(account) || settled
    shell.update {
      if (it.logoutPending) {
        it
      } else {
        AppUiState(
          ready = true,
          account = account,
          preparingSchedule = !ready
        )
      }
    }
    if (!shell.value.logoutPending) {
      scheduleOperations.admit(account, synchronize = login)
    }
  }

  fun retrySessionRestore() {
    while (true) {
      val current = shell.value
      if (!current.ready || !current.authStorageUnavailable || current.sessionBusy ||
        current.logoutPending || settingsRepository.cacheClearState.value.clearing
      ) {
        return
      }
      val busy = current.copy(sessionBusy = true, sessionMessage = null)
      if (shell.compareAndSet(current, busy)) {
        break
      }
    }
    val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
      operations.withLock { restore() }
    }
    retry = job
    if (shell.value.logoutPending) {
      job.cancel()
      return
    }
    job.start()
  }

  override fun onCleared() {
    scheduleOperations.revokeAll()
    super.onCleared()
  }

  fun cancelPendingRefresh() = scheduleOperations.discardPending()

  fun showRecoveryNotice(warning: String) {
    shell.update {
      if (it.hasSession && it.account.matchesCurrent()) {
        it.copy(sessionMessage = warning)
      } else {
        it
      }
    }
  }

  /** Hide first. Join cancelled owners before entering the repository's single cleanup path. */
  fun logout() {
    val hidden = AppUiState(ready = true, logoutPending = true, sessionBusy = true)
    shell.update { current ->
      if (current.logoutPending && current.sessionBusy) {
        return
      }
      if (!current.logoutPending && current.ready && !current.hasSession &&
        authRepository.currentAccount() == null && !current.sessionBusy
      ) {
        return
      }
      hidden
    }
    val jobs = scheduleOperations.revokeAll(ScheduleAdmission.SigningOut)
    startup.cancel()
    val foreground = retry
    foreground?.cancel()
    viewModelScope.launch {
      startup.join()
      foreground?.join()
      jobs.forEach { it.join() }
      try {
        operations.withLock { authRepository.logout() }
        scheduleOperations.revokeAll()
        shell.value = AppUiState(ready = true)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        shell.value = hidden.copy(
          sessionBusy = false,
          sessionMessage = "Не удалось удалить данные аккаунта. Повторите выход.",
        )
      }
    }
  }
}
