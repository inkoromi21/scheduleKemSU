package ru.schedulekemsu.app

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import okio.ByteString.Companion.encodeUtf8
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.presentation.profile.ProfileUiState
import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
import ru.schedulekemsu.app.presentation.profile.SubgroupUiState
import ru.schedulekemsu.app.presentation.profile.SubgroupViewModel
import ru.schedulekemsu.app.presentation.schedule.ScheduleSection
import ru.schedulekemsu.app.presentation.schedule.external.ExternalScheduleUiState
import ru.schedulekemsu.app.presentation.schedule.external.ExternalScheduleViewModel
import ru.schedulekemsu.app.presentation.schedule.loading.ScheduleDayActions
import ru.schedulekemsu.app.presentation.schedule.own.OwnScheduleViewModel
import ru.schedulekemsu.app.presentation.search.SearchViewModel
import ru.schedulekemsu.app.presentation.settings.SettingsViewModel
import ru.schedulekemsu.app.ui.profile.ProfileContent
import ru.schedulekemsu.app.ui.profile.ProfilePage
import ru.schedulekemsu.app.ui.profile.ProfileSettingsContent
import ru.schedulekemsu.app.ui.profile.ProfileSubgroupSettings
import ru.schedulekemsu.app.ui.schedule.DirectoryState
import ru.schedulekemsu.app.ui.schedule.ScheduleDestinationScreen
import ru.schedulekemsu.app.ui.schedule.ScheduleDirectory
import ru.schedulekemsu.app.ui.schedule.ScheduleScreenActions
import ru.schedulekemsu.app.ui.schedule.ScheduleScreenTopBar
import ru.schedulekemsu.app.ui.schedule.ScheduleTabs
import ru.schedulekemsu.app.ui.schedule.rememberDirectoryState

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

// Generation is process-local. Validate the saved scope against the restored account separately.
@Composable
internal fun rememberAccountScope(account: AccountIdentity?): String {
  val role = account?.role ?: AccountType.STUDENT
  val owner = remember(account?.login, role, account?.teacherName) {
    val login = account?.login ?: return@remember ""
    "${login.length}:$login:$role:${account.teacherName}".encodeUtf8().sha256().hex()
  }
  return rememberSaveable(
    owner,
    account?.sessionGeneration,
    saver = listSaver<String, String>(
      save = { scope -> listOf(owner, scope) },
      restore = { saved -> saved.getOrNull(1)?.takeIf { saved.first() == owner } },
    ),
  ) { UUID.randomUUID().toString() }
}

@Composable
private fun RestoreSearchFilters(model: SearchViewModel) {
  val filters = rememberSaveable(
    saver = listSaver<List<String>, String>(
      save = { model.saveFilters() },
      restore = { it },
    ),
  ) { emptyList() }
  LaunchedEffect(model) {
    model.restoreFilters(filters)
  }
}

@Composable
internal fun rememberScheduleNavController(active: Boolean): NavHostController? = key(active) {
  if (active) {
    rememberNavController()
  } else {
    null
  }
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

private inline fun <reified Route : ScheduleRoute> NavBackStackEntry.decodeRoute(): Route? = try {
  toRoute<Route>()
} catch (_: SerializationException) {
  null
} catch (_: IllegalArgumentException) {
  null
}

@Composable
private fun DirectoryState.forSearchResults(hasEntries: Boolean): DirectoryState {
  if (hasEntries) {
    return this
  }
  // Measuring placeholders must not clamp the saved result position.
  return remember(this) { DirectoryState(expanded, collapsedMatches, LazyListState()) }
}

internal class ScheduleVisitIds(var highest: Long = 0L) {
  fun resolve(id: Long = 0L): Long {
    if (id > 0) {
      highest = maxOf(highest, id)
      return id
    }
    return ++highest
  }
}

private val visitSaver = Saver<ScheduleVisitIds, Long>({ it.highest }, { ScheduleVisitIds(it) })

@Composable
private fun rememberExternalOwner(
  entry: NavBackStackEntry?,
  source: NavBackStackEntry?,
  account: AccountIdentity,
  ids: ScheduleVisitIds,
  ownScheduleModel: OwnScheduleViewModel,
  navController: NavHostController,
  externalFactory: (
    ScheduleNavigationTarget,
    AccountIdentity,
    SavedStateHandle
  ) -> ViewModelProvider.Factory,
  notices: Flow<String>,
  onNotice: (String) -> Unit,
): ExternalScheduleViewModel? {
  val owner = remember(source, account.sessionGeneration) {
    val target = source?.toScheduleTarget() ?: return@remember null
    val handle = source.savedStateHandle
    val id = ids.resolve(handle.get<Long>("external.visit") ?: target.visitId)
    handle["external.visit"] = id
    val factory = externalFactory(target.copy(visitId = id), account, handle)
    ViewModelProvider(source, factory)[ExternalScheduleViewModel::class.java]
  }
  val external = owner.takeIf { entry == source }
  DisposableEffect(navController, entry, owner, ownScheduleModel) {
    ownScheduleModel.setExternalVisible(owner != null)
    external?.activate()
    onDispose {
      val next = navController.currentBackStackEntry
      if (next != entry && next != source) {
        owner?.cover(next?.destination?.hasRoute<SearchDestination>() == true)
      }
    }
  }
  val notify by rememberUpdatedState(onNotice)
  LaunchedEffect(ownScheduleModel, external, notices) {
    notices.collect { notice ->
      if (ownScheduleModel.uiState.value.schedule.section == ScheduleSection.OWN) {
        notify(notice)
        if (external == null) {
          ownScheduleModel.showRecoveryNotice(notice)
        } else {
          external.showRecoveryNotice(notice)
        }
      }
    }
  }
  return owner
}

@Composable
private fun SubgroupBinding(
  model: SubgroupViewModel,
  account: AccountIdentity,
  cacheClearing: Boolean,
  logoutPending: Boolean,
) {
  val selection by model.uiState.collectAsStateWithLifecycle()
  ProfileSubgroupSettings(
    state = selection.takeIf { it.account == account } ?: SubgroupUiState(),
    cacheClearing = cacheClearing,
    logoutPending = logoutPending,
  ) { group, id -> model.selectSubgroup(account, group, id) }
}

@Composable
internal fun ScheduleAppNavigation(
  ownScheduleModel: OwnScheduleViewModel,
  profileModel: ProfileViewModel,
  searchModel: SearchViewModel,
  settingsModel: SettingsViewModel,
  navController: NavHostController,
  account: AccountIdentity,
  subgroups: () -> SubgroupViewModel,
  externalFactory: (
    ScheduleNavigationTarget,
    AccountIdentity,
    SavedStateHandle
  ) -> ViewModelProvider.Factory,
  notices: Flow<String>,
  onNotice: (String) -> Unit,
  onLogout: () -> Unit,
) {
  val own by ownScheduleModel.uiState.collectAsStateWithLifecycle()
  val state = own.schedule
  if (state.account?.matchesScheduleAccount(account) != true) {
    return
  }
  val search by searchModel.uiState.collectAsStateWithLifecycle()
  val settings by settingsModel.uiState.collectAsStateWithLifecycle()
  RestoreSearchFilters(searchModel)
  var searchSession by rememberSaveable { mutableIntStateOf(0) }
  var returnToTodayTrigger by remember { mutableIntStateOf(0) }
  val directory = key(searchSession) { rememberDirectoryState(search.query, search.category) }
  val entry by navController.currentBackStackEntryAsState()
  var returnTarget by remember { mutableStateOf<NavBackStackEntry?>(null) }
  val todayTrigger = if (returnTarget == entry) {
    returnToTodayTrigger
  } else {
    0
  }
  val isSettings = entry?.destination?.hasRoute<SettingsRoute>() == true
  val profileVisible = entry?.destination?.hasRoute<ProfileRoute>() == true
  val isProfile = profileVisible || isSettings
  val isSearch = entry?.destination?.hasRoute<SearchDestination>() == true
  val isOpenedSchedule = entry?.isScheduleDestination() == true
  val ids = rememberSaveable(saver = visitSaver) { ScheduleVisitIds() }
  val source = if (isSearch) {
    navController.previousBackStackEntry
  } else {
    entry
  }
  val owner = rememberExternalOwner(
    entry,
    source,
    account,
    ids,
    ownScheduleModel,
    navController,
    externalFactory,
    notices,
    onNotice,
  )
  val external = owner.takeIf { isOpenedSchedule }
  val visit = key(external) { external?.uiState?.collectAsStateWithLifecycle()?.value }
  val canPopToPreviousSchedule = isOpenedSchedule &&
    navController.previousBackStackEntry?.isScheduleDestination() == true

  LaunchedEffect(entry) {
    if (returnTarget != entry) {
      returnTarget = null
    }
  }
  val navigationEnabled = state.hasSession && !state.logoutPending
  ScheduleNavigationEffects(
    entry = entry,
    external = external,
    ids = ids,
    navigationEnabled = navigationEnabled,
    ownScheduleModel = ownScheduleModel,
    profileModel = profileModel,
    searchModel = searchModel,
    navController = navController,
    profileVisible = profileVisible,
    isProfile = isProfile,
    isSearch = isSearch,
    isOpenedSchedule = isOpenedSchedule,
  )
  val onReturnToOwn: () -> Unit = remember(navController) {
    {
      searchSession++
      returnToOwnDestination(navController)
    }
  }
  val scheduleActions = remember(ownScheduleModel, onReturnToOwn) {
    ownScheduleModel.dayActions.bind(
      ownScheduleModel::selectDay,
      ownScheduleModel::retryInitialSchedule,
      onReturnToOwn
    )
  }

  Scaffold(
    Modifier.imePadding(),
    topBar = {
      ScheduleScreenTopBar(
        state = visit?.schedule ?: state,
        isSettings = isSettings,
        isSearch = isSearch,
        canNavigateBack = canPopToPreviousSchedule,
        onNavigateBack = { navController.popBackStack() },
        onOpenProfileSettings = {
          if (!isProfile) {
            navigateScheduleTab(navController, ScheduleSection.PROFILE, isProfile)
          } else {
            navController.navigate(SettingsRoute) { launchSingleTop = true }
          }
        },
        onOpenSearch = { openSearchDestination(navController) },
      )
    },
    bottomBar = {
      if (!isSettings) {
        ScheduleTabs(
          enabled = navigationEnabled,
          isProfile = isProfile,
          onSelectSection = { section ->
            if (section == ScheduleSection.OWN && !isProfile) {
              if (isSearch) {
                navController.popBackStack()
              }
              returnTarget = navController.currentBackStackEntry
              returnToTodayTrigger++
            } else {
              navigateScheduleTab(navController, section, isProfile)
            }
          },
        )
      }
    },
  ) { padding ->
    val contentModifier = Modifier.padding(padding).consumeWindowInsets(padding)
      .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
    val externalContent: @Composable (ScheduleNavigationTarget?) -> Unit = { route ->
      if (entry?.toScheduleTarget() == route) {
        ExternalScheduleDestination(external, visit, onReturnToOwn, todayTrigger, contentModifier)
      }
    }
    ScheduleNavHost(
      navController = navController,
      own = {
        ScheduleDestinationScreen(
          state = state,
          isActive = entry?.destination?.hasRoute<OwnRoute>() == true,
          actions = scheduleActions,
          returnToTodayTrigger = todayTrigger,
          modifier = contentModifier,
        )
      },
      search = {
        ScheduleDirectory(
          state = search,
          directory = directory.forSearchResults(search.hasEntries),
          onQueryChange = searchModel::updateQuery,
          onCategoryChange = searchModel::updateCategory,
          onRetry = searchModel::retry,
          onChoose = { choice ->
            if (searchModel.chooseResult(choice)) {
              openScheduleDestination(
                navController = navController,
                choice = choice,
                day = owner?.selectedDay ?: state.selectedDay,
                visitId = ids.resolve(),
                popSearch = true,
              )
            }
          },
          modifier = contentModifier,
        )
      },
      group = { externalContent(it.toScheduleTarget()) },
      teacher = { externalContent(it.toScheduleTarget()) },
      profile = {
        if (profileVisible) {
          val profile by profileModel.uiState.collectAsStateWithLifecycle()
          ProfilePage("profile", contentModifier) {
            ProfileContent(
              state = profile.takeIf { it.account == account } ?: ProfileUiState(account = account),
              onRetry = profileModel::retryProfile,
              cacheClearing = settings.cacheClearing,
              logoutPending = state.logoutPending,
              personalSyncActive = own.syncActive,
              groupsDirectoryLoading = Catalog.GROUPS in search.directoryLoading,
              subgroups = {
                SubgroupBinding(subgroups(), account, settings.cacheClearing, state.logoutPending)
              },
            )
          }
        }
      },
      settings = {
        ProfilePage("profile-settings", contentModifier) {
          ProfileSettingsContent(
            state = settings,
            onSelectTheme = settingsModel::setTheme,
            onLogout = onLogout,
            sessionBusy = state.busy,
            logoutPending = state.logoutPending,
          )
        }
      },
    )
  }
}

private fun ScheduleDayActions.bind(
  selectDay: (Int) -> Unit,
  retry: () -> Unit,
  returnToOwn: () -> Unit,
) = ScheduleScreenActions(
  onSelectDay = selectDay,
  onRefreshVisibleSchedule = ::refreshVisibleSchedule,
  onEnsureScheduleDay = { choice, day -> ensureScheduleDay(choice, day) },
  onRetryInitialSchedule = retry,
  onOpenLessonParticipant = ::openLessonParticipant,
  onCancelParticipantLookup = ::cancelParticipantLookup,
  onReturnToOwn = returnToOwn,
)

@Composable
private fun ExternalScheduleDestination(
  external: ExternalScheduleViewModel?,
  visit: ExternalScheduleUiState?,
  onReturnToOwn: () -> Unit,
  todayTrigger: Int,
  modifier: Modifier = Modifier,
) {
  if (external == null || visit?.active != true) {
    return
  }
  ScheduleDestinationScreen(
    state = visit.schedule,
    isActive = true,
    actions = remember(external, onReturnToOwn) {
      external.dayActions.bind(external::selectDay, external::retry, onReturnToOwn)
    },
    returnToTodayTrigger = todayTrigger,
    modifier = modifier,
  )
}

@Composable
private fun ScheduleNavigationEffects(
  external: ExternalScheduleViewModel?,
  ids: ScheduleVisitIds,
  entry: NavBackStackEntry?,
  navigationEnabled: Boolean,
  ownScheduleModel: OwnScheduleViewModel,
  profileModel: ProfileViewModel,
  searchModel: SearchViewModel,
  navController: NavHostController,
  profileVisible: Boolean,
  isProfile: Boolean,
  isSearch: Boolean,
  isOpenedSchedule: Boolean,
) {
  LaunchedEffect(entry, external, ownScheduleModel, navController, ids) {
    if (entry == null ||
      (external == null && !entry.destination.hasRoute<OwnRoute>())
    ) {
      return@LaunchedEffect
    }
    (external?.navigationRequests ?: ownScheduleModel.navigationRequests).collect { request ->
      if (navController.currentBackStackEntry != entry) {
        return@collect
      }
      when (request) {
        is ScheduleNavigationRequest.OpenSchedule -> openScheduleDestination(
          navController = navController,
          choice = request.choice,
          day = request.day,
          visitId = ids.resolve(),
        )
      }
    }
  }
  LaunchedEffect(entry, external, ownScheduleModel, navigationEnabled, navController) {
    if (!navigationEnabled) {
      return@LaunchedEffect
    }
    if (entry == null) {
      return@LaunchedEffect
    }
    if (isSearch) {
      ownScheduleModel.cancelPendingRefresh()
    }
    if (isOpenedSchedule && external == null) {
      returnToOwnDestination(navController)
    }
    ownScheduleModel.syncSectionFromNavigation(
      if (isProfile) {
        ScheduleSection.PROFILE
      } else {
        ScheduleSection.OWN
      }
    )
  }
  if (entry != null) {
    LaunchedEffect(profileModel, profileVisible) {
      profileModel.onProfileScreenVisible(profileVisible)
    }
    LaunchedEffect(searchModel, isSearch) {
      if (isSearch) {
        searchModel.openSearch()
      } else {
        searchModel.closeSearch()
      }
    }
  }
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
