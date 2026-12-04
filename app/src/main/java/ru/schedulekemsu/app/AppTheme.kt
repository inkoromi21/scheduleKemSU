package ru.schedulekemsu.app

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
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
internal fun ScheduleAppTheme(mode: AppThemeMode, lightHeader: Boolean, content: @Composable () -> Unit) {
    val dark = when (mode) {
        AppThemeMode.LIGHT -> false
        AppThemeMode.DARK -> true
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val view = LocalView.current
    SideEffect {
        val activity = view.context as? ComponentActivity
        val style = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark }
        val statusBar = if (lightHeader) {
            SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
        } else style
        activity?.enableEdgeToEdge(
            statusBarStyle = statusBar,
            navigationBarStyle = style
        )
    }
    CompositionLocalProvider(LocalKemsuColors provides if (dark) KemsuDarkColors else KemsuLightColors) {
        MaterialTheme(
            colorScheme = if (dark) KemsuDarkScheme else KemsuLightScheme,
            typography = KemsuTypography,
            shapes = KemsuShapes,
            content = content
        )
    }
}
