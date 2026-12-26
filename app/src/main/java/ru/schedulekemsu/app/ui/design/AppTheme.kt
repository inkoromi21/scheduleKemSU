package ru.schedulekemsu.app.ui.design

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

internal typealias AppThemeMode = ru.schedulekemsu.app.domain.model.AppThemeMode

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