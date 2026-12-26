package ru.schedulekemsu.app

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import kotlinx.serialization.Serializable
import ru.schedulekemsu.app.ui.state.ScheduleSection

@Serializable
internal data object OwnRoute

@Serializable
internal data object SearchDestination

@Serializable
internal data class GroupDestination(
  val id: Int,
  val name: String = "",
  val day: Int? = null,
  val visitId: Long = 0L,
)

@Serializable
internal data class TeacherDestination(
  val id: Int,
  val name: String = "",
  val day: Int? = null,
  val visitId: Long = 0L,
)

@Serializable
internal data object ProfileRoute

@Serializable
internal data object SettingsRoute

internal data class ScheduleNavigationTarget(val choice: Choice, val day: Int?, val visitId: Long)

internal sealed interface ScheduleNavigationRequest {
  data class OpenSchedule(val choice: Choice, val day: Int) : ScheduleNavigationRequest
}

@Composable
internal fun rememberScheduleNavController(active: Boolean): NavHostController? = key(active) {
  if (active) rememberNavController() else null
}

internal fun navigateScheduleTab(
  navController: NavHostController,
  section: ScheduleSection,
  isProfile: Boolean,
) {
  when (section) {
    ScheduleSection.OWN -> if (isProfile) {
      navController.popBackStack<ProfileRoute>(inclusive = true)
    }

    ScheduleSection.PROFILE -> if (!isProfile) {
      navController.navigate(ProfileRoute) {
        launchSingleTop = true
      }
    }
  }
}

internal fun openSearchDestination(navController: NavHostController) {
  navController.navigate(SearchDestination) {
    launchSingleTop = true
  }
}

internal fun openScheduleDestination(
  navController: NavHostController,
  choice: Choice,
  day: Int?,
  visitId: Long,
  popSearch: Boolean = false,
): Boolean {
  val destination: Any = when (choice.kind) {
    ScheduleKind.GROUP -> GroupDestination(
      id = choice.id,
      name = choice.name,
      day = day,
      visitId = visitId,
    )

    ScheduleKind.TEACHER -> TeacherDestination(
      id = choice.id,
      name = choice.name,
      day = day,
      visitId = visitId,
    )

    else -> return false
  }
  navController.navigate(destination) {
    if (popSearch) {
      popUpTo<SearchDestination> { inclusive = true }
    }
  }
  return true
}

internal fun returnToOwnDestination(navController: NavHostController) {
  navController.popBackStack<OwnRoute>(inclusive = false)
}

internal fun NavBackStackEntry.isScheduleDestination(): Boolean =
  destination.hasRoute<GroupDestination>() || destination.hasRoute<TeacherDestination>()

internal fun NavBackStackEntry.toScheduleTarget(): ScheduleNavigationTarget? = when {
  destination.hasRoute<GroupDestination>() -> {
    val route = toRoute<GroupDestination>()
    ScheduleNavigationTarget(
      choice = Choice(route.id, route.name, ScheduleKind.GROUP),
      day = route.day,
      visitId = route.visitId,
    )
  }

  destination.hasRoute<TeacherDestination>() -> {
    val route = toRoute<TeacherDestination>()
    ScheduleNavigationTarget(
      choice = Choice(route.id, route.name, ScheduleKind.TEACHER),
      day = route.day,
      visitId = route.visitId,
    )
  }

  else -> null
}

@Composable
internal fun ScheduleNavHost(
  navController: NavHostController,
  own: @Composable () -> Unit,
  profile: @Composable () -> Unit,
  settings: @Composable () -> Unit,
  modifier: Modifier = Modifier,
  search: @Composable () -> Unit = own,
  group: @Composable (GroupDestination) -> Unit = { own() },
  teacher: @Composable (TeacherDestination) -> Unit = { own() },
) {
  NavHost(
    navController = navController,
    startDestination = OwnRoute,
    modifier = modifier,
    enterTransition = { EnterTransition.None },
    exitTransition = { ExitTransition.None },
    popEnterTransition = { EnterTransition.None },
    popExitTransition = { ExitTransition.None },
  ) {
    composable<OwnRoute> { own() }
    composable<SearchDestination> { search() }
    composable<GroupDestination> { entry -> group(entry.toRoute<GroupDestination>()) }
    composable<TeacherDestination> { entry -> teacher(entry.toRoute<TeacherDestination>()) }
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
      },
    ) { profile() }
    composable<SettingsRoute>(
      enterTransition = { fadeIn(tween(SETTINGS_TRANSITION_MILLIS)) },
      exitTransition = { fadeOut(tween(SETTINGS_TRANSITION_MILLIS)) },
      popEnterTransition = { fadeIn(tween(SETTINGS_TRANSITION_MILLIS)) },
      popExitTransition = { fadeOut(tween(SETTINGS_TRANSITION_MILLIS)) },
    ) { settings() }
  }
}

private const val SETTINGS_TRANSITION_MILLIS = 150
