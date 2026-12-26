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
import kotlinx.serialization.SerializationException
import ru.schedulekemsu.app.ui.state.ScheduleSection

internal sealed interface ScheduleRoute {
  companion object {
    fun forScheduleChoice(choice: Choice, day: Int?, visitId: Long): ScheduleRoute? {
      if (choice.id <= 0) {
        return null
      }
      val safeName = choice.name.trim()
      val safeDay = sanitizeRouteDay(day)
      val safeVisitId = sanitizeVisitId(visitId)
      return when (choice.kind) {
        ScheduleKind.GROUP -> GroupDestination(
          id = choice.id,
          name = safeName,
          day = safeDay,
          visitId = safeVisitId,
        )

        ScheduleKind.TEACHER -> TeacherDestination(
          id = choice.id,
          name = safeName,
          day = safeDay,
          visitId = safeVisitId,
        )

        else -> null
      }
    }
  }
}

@Serializable
internal data object OwnRoute : ScheduleRoute

@Serializable
internal data object SearchDestination : ScheduleRoute

@Serializable
internal data class GroupDestination(
  val id: Int,
  val name: String = "",
  val day: Int? = null,
  val visitId: Long = 0L,
) : ScheduleRoute {
  fun toScheduleTarget(): ScheduleNavigationTarget? =
    validatedScheduleTarget(ScheduleKind.GROUP, id, name, day, visitId)
}

@Serializable
internal data class TeacherDestination(
  val id: Int,
  val name: String = "",
  val day: Int? = null,
  val visitId: Long = 0L,
) : ScheduleRoute {
  fun toScheduleTarget(): ScheduleNavigationTarget? =
    validatedScheduleTarget(ScheduleKind.TEACHER, id, name, day, visitId)
}

@Serializable
internal data object ProfileRoute : ScheduleRoute

@Serializable
internal data object SettingsRoute : ScheduleRoute

internal data class ScheduleNavigationTarget(val choice: Choice, val day: Int?, val visitId: Long)

internal sealed interface ScheduleNavigationRequest {
  data class OpenSchedule(val choice: Choice, val day: Int) : ScheduleNavigationRequest
}

internal fun sanitizeRouteDay(day: Int?): Int? =
  day?.takeIf { value -> value in MIN_ROUTE_EPOCH_DAY..MAX_ROUTE_EPOCH_DAY }

internal fun sanitizeVisitId(visitId: Long): Long = visitId.coerceAtLeast(0L)

private fun validatedScheduleTarget(
  kind: ScheduleKind,
  id: Int,
  name: String,
  day: Int?,
  visitId: Long,
): ScheduleNavigationTarget? {
  if (id <= 0) {
    return null
  }
  return ScheduleNavigationTarget(
    choice = Choice(id = id, name = name.trim(), kind = kind),
    day = sanitizeRouteDay(day),
    visitId = sanitizeVisitId(visitId),
  )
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
  val destination = ScheduleRoute.forScheduleChoice(choice, day, visitId) ?: return false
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
  destination.hasRoute<GroupDestination>() -> decodeRoute<GroupDestination>()?.toScheduleTarget()

  destination.hasRoute<TeacherDestination>() ->
    decodeRoute<TeacherDestination>()?.toScheduleTarget()

  else -> null
}

private inline fun <reified T : ScheduleRoute> NavBackStackEntry.decodeRoute(): T? = try {
  toRoute<T>()
} catch (_: SerializationException) {
  null
} catch (_: IllegalArgumentException) {
  null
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
    composable<GroupDestination> { entry ->
      entry.decodeRoute<GroupDestination>()
        ?.takeIf { route -> route.toScheduleTarget() != null }
        ?.let { route -> group(route) }
    }
    composable<TeacherDestination> { entry ->
      entry.decodeRoute<TeacherDestination>()
        ?.takeIf { route -> route.toScheduleTarget() != null }
        ?.let { route -> teacher(route) }
    }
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
private const val MIN_ROUTE_EPOCH_DAY = 1
private const val MAX_ROUTE_EPOCH_DAY = 100_000
