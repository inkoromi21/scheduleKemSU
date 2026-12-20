package ru.schedulekemsu.app.ui.design

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class AppThemeMode(val label: String) {
    LIGHT("Светлая"), DARK("Тёмная"), SYSTEM("Системная")
}

// App-wide preferences are deliberately separate from encrypted account data and logout cleanup.
internal class AppearanceSettings(context: Context) {
    private val preferences = context.getSharedPreferences("app-appearance", Context.MODE_PRIVATE)
    private val lock = Mutex()
    private val selected = MutableStateFlow(
        AppThemeMode.entries.firstOrNull { it.name == preferences.getString("theme", null) }
            ?: AppThemeMode.SYSTEM
    )
    val theme = selected.asStateFlow()

    suspend fun setTheme(mode: AppThemeMode) = lock.withLock {
        withContext(Dispatchers.IO) {
            check(preferences.edit().putString("theme", mode.name).commit())
        }
        selected.value = mode
    }
}

@Composable
internal fun ScheduleAppTheme(mode: AppThemeMode, hasHeader: Boolean, content: @Composable () -> Unit) {
    val dark = when (mode) {
        AppThemeMode.LIGHT -> false
        AppThemeMode.DARK -> true
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val colors = if (dark) KemsuDarkColors else KemsuLightColors
    val view = LocalView.current
    SideEffect {
        val activity = view.context as? ComponentActivity
        val style = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark }
        val statusBar = if (hasHeader) {
            SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        } else style
        // API 24–25 always draw light navigation icons, even in the light theme.
        val navigation = if (android.os.Build.VERSION.SDK_INT < 26) {
            SystemBarStyle.dark(KemsuDarkColors.card.toArgb())
        } else style
        activity?.enableEdgeToEdge(
            statusBarStyle = statusBar,
            navigationBarStyle = navigation
        )
    }
    CompositionLocalProvider(LocalKemsuColors provides colors) {
        MaterialTheme(
            colorScheme = if (dark) KemsuDarkScheme else KemsuLightScheme,
            typography = KemsuTypography,
            shapes = KemsuShapes,
            content = content
        )
    }
}