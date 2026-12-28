package ru.schedulekemsu.app.presentation.settings

import ru.schedulekemsu.app.CacheUsage
import ru.schedulekemsu.app.domain.model.AppThemeMode

/**
 * Independent immutable UI state for application appearance settings and local cache management.
 */
internal data class SettingsUiState(
  val themeMode: AppThemeMode = AppThemeMode.SYSTEM,
  val themeMessage: String? = null,
  val cacheUsage: CacheUsage? = null,
  val cacheUsageLoading: Boolean = false,
  val cacheClearing: Boolean = false,
  val cacheMessage: String? = null,
)
