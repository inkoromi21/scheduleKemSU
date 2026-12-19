package ru.schedulekemsu.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import kotlinx.serialization.Serializable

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
        modifier = modifier
    ) {
        composable<OwnRoute> { own() }
        composable<SearchDestination> { own() }
        composable<GroupDestination> { own() }
        composable<TeacherDestination> { own() }
        composable<ProfileRoute> { profile() }
        composable<SettingsRoute> { settings() }
    }
}
