package ru.schedulekemsu.app.ui.schedule

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import kotlinx.coroutines.launch
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosAuthPhase
import ru.schedulekemsu.app.GroupDestination
import ru.schedulekemsu.app.OwnRoute
import ru.schedulekemsu.app.ProfileRoute
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleNavHost
import ru.schedulekemsu.app.ScheduleNavigationRequest
import ru.schedulekemsu.app.ScheduleViewModel
import ru.schedulekemsu.app.SearchDestination
import ru.schedulekemsu.app.SettingsRoute
import ru.schedulekemsu.app.TeacherDestination
import ru.schedulekemsu.app.isScheduleDestination
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.navigateScheduleTab
import ru.schedulekemsu.app.openScheduleDestination
import ru.schedulekemsu.app.openSearchDestination
import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
import ru.schedulekemsu.app.presentation.schedule.ScheduleUiState
import ru.schedulekemsu.app.presentation.search.SearchViewModel
import ru.schedulekemsu.app.presentation.settings.SettingsViewModel
import ru.schedulekemsu.app.returnToOwnDestination
import ru.schedulekemsu.app.toScheduleTarget
import ru.schedulekemsu.app.ui.design.KemsuBottomBar
import ru.schedulekemsu.app.ui.design.KemsuBottomTab
import ru.schedulekemsu.app.ui.design.KemsuButton
import ru.schedulekemsu.app.ui.design.KemsuCard
import ru.schedulekemsu.app.ui.design.KemsuDimensions
import ru.schedulekemsu.app.ui.design.KemsuIcon
import ru.schedulekemsu.app.ui.design.KemsuIconButton
import ru.schedulekemsu.app.ui.design.KemsuLineIcon
import ru.schedulekemsu.app.ui.design.KemsuShape
import ru.schedulekemsu.app.ui.design.KemsuText
import ru.schedulekemsu.app.ui.design.KemsuTopBar
import ru.schedulekemsu.app.ui.design.LocalKemsuColors
import ru.schedulekemsu.app.ui.design.ScheduleAgendaSkeleton
import ru.schedulekemsu.app.ui.design.rememberLoadingReveal
import ru.schedulekemsu.app.ui.profile.ProfileContent
import ru.schedulekemsu.app.ui.profile.ProfileSettingsContent
import ru.schedulekemsu.app.ui.state.ScheduleDayRequest
import ru.schedulekemsu.app.ui.state.ScheduleSection
import ru.schedulekemsu.app.ui.state.isScheduleLoading
import ru.schedulekemsu.app.ui.state.shouldEnsureScheduleDay
import ru.schedulekemsu.app.withSpacedInitials

@Composable
internal fun ScheduleScreen(
  state: ScheduleUiState,
  model: ScheduleViewModel,
  profileModel: ProfileViewModel,
  searchModel: SearchViewModel,
  settingsModel: SettingsViewModel,
  navController: NavHostController,
) {
  val search by searchModel.uiState.collectAsStateWithLifecycle()
  var searchSession by rememberSaveable { mutableIntStateOf(0) }
  val directory = key(searchSession) { rememberDirectoryState(search.query, search.category) }
  val entry by navController.currentBackStackEntryAsState()
  val isSettings = entry?.destination?.hasRoute<SettingsRoute>() == true
  val isProfile = entry?.destination?.hasRoute<ProfileRoute>() == true || isSettings
  val isSearch = entry?.destination?.hasRoute<SearchDestination>() == true
  val isOpenedSchedule = entry?.isScheduleDestination() == true
  val canPopToPreviousSchedule = isOpenedSchedule &&
    navController.previousBackStackEntry?.isScheduleDestination() == true

  ScheduleNavigationEffects(
    entry = entry,
    state = state,
    model = model,
    searchModel = searchModel,
    navController = navController,
    isProfile = isProfile,
    isSearch = isSearch,
    isOpenedSchedule = isOpenedSchedule,
  )
  val onReturnToOwn: () -> Unit = {
    searchSession++
    returnToOwnDestination(navController)
  }

  Scaffold(
    Modifier.imePadding(),
    topBar = {
      ScheduleScreenTopBar(
        state = state,
        navController = navController,
        isSettings = isSettings,
        isProfile = isProfile,
        isSearch = isSearch,
        canPopToPreviousSchedule = canPopToPreviousSchedule,
      )
    },
    bottomBar = { if (!isSettings) ScheduleTabs(state, navController, isProfile) },
  ) { padding ->
    val contentModifier = Modifier.padding(padding).consumeWindowInsets(padding)
      .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
    ScheduleNavHost(
      navController = navController,
      own = {
        ScheduleDestinationContent(
          state = state,
          model = model,
          modifier = contentModifier,
          initialDay = state.selectedDay,
          onReturnToOwn = onReturnToOwn,
          isActive = entry?.destination?.hasRoute<OwnRoute>() == true &&
            state.openedSchedule == null,
        )
      },
      search = {
        ScheduleDirectory(
          state = search,
          directory = directory,
          onQueryChange = searchModel::updateQuery,
          onCategoryChange = searchModel::updateCategory,
          onRetry = searchModel::retry,
          onChoose = { choice ->
            if (searchModel.chooseResult(choice)) {
              openScheduleDestination(
                navController = navController,
                choice = choice,
                day = state.selectedDay,
                visitId = model.allocateVisitId(),
                popSearch = true,
              )
            }
          },
          modifier = contentModifier,
        )
      },
      group = { destination ->
        ScheduleDestinationContent(
          state = state,
          model = model,
          modifier = contentModifier,
          initialDay = destination.day ?: state.selectedDay,
          onReturnToOwn = onReturnToOwn,
          isActive = entry?.destination?.hasRoute<GroupDestination>() == true &&
            state.openedSchedule?.key == (ScheduleKind.GROUP to destination.id),
        )
      },
      teacher = { destination ->
        ScheduleDestinationContent(
          state = state,
          model = model,
          modifier = contentModifier,
          initialDay = destination.day ?: state.selectedDay,
          onReturnToOwn = onReturnToOwn,
          isActive = entry?.destination?.hasRoute<TeacherDestination>() == true &&
            state.openedSchedule?.key == (ScheduleKind.TEACHER to destination.id),
        )
      },
      profile = {
        if (entry?.destination?.hasRoute<ProfileRoute>() == true) {
          ProfilePage(
            modifier = contentModifier,
            scheduleState = state,
            groupsDirectoryLoading = Catalog.GROUPS in search.directoryLoading,
            model = model,
            profileModel = profileModel,
            settingsModel = settingsModel,
            settings = false,
          )
        }
      },
      settings = {
        ProfilePage(
          modifier = contentModifier,
          scheduleState = state,
          groupsDirectoryLoading = Catalog.GROUPS in search.directoryLoading,
          model = model,
          profileModel = profileModel,
          settingsModel = settingsModel,
          settings = true,
        )
      },
    )
  }
}

@Composable
private fun ScheduleNavigationEffects(
  entry: androidx.navigation.NavBackStackEntry?,
  state: ScheduleUiState,
  model: ScheduleViewModel,
  searchModel: SearchViewModel,
  navController: NavHostController,
  isProfile: Boolean,
  isSearch: Boolean,
  isOpenedSchedule: Boolean,
) {
  LaunchedEffect(model, navController) {
    model.navigationRequests.collect { request ->
      when (request) {
        is ScheduleNavigationRequest.OpenSchedule -> openScheduleDestination(
          navController = navController,
          choice = request.choice,
          day = request.day,
          visitId = model.allocateVisitId(),
        )
      }
    }
  }
  LaunchedEffect(entry, state.hasSession, state.logoutPending) {
    if (!state.hasSession || state.logoutPending) {
      return@LaunchedEffect
    }
    val currentEntry = entry ?: return@LaunchedEffect
    when {
      isProfile -> model.syncSectionFromNavigation(ScheduleSection.PROFILE)

      isSearch -> model.syncSectionFromNavigation(ScheduleSection.OWN)

      isOpenedSchedule -> {
        val target = currentEntry.toScheduleTarget()
        if (target != null) {
          model.syncScheduleDestination(target.choice, target.day, target.visitId)
        } else {
          returnToOwnDestination(navController)
        }
      }

      else -> {
        model.syncSectionFromNavigation(ScheduleSection.OWN)
        model.returnToOwnSchedule()
      }
    }
  }
  LaunchedEffect(isSearch) {
    if (isSearch) {
      searchModel.openSearch()
    } else {
      searchModel.closeSearch()
    }
  }
}

@Composable
private fun ScheduleScreenTopBar(
  state: ScheduleUiState,
  navController: NavHostController,
  isSettings: Boolean,
  isProfile: Boolean,
  isSearch: Boolean,
  canPopToPreviousSchedule: Boolean,
) {
  when {
    isSettings -> KemsuTopBar(
      "Настройки",
      leading = {
        KemsuIconButton(
          KemsuIcon.Back,
          "К профилю",
          { navController.popBackStack() },
          onHeader = true,
        )
      },
    )

    isSearch -> KemsuTopBar(
      "Поиск расписания",
      leading = {
        KemsuIconButton(
          KemsuIcon.Back,
          "К расписанию",
          { navController.popBackStack() },
          onHeader = true,
        )
      },
    )

    else -> ScheduleTopBar(
      state = state,
      canNavigateBack = canPopToPreviousSchedule,
      onNavigateBack = { navController.popBackStack() },
      openProfileSettings = {
        if (!isProfile) {
          navController.navigate(ProfileRoute) { launchSingleTop = true }
        } else {
          navController.navigate(SettingsRoute) { launchSingleTop = true }
        }
      },
      onSearch = { openSearchDestination(navController) },
    )
  }
}

@Composable
private fun ScheduleDestinationContent(
  state: ScheduleUiState,
  model: ScheduleViewModel,
  modifier: Modifier,
  initialDay: Int,
  onReturnToOwn: () -> Unit,
  isActive: Boolean,
) {
  var selectedDay by rememberSaveable { mutableIntStateOf(initialDay) }
  var firstDay by rememberSaveable {
    mutableIntStateOf(mondayOf(selectedDay) - SCHEDULE_DAYS_BEFORE_ANCHOR)
  }
  val daysState = rememberLazyListState(initialFirstVisibleItemIndex = SCHEDULE_DAYS_BEFORE_ANCHOR)
  val listState = rememberLazyListState()
  val scope = rememberCoroutineScope()
  val today = kemerovoDay()

  LaunchedEffect(isActive, selectedDay) {
    if (isActive) {
      model.selectDay(selectedDay)
    }
  }

  val refreshToday = {
    selectedDay = today
    model.selectDay(today)
    firstDay = mondayOf(today) - SCHEDULE_DAYS_BEFORE_ANCHOR
    scope.launch {
      daysState.scrollToItem(SCHEDULE_DAYS_BEFORE_ANCHOR)
      listState.scrollToItem(0)
    }
    model.refreshVisibleSchedule(today, missingDay = false)
  }

  ScheduleContent(
    state = state,
    model = model,
    modifier = modifier,
    selectedDay = selectedDay,
    onDaySelected = { day ->
      selectedDay = day
      model.selectDay(day)
    },
    daysState = daysState,
    listState = listState,
    firstDay = firstDay,
    onManualRefresh = refreshToday,
    onReturnToOwn = onReturnToOwn,
    isActive = isActive,
  )
}

@Composable
private fun ProfilePage(
  modifier: Modifier,
  scheduleState: ScheduleUiState,
  groupsDirectoryLoading: Boolean,
  model: ScheduleViewModel,
  profileModel: ProfileViewModel,
  settingsModel: SettingsViewModel,
  settings: Boolean,
) {
  val profileState by profileModel.uiState.collectAsStateWithLifecycle()
  val settingsState by settingsModel.uiState.collectAsStateWithLifecycle()
  if (!settings) {
    DisposableEffect(profileModel) {
      profileModel.onProfileScreenVisible(true)
      onDispose { profileModel.onProfileScreenVisible(false) }
    }
  }
  LazyColumn(
    modifier.fillMaxSize(),
    state = rememberLazyListState(),
    contentPadding = PaddingValues(
      start = KemsuDimensions.ScreenInset,
      end = KemsuDimensions.ScreenInset,
      top = KemsuDimensions.ProfileTop,
      bottom = KemsuDimensions.ContentInset,
    ),
  ) {
    item(key = if (settings) "profile-settings" else "profile") {
      if (settings) {
        ProfileSettingsContent(
          state = settingsState,
          onSelectTheme = settingsModel::setTheme,
          onLogout = model::logout,
          sessionBusy = scheduleState.busy,
          logoutPending = scheduleState.logoutPending,
        )
      } else {
        ProfileContent(
          state = profileState,
          onRetry = profileModel::retryProfile,
          onSelectSubgroup = profileModel::selectSubgroup,
          cacheClearing = settingsState.cacheClearing,
          logoutPending = scheduleState.logoutPending,
          personalSyncActive = scheduleState.personalSyncActive,
          groupsDirectoryLoading = groupsDirectoryLoading,
        )
      }
    }
  }
}

@Composable
private fun ScheduleTopBar(
  state: ScheduleUiState,
  canNavigateBack: Boolean,
  onNavigateBack: () -> Unit,
  openProfileSettings: () -> Unit,
  onSearch: () -> Unit,
) {
    val focus = LocalFocusManager.current
    val auth = state.authorization
    val notice = state.message.takeIf { state.section == ScheduleSection.OWN } ?: when (auth.phase) {
        EiosAuthPhase.RECOVERY_REQUIRED, EiosAuthPhase.CODE_REQUIRED ->
            null
        EiosAuthPhase.PASSWORD_REQUIRED -> "При обновлении расписания потребуется пароль ЭИОС."
        else -> null
    }
  val showBack = state.section == ScheduleSection.OWN && canNavigateBack
  val back: (@Composable () -> Unit)? = if (showBack) {
    {
      KemsuIconButton(
        KemsuIcon.Back,
        "Назад",
        onClick = {
          focus.clearFocus()
          onNavigateBack()
        },
        onHeader = true,
      )
    }
  } else {
    null
  }
    Column {
        KemsuTopBar(title = state.section.title, leading = back, action = {
            when (state.section) {
                ScheduleSection.OWN ->
          KemsuIconButton(KemsuIcon.Search, "Поиск расписания", onSearch, onHeader = true)
                ScheduleSection.PROFILE ->
                    KemsuIconButton(KemsuIcon.Settings, "Настройки", openProfileSettings, onHeader = true)
            }
        })
        if (notice != null &&
            (state.section == ScheduleSection.PROFILE || state.refreshableSchedule == null)
        ) {
            // Keep the content reachable even for multiline notices in landscape.
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                        .heightIn(max = maxHeight / 3)
                        .verticalScroll(rememberScrollState())
                        .semantics { liveRegion = LiveRegionMode.Polite }
                        .padding(horizontal = KemsuDimensions.ScreenInset, vertical = KemsuDimensions.SmallGap)
                ) {
                    Text(
                        notice,
                        style = KemsuText.Body,
                        color = if (state.section == ScheduleSection.PROFILE) LocalKemsuColors.current.warning
                            else LocalContentColor.current
                    )
                }
            }
        }
    }
}

@Composable
private fun ScheduleSource(choice: Choice, reset: () -> Unit) {
    val (icon, label) = when (choice.kind) {
        ScheduleKind.GROUP -> KemsuIcon.Groups to "Группа ${choice.name}"
        ScheduleKind.TEACHER -> KemsuIcon.Profile to choice.name.withSpacedInitials()
        ScheduleKind.ROOM -> KemsuIcon.Location to choice.title
        null -> KemsuIcon.Institute to choice.title
    }
    // Keep the 44 dp card behind a separate 48 dp close target.
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        KemsuCard(
            Modifier.fillMaxWidth().heightIn(min = KemsuDimensions.SourceHeight),
            contentPadding = PaddingValues(
                start = KemsuDimensions.SourceStart,
                end = KemsuDimensions.TouchTarget,
                top = KemsuDimensions.ScheduleVerticalInset,
                bottom = KemsuDimensions.ScheduleVerticalInset
            ),
            verticalArrangement = Arrangement.Center
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.RowGap)
            ) {
                KemsuLineIcon(icon)
                Text(label, Modifier.weight(1f), style = KemsuText.Body)
            }
        }
        KemsuIconButton(KemsuIcon.Close, "Вернуться к своему расписанию", reset, compact = true)
    }
}

@Composable
private fun ScheduleTabs(
    state: ScheduleUiState,
    navController: NavHostController,
    isProfile: Boolean
) {
    val focus = LocalFocusManager.current
    KemsuBottomBar {
        for (section in ScheduleSection.entries) {
            val icon = when (section) {
                ScheduleSection.OWN -> KemsuIcon.Calendar
                ScheduleSection.PROFILE -> KemsuIcon.Profile
            }
            KemsuBottomTab(
                title = section.title,
                icon = icon,
                selected = if (section == ScheduleSection.PROFILE) isProfile else !isProfile,
                enabled = state.hasSession && !state.logoutPending,
                onClick = {
                    focus.clearFocus()
                    navigateScheduleTab(navController, section, isProfile)
                },
                modifier = Modifier.weight(1f).fillMaxHeight()
            )
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun ScheduleContent(
    state: ScheduleUiState,
    model: ScheduleViewModel,
    modifier: Modifier,
    selectedDay: Int,
    onDaySelected: (Int) -> Unit,
    daysState: LazyListState,
    listState: LazyListState,
    firstDay: Int,
    onManualRefresh: () -> Unit,
    onReturnToOwn: () -> Unit,
    isActive: Boolean
) {
    val opened = state.openedSchedule
    val schedule = state.visibleSchedule
    val refreshChoice = state.refreshableSchedule
    val pullState = rememberPullToRefreshState()
    val scheduleKey = refreshChoice?.key
    val refreshing = scheduleKey in state.manualRefreshes
    val calendar = state.academicCalendar
    val afterSemester = state.academicPeriod?.let { selectedDay > it.lastDay } == true
  val missingDay = !afterSemester && refreshChoice != null && !state.isDayCovered(selectedDay)
  val dayLoadFailed =
    scheduleKey?.let { ScheduleDayRequest(it, mondayOf(selectedDay)) } in state.dayLoadFailures
  val checkingCache = scheduleKey in state.openingSchedules
  val loadingDay = scheduleKey != null && scheduleKey in state.dayLoads
  val scheduleLoading = state.isScheduleLoading(selectedDay)
  val academicWeek = remember(schedule, selectedDay, calendar) {
    state.academicWeek(selectedDay)
  }
    val loadedContentReveal = rememberLoadingReveal(scheduleLoading)
    val refreshEnabled = !afterSemester && state.hasSession && !state.offline && !state.busy && !state.cacheClearing && !state.logoutPending &&
        (if (refreshChoice == null) !state.personalSyncActive else !checkingCache)
  LaunchedEffect(
    isActive,
    scheduleKey,
    state.scheduleVisit,
    selectedDay,
    state.offline,
    state.authorization.phase.waitsForUser,
    state.cacheClearing,
    state.logoutPending,
    state.hasSession,
    state.section,
    checkingCache,
    loadingDay,
    refreshing,
    dayLoadFailed,
    state.dayLoadFailures,
    state.dayLoads,
    schedule,
    state.academicPeriod,
    state.observedWeeks,
  ) {
    if (isActive && state.shouldEnsureScheduleDay(selectedDay)) {
      refreshChoice?.let { model.ensureScheduleDay(it, selectedDay) }
    }
  }
  DisposableEffect(model) {
    onDispose { model.cancelParticipantLookup() }
  }

    BoxWithConstraints(
        modifier.fillMaxSize().pullToRefresh(
            state = pullState,
            isRefreshing = refreshing,
            enabled = refreshEnabled,
            onRefresh = onManualRefresh
        )
    ) {
        val hasTimetable = schedule != null && !missingDay
        val topPadding = if (schedule == null && !scheduleLoading) KemsuDimensions.ScreenInset else KemsuDimensions.ContentInset
        val timetableMinHeight = (maxHeight - topPadding).coerceAtLeast(0.dp)
        LazyColumn(
            Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(
                start = KemsuDimensions.ScreenInset,
                end = KemsuDimensions.ScreenInset,
                top = topPadding,
                bottom = if (hasTimetable) 0.dp else topPadding
            ),
            verticalArrangement = Arrangement.spacedBy(KemsuDimensions.SourceGap)
        ) {
            if (schedule == null && opened == null) {
                state.message?.let { message -> item(key = "message") { Text(message) } }
            }

            when {
                scheduleLoading || missingDay -> item(key = "timetable") {
                    Column {
                        opened?.let {
                            ScheduleSource(it, onReturnToOwn)
                            Spacer(Modifier.height(KemsuDimensions.SourceGap))
                        }
                        ScheduleWeekDays(
                            daysState, firstDay, selectedDay, onDaySelected
                        )
                        ScheduleDayHeading(selectedDay, academicWeek, weekLoading = scheduleLoading)
                        if (scheduleLoading) {
                            ScheduleAgendaSkeleton(showGroup = refreshChoice?.kind == ScheduleKind.TEACHER)
                        } else {
                            val problem = if (state.offline) "Нет интернета. Расписание на эту дату не сохранено."
                                else "Не удалось загрузить расписание на выбранную дату."
                            Text(
                                if (state.offline) state.scheduleVisit?.cacheReadWarning ?: problem else state.message ?: scheduleKey?.let {
                                    state.dayMessages[ScheduleDayRequest(it, mondayOf(selectedDay))]
                                } ?: problem,
                                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                color = if (state.offline) LocalKemsuColors.current.warning else MaterialTheme.colorScheme.error,
                                style = KemsuText.Body
                            )
                            Spacer(Modifier.height(KemsuDimensions.SourceGap))
                            KemsuButton(
                                "Повторить загрузку",
                                onClick = { model.refreshVisibleSchedule(selectedDay, missingDay = true) },
                                enabled = refreshEnabled, secondary = true
                            )
                        }
                    }
                }
                schedule != null -> {
                    item(key = "timetable") {
                        Column(loadedContentReveal) {
                            val selectedSubgroup = state.personalStudentTimetable?.choice?.id
                                ?.let(state.savedSubgroups::get)
                            ScheduleTimetable(
                                schedule = schedule,
                                calendar = calendar,
                                selectedDay = selectedDay,
                                onDaySelected = onDaySelected,
                                daysState = daysState,
                                firstDay = firstDay,
                                selectedSubgroup = selectedSubgroup,
                                failed = dayLoadFailed,
                                refreshFailed = scheduleKey in state.refreshErrors,
                                onRetry = { model.refreshVisibleSchedule(selectedDay, missingDay = true) },
                                modifier = Modifier.heightIn(min = timetableMinHeight),
                                header = {
                                    opened?.let {
                                        ScheduleSource(it, onReturnToOwn)
                                        Spacer(Modifier.height(KemsuDimensions.SourceGap))
                                    }
                                    state.message?.let {
                                        Text(it)
                                        Spacer(Modifier.height(KemsuDimensions.SourceGap))
                                    }
                                },
                                status = { ScheduleStatus(state) },
                                onParticipantClick = { name, day, kind ->
                                    model.openLessonParticipant(schedule.choice, name, day, kind)
                                }
                            )
                        }
                    }
                }
                else -> item(key = "no-schedule") {
                    Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap)) {
                        Text(
                            when {
                                state.offline ->
                                    "Нет интернета. Сохранённого личного расписания нет."
                                state.personalScheduleError != null -> state.personalScheduleError
                                state.accountType == null -> "ЭИОС пока не сообщила тип аккаунта."
                                else -> "Расписание пока недоступно."
                            },
                            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            color = when {
                                state.offline ->
                                    LocalKemsuColors.current.warning
                                state.personalScheduleError != null -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            style = KemsuText.Body
                        )
                        if (!state.personalSyncActive) {
                            KemsuButton(
                                "Повторить загрузку", model::retryInitialSchedule,
                                enabled = refreshEnabled, secondary = true
                            )
                        }
                    }
                }
            }
        }
        if (refreshEnabled || refreshing) {
            PullToRefreshDefaults.Indicator(
                state = pullState,
                isRefreshing = refreshing,
                modifier = Modifier.align(Alignment.TopCenter),
                containerColor = MaterialTheme.colorScheme.surface,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun ScheduleStatus(state: ScheduleUiState) {
    val auth = state.authorization
    val key = state.refreshableSchedule?.key
    val refreshing = key in state.manualRefreshes || (state.personalSyncActive && state.openedSchedule == null && key !in state.refreshErrors)
    val problem = when {
        auth.phase.canOpenRecovery -> null
        auth.phase == EiosAuthPhase.PASSWORD_REQUIRED ->
            "При обновлении расписания потребуется пароль ЭИОС."
        refreshing -> null
        state.offline ->
            if (state.visibleSchedule == null) "Нет интернета. Сохранённого расписания нет."
            else "Нет интернета. Показаны сохранённые данные."
        key != null && key in state.refreshErrors ->
            state.refreshMessages[key] ?: "Не удалось обновить расписание."
        state.visibleSchedule == null -> "Расписание ещё не загружено."
        else -> null
    }
    val partialUpdate = state.partialScheduleUpdate && !refreshing &&
        state.section == ScheduleSection.OWN && state.openedSchedule == null
    if (problem == null && !partialUpdate) return

    val colors = LocalKemsuColors.current
    val statusColor = when {
        auth.phase == EiosAuthPhase.PASSWORD_REQUIRED || state.offline -> colors.warning
        key in state.refreshErrors ->
            MaterialTheme.colorScheme.error
        else -> colors.ink
    }
    KemsuCard(
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = KemsuShape.Compact,
        contentPadding = PaddingValues(horizontal = KemsuDimensions.RowGap, vertical = KemsuDimensions.Gap),
        verticalArrangement = Arrangement.spacedBy(KemsuDimensions.SmallGap)
    ) {
        if (problem != null) Text(problem, color = statusColor, style = MaterialTheme.typography.bodySmall)
        if (partialUpdate) {
            Text(
                "Обновление выполнено частично. Не все расписания удалось обновить. Сохранены последние успешно полученные данные.",
                color = colors.warning,
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}
