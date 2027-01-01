package ru.schedulekemsu.app.presentation.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.schedulekemsu.app.CacheUsage
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.settings.SettingsRepository
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AppThemeMode

/**
 * Owns application theme settings, local cache usage measurement, and coordinated cache cleanup
 * without depending on other ViewModels.
 */
internal class SettingsViewModel(
  private val settingsRepository: SettingsRepository,
  private val authRepository: AuthRepository,
  private val accountStorageContextProvider: () -> CoroutineContext = { EmptyCoroutineContext },
  coroutineScope: CoroutineScope? = null,
) : ViewModel(coroutineScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)) {
  private data class LocalSettingsState(
    val themeMessage: String? = null,
    val cacheUsage: CacheUsage? = null,
    val cacheUsageLoading: Boolean = false,
    val cacheMessage: String? = null,
  )

  private val localState = MutableStateFlow(LocalSettingsState())
  private val jobsLock = Any()
  private var cacheMeasurement: Job? = null
  private var cacheCleanup: Job? = null

  val theme: StateFlow<AppThemeMode> = settingsRepository.theme

  val uiState: StateFlow<SettingsUiState> = combine(
    localState,
    settingsRepository.theme,
    settingsRepository.cacheClearState,
    authRepository.state,
  ) { local, themeMode, clearState, sessionState ->
    val hasSession = sessionState.account != null
    SettingsUiState(
      themeMode = themeMode,
      themeMessage = local.themeMessage,
      cacheUsage = if (hasSession) {
        local.cacheUsage
      } else {
        null
      },
      cacheUsageLoading = hasSession && local.cacheUsageLoading,
      cacheClearing = clearState.clearing,
      cacheMessage = if (hasSession) {
        local.cacheMessage
      } else {
        null
      },
    )
  }.stateIn(
    scope = viewModelScope,
    started = SharingStarted.Eagerly,
    initialValue = SettingsUiState(
      themeMode = settingsRepository.theme.value,
      cacheClearing = settingsRepository.cacheClearState.value.clearing,
    ),
  )

  init {
    observeSessionState()
  }

  fun setTheme(mode: AppThemeMode) {
    viewModelScope.launch {
      try {
        settingsRepository.setTheme(mode)
        localState.update { current -> current.copy(themeMessage = null) }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        localState.update { current ->
          current.copy(themeMessage = THEME_SAVE_ERROR)
        }
      }
    }
  }

  fun loadCacheUsage() {
    if (settingsRepository.cacheClearState.value.clearing) {
      return
    }
    val account = authRepository.currentAccount() ?: return
    lateinit var measurementJob: Job
    measurementJob = viewModelScope.launch(
      context = accountStorageContextProvider(),
      start = CoroutineStart.LAZY,
    ) {
      localState.update { current -> current.copy(cacheUsageLoading = true) }
      try {
        val usage = settingsRepository.cacheUsage(account.login)
        if (account.matchesScheduleAccount(authRepository.currentAccount())) {
          localState.update { current -> current.copy(cacheUsage = usage) }
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        if (account.matchesScheduleAccount(authRepository.currentAccount())) {
          localState.update { current -> current.copy(cacheMessage = CACHE_MEASURE_ERROR) }
        }
      } finally {
        synchronized(jobsLock) {
          if (cacheMeasurement === measurementJob) {
            cacheMeasurement = null
          }
        }
        if (account.matchesScheduleAccount(authRepository.currentAccount())) {
          localState.update { current -> current.copy(cacheUsageLoading = false) }
        }
      }
    }
    val registered = synchronized(jobsLock) {
      if (settingsRepository.cacheClearState.value.clearing ||
        cacheCleanup?.isActive == true ||
        cacheMeasurement?.isActive == true
      ) {
        false
      } else {
        cacheMeasurement = measurementJob
        true
      }
    }
    if (!registered) {
      measurementJob.cancel()
      return
    }
    measurementJob.start()
  }

  /**
   * Cancels any active usage measurement, waits for it to finish, and then runs the critical
   * cache cleanup in [NonCancellable]. Cancellation before cleanup never reports success.
   */
  fun clearCache() {
    val account = authRepository.currentAccount() ?: return
    if (settingsRepository.cacheClearState.value.clearing) {
      return
    }
    var measurementToCancel: Job? = null
    lateinit var cleanupJob: Job
    cleanupJob = viewModelScope.launch(
      context = accountStorageContextProvider(),
      start = CoroutineStart.LAZY,
    ) {
      runClearCache(account, cleanupJob, measurementToCancel)
    }
    val registered = synchronized(jobsLock) {
      if (cacheCleanup?.isActive == true || settingsRepository.cacheClearState.value.clearing) {
        false
      } else {
        measurementToCancel = cacheMeasurement
        cacheMeasurement = null
        cacheCleanup = cleanupJob
        true
      }
    }
    if (!registered) {
      cleanupJob.cancel()
      return
    }
    measurementToCancel?.cancel()
    localState.update { current -> current.copy(cacheMessage = null) }
    cleanupJob.start()
  }

  private suspend fun runClearCache(account: AccountIdentity, cleanupJob: Job, measurement: Job?) {
    var message: String? = null
    var shouldReloadUsage = false
    try {
      measurement?.join()
      currentCoroutineContext().ensureActive()
      if (!account.matchesScheduleAccount(authRepository.currentAccount())) {
        return
      }
      withContext(NonCancellable) {
        try {
          settingsRepository.clearCachedData(account.login, account)
          message = CACHE_CLEARED_MESSAGE
          shouldReloadUsage = true
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (_: Exception) {
          message = CACHE_CLEAR_PARTIAL_ERROR
          shouldReloadUsage = true
        } finally {
          if (account.matchesScheduleAccount(authRepository.currentAccount())) {
            localState.update { current -> current.copy(cacheUsage = null) }
          }
        }
      }
    } catch (cancelled: CancellationException) {
      shouldReloadUsage = false
      throw cancelled
    } finally {
      synchronized(jobsLock) {
        if (cacheCleanup === cleanupJob) {
          cacheCleanup = null
        }
      }
      val resultMessage = message
      if (resultMessage != null &&
        account.matchesScheduleAccount(authRepository.currentAccount())
      ) {
        localState.update { current -> current.copy(cacheMessage = resultMessage) }
        if (shouldReloadUsage && viewModelScope.isActive) {
          loadCacheUsage()
        }
      }
    }
  }

  override fun onCleared() {
    cancelJobs()
    super.onCleared()
  }

  private fun cancelJobs() {
    val (measurement, cleanup) = synchronized(jobsLock) {
      val activeMeasurement = cacheMeasurement
      val activeCleanup = cacheCleanup
      cacheMeasurement = null
      cacheCleanup = null
      activeMeasurement to activeCleanup
    }
    measurement?.cancel()
    cleanup?.cancel()
  }

  private fun observeSessionState() {
    viewModelScope.launch {
      var observedAccount: AccountIdentity? = authRepository.state.value.account
      authRepository.state.collect { sessionState ->
        val previous = observedAccount
        val current = sessionState.account
        observedAccount = current
        val changed = current == null ||
          (previous != null && !previous.matchesScheduleAccount(current))
        if (changed) {
          cancelJobs()
          localState.update { state ->
            state.copy(
              cacheUsage = null,
              cacheUsageLoading = false,
              cacheMessage = null,
            )
          }
        }
      }
    }
  }

  private companion object {
    const val THEME_SAVE_ERROR = "Не удалось сохранить тему. Попробуйте ещё раз."
    const val CACHE_MEASURE_ERROR = "Не удалось определить размер кеша."
    const val CACHE_CLEARED_MESSAGE =
      "Кеш очищен. Личное расписание будет получено обычным обновлением."
    const val CACHE_CLEAR_PARTIAL_ERROR = "Кеш очищен не полностью. Попробуйте ещё раз."
  }
}
