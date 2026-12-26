package ru.schedulekemsu.app.data.settings

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.schedulekemsu.app.domain.model.AppThemeMode

internal interface AppearanceStore {
  val theme: StateFlow<AppThemeMode>

  suspend fun setTheme(mode: AppThemeMode)
}

internal class InMemoryAppearanceStore(initial: AppThemeMode = AppThemeMode.SYSTEM) :
  AppearanceStore {
  private val selected = MutableStateFlow(initial)
  override val theme: StateFlow<AppThemeMode> = selected.asStateFlow()

  override suspend fun setTheme(mode: AppThemeMode) {
    selected.value = mode
  }
}

// App-wide preferences are deliberately separate from encrypted account data and logout cleanup.
internal class AppearanceSettings(context: Context) : AppearanceStore {
  private val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  private val lock = Mutex()
  private val selected = MutableStateFlow(
    AppThemeMode.entries.firstOrNull { mode -> mode.name == preferences.getString(KEY_THEME, null) }
      ?: AppThemeMode.SYSTEM,
  )
  override val theme: StateFlow<AppThemeMode> = selected.asStateFlow()

  override suspend fun setTheme(mode: AppThemeMode) = lock.withLock {
    withContext(Dispatchers.IO) {
      check(preferences.edit().putString(KEY_THEME, mode.name).commit())
    }
    selected.value = mode
  }

  private companion object {
    const val PREFS_NAME = "app-appearance"
    const val KEY_THEME = "theme"
  }
}
