package ru.schedulekemsu.app

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import kotlinx.serialization.Serializable
import ru.schedulekemsu.app.ui.state.ScheduleSection

@Serializable
internal data object OwnRoute

@Serializable
internal data object SearchDestination

@Serializable
internal data class GroupDestination(val id: Int)

@Serializable
internal data class TeacherDestination(val id: Int)

@Serializable
internal data object ProfileRoute

@Serializable
internal data object SettingsRoute

@Composable
internal fun rememberScheduleNavController(active: Boolean): NavHostController? =
    key(active) {
        if (active) rememberNavController() else null
    }

internal fun navigateScheduleTab(
    navController: NavHostController,
    section: ScheduleSection,
    isProfile: Boolean
) {
    when (section) {
        ScheduleSection.OWN -> if (isProfile) navController.popBackStack()
        ScheduleSection.PROFILE -> if (!isProfile) navController.navigate(ProfileRoute)
    }
}

@Composable
internal fun ScheduleNavHost(
    navController: NavHostController,
    modifier: Modifier = Modifier,
    own: @Composable () -> Unit,
    profile: @Composable () -> Unit,
    settings: @Composable () -> Unit
) {
    androidx.navigation.compose.NavHost(
        navController = navController,
        startDestination = OwnRoute,
        modifier = modifier,
        enterTransition = { EnterTransition.None },
        exitTransition = { ExitTransition.None },
        popEnterTransition = { EnterTransition.None },
        popExitTransition = { ExitTransition.None }
    ) {
        composable<OwnRoute> { own() }
        composable<SearchDestination> { own() }
        composable<GroupDestination> { own() }
        composable<TeacherDestination> { own() }
        composable<ProfileRoute>(
            exitTransition = {
                if (targetState.destination.hasRoute<SettingsRoute>()) {
                    fadeOut(tween(SETTINGS_TRANSITION_MILLIS))
                } else {
                    ExitTransition.None
                }
            },
            popEnterTransition = {
                if (initialState.destination.hasRoute<SettingsRoute>()) {
                    fadeIn(tween(SETTINGS_TRANSITION_MILLIS))
                } else {
                    EnterTransition.None
                }
            }
        ) { profile() }
        composable<SettingsRoute>(
            enterTransition = { fadeIn(tween(SETTINGS_TRANSITION_MILLIS)) },
            exitTransition = { fadeOut(tween(SETTINGS_TRANSITION_MILLIS)) },
            popEnterTransition = { fadeIn(tween(SETTINGS_TRANSITION_MILLIS)) },
            popExitTransition = { fadeOut(tween(SETTINGS_TRANSITION_MILLIS)) }
        ) { settings() }
    }
}

private const val SETTINGS_TRANSITION_MILLIS = 150
