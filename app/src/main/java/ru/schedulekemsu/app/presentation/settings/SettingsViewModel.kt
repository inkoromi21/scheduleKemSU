package ru.schedulekemsu.app.presentation.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.schedulekemsu.app.CacheUsage
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.schedule.ScheduleRepository as DomainScheduleRepository
import ru.schedulekemsu.app.data.settings.SettingsRepository
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AppThemeMode

/**
 * Owns application theme settings, local cache usage measurement, and coordinated cache cleanup
 * without depending on other ViewModels or the legacy ScheduleRepository facade.
 */
internal class SettingsViewModel(
  private val settingsRepository: SettingsRepository,
  private val authRepository: AuthRepository,
  private val scheduleRepository: DomainScheduleRepository,
  private val accountStorageContextProvider: () -> CoroutineContext = { EmptyCoroutineContext },
  coroutineScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) : ViewModel(coroutineScope) {
  private data class LocalSettingsState(
    val themeMessage: String? = null,
    val cacheUsage: CacheUsage? = null,
    val cacheUsageLoading: Boolean = false,
    val cacheMessage: String? = null,
  )

  private val localState = MutableStateFlow(LocalSettingsState())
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
      cacheUsage = if (hasSession) local.cacheUsage else null,
      cacheUsageLoading = hasSession && local.cacheUsageLoading,
      cacheClearing = clearState.clearing,
      cacheMessage = if (hasSession) local.cacheMessage else null,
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
    if (settingsRepository.cacheClearState.value.clearing || cacheMeasurement?.isActive == true) {
      return
    }
    val account = authRepository.currentAccount() ?: return
    cacheMeasurement = viewModelScope.launch(accountStorageContextProvider()) {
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
        if (account.matchesScheduleAccount(authRepository.currentAccount())) {
          localState.update { current -> current.copy(cacheUsageLoading = false) }
        }
      }
    }
  }

  fun clearCache() {
    val account = authRepository.currentAccount() ?: return
    if (cacheCleanup?.isActive == true || settingsRepository.cacheClearState.value.clearing) {
      return
    }
    val measurement = cacheMeasurement
    measurement?.cancel()
    localState.update { current -> current.copy(cacheMessage = null) }
    cacheCleanup = viewModelScope.launch(accountStorageContextProvider()) {
      var message = CACHE_CLEARED_MESSAGE
      try {
        measurement?.join()
        withContext(NonCancellable) {
          scheduleRepository.withStorageLock {
            try {
              settingsRepository.clearCachedData(account.login)
            } finally {
              if (account.matchesScheduleAccount(authRepository.currentAccount())) {
                localState.update { current -> current.copy(cacheUsage = null) }
              }
            }
          }
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        message = CACHE_CLEAR_PARTIAL_ERROR
      } finally {
        if (account.matchesScheduleAccount(authRepository.currentAccount())) {
          localState.update { current -> current.copy(cacheMessage = message) }
          loadCacheUsage()
        }
      }
    }
  }

  override fun onCleared() {
    cacheMeasurement?.cancel()
    cacheMeasurement = null
    super.onCleared()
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
          cacheMeasurement?.cancel()
          cacheMeasurement = null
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
