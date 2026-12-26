package ru.schedulekemsu.app.ui.schedule

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.NavDestination.Companion.hasRoute
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosAuthPhase
import ru.schedulekemsu.app.ProfileRoute
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleNavHost
import ru.schedulekemsu.app.ScheduleViewModel
import ru.schedulekemsu.app.SettingsRoute
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.navigateScheduleTab
import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
import ru.schedulekemsu.app.presentation.schedule.ScheduleUiState
import ru.schedulekemsu.app.presentation.search.ScheduleSearchCategory
import ru.schedulekemsu.app.presentation.search.SearchUiState
import ru.schedulekemsu.app.presentation.search.SearchViewModel
import ru.schedulekemsu.app.presentation.settings.SettingsViewModel
import ru.schedulekemsu.app.ui.state.ScheduleDayRequest
import ru.schedulekemsu.app.ui.state.ScheduleSection
import ru.schedulekemsu.app.ui.state.isScheduleLoading
import ru.schedulekemsu.app.ui.state.shouldEnsureScheduleDay
import ru.schedulekemsu.app.withSpacedInitials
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
import ru.schedulekemsu.app.ui.design.LocalKemsuColors
import ru.schedulekemsu.app.ui.design.KemsuTopBar
import ru.schedulekemsu.app.ui.design.ScheduleAgendaSkeleton
import ru.schedulekemsu.app.ui.design.rememberLoadingReveal
import ru.schedulekemsu.app.ui.profile.ProfileContent
import ru.schedulekemsu.app.ui.profile.ProfileSettingsContent

@Composable
internal fun ScheduleScreen(
  state: ScheduleUiState,
  model: ScheduleViewModel,
  profileModel: ProfileViewModel,
  searchModel: SearchViewModel,
  settingsModel: SettingsViewModel,
  navController: NavHostController,
) {
    val tabState = rememberSaveableStateHolder()
  val search by searchModel.uiState.collectAsStateWithLifecycle()
    var searchSession by rememberSaveable { mutableIntStateOf(0) }
    val directory = key(searchSession) { rememberDirectoryState(search.query, search.category) }
    val entry by navController.currentBackStackEntryAsState()
    val isSettings = entry?.destination?.hasRoute<SettingsRoute>() == true
    val isProfile = entry?.destination?.hasRoute<ProfileRoute>() == true || isSettings
    LaunchedEffect(isProfile, state.section, state.hasSession, state.logoutPending) {
        if (state.hasSession && !state.logoutPending) {
            val routeSection = if (isProfile) ScheduleSection.PROFILE else ScheduleSection.OWN
            if (state.section != routeSection) model.syncSectionFromNavigation(routeSection)
        }
    }
    var savedVisitIds by rememberSaveable { mutableStateOf(longArrayOf()) }
    LaunchedEffect(state.scheduleVisit, state.scheduleHistory) {
        val activeIds = (state.scheduleHistory.mapNotNull { it.visit?.id } + listOfNotNull(state.scheduleVisit?.id)).toSet()
        for (id in savedVisitIds) {
            if (id !in activeIds) tabState.removeState(id)
        }
        savedVisitIds = activeIds.toLongArray()
    }
    Scaffold(
        Modifier.imePadding(),
        topBar = {
            when {
                isSettings -> KemsuTopBar("Настройки", leading = {
                    KemsuIconButton(KemsuIcon.Back, "К профилю", { navController.popBackStack() }, onHeader = true)
                })

        !isProfile && search.visible -> KemsuTopBar(
          "Поиск расписания",
          leading = {
            KemsuIconButton(
              KemsuIcon.Back,
              "К расписанию",
              searchModel::closeSearch,
              onHeader = true,
            )
          },
        )

                else -> ScheduleTopBar(
                    state, model,
                    openProfileSettings = {
                        if (!isProfile) navController.navigate(ProfileRoute)
                        else navController.navigate(SettingsRoute)
                    },
          onSearch = searchModel::openSearch
                )
            }
        },
        bottomBar = { if (!isSettings) ScheduleTabs(state, navController, isProfile) }
    ) { padding ->
        val contentModifier = Modifier.padding(padding).consumeWindowInsets(padding)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
        ScheduleNavHost(
            navController = navController,
            own = {
                if (!isProfile) ScheduleOwnContent(
                    state, search, model, contentModifier, tabState, directory, isActive = true,
          onCloseSearch = searchModel::closeSearch,
          onSearchQueryChange = searchModel::updateQuery,
          onSearchCategoryChange = searchModel::updateCategory,
          onRetrySearch = searchModel::retry,
          onChooseSearchResult = { choice, day ->
            if (searchModel.chooseResult(choice)) {
              model.openScheduleFromSearch(choice, day)
            }
          },
                    onReturnToOwn = {
                        searchSession++
                        model.returnToOwnSchedule()
                    }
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
      }
        )
    }
}

@Composable
private fun ScheduleOwnContent(
    state: ScheduleUiState,
    searchState: SearchUiState,
    model: ScheduleViewModel,
    modifier: Modifier,
    tabState: androidx.compose.runtime.saveable.SaveableStateHolder,
    directory: DirectoryState,
    isActive: Boolean,
  onCloseSearch: () -> Unit,
  onSearchQueryChange: (String) -> Unit,
  onSearchCategoryChange: (ScheduleSearchCategory) -> Unit,
  onRetrySearch: (ScheduleSearchCategory) -> Unit,
  onChooseSearchResult: (Choice, Int) -> Unit,
    onReturnToOwn: () -> Unit
) {
        val contentKey = state.scheduleVisit?.id ?: ScheduleSection.OWN.name
        tabState.SaveableStateProvider(contentKey) {
        val visitId = state.scheduleVisit?.id
        var selectedDay by rememberSaveable(visitId) {
            mutableIntStateOf(state.scheduleVisit?.selectedDay ?: kemerovoDay())
        }
        var firstDay by rememberSaveable {
            mutableIntStateOf(mondayOf(selectedDay) - SCHEDULE_DAYS_BEFORE_ANCHOR)
        }
        val daysState = rememberLazyListState(initialFirstVisibleItemIndex = SCHEDULE_DAYS_BEFORE_ANCHOR)
        val listState = rememberLazyListState()
        val scope = rememberCoroutineScope()
        val today = kemerovoDay()
        val refreshToday = {
            selectedDay = today
            firstDay = mondayOf(today) - SCHEDULE_DAYS_BEFORE_ANCHOR
            scope.launch {
                daysState.scrollToItem(SCHEDULE_DAYS_BEFORE_ANCHOR)
                listState.scrollToItem(0)
            }
            model.refreshVisibleSchedule(today, missingDay = false)
        }
    if (searchState.visible) {
      BackHandler(enabled = isActive, onBack = onCloseSearch)
      ScheduleDirectory(
        state = searchState,
        directory = directory,
        onQueryChange = onSearchQueryChange,
        onCategoryChange = onSearchCategoryChange,
        onRetry = onRetrySearch,
        onChoose = { choice -> onChooseSearchResult(choice, selectedDay) },
        modifier = modifier,
      )
    } else {
            ScheduleContent(
                state, model, modifier,
                selectedDay = selectedDay,
                onDaySelected = { day ->
                    selectedDay = day
          model.selectDay(day)
          visitId?.let { model.updateScheduleVisitDay(it, day) }
                },
                daysState = daysState,
                listState = listState,
                firstDay = firstDay,
                onManualRefresh = refreshToday,
                onReturnToOwn = onReturnToOwn,
                isActive = isActive
            )
        }
    }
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
    model: ScheduleViewModel,
    openProfileSettings: () -> Unit,
  onSearch: () -> Unit
) {
    val focus = LocalFocusManager.current
    val auth = state.authorization
    val notice = state.message.takeIf { state.section == ScheduleSection.OWN } ?: when (auth.phase) {
        EiosAuthPhase.RECOVERY_REQUIRED, EiosAuthPhase.CODE_REQUIRED ->
            null
        EiosAuthPhase.PASSWORD_REQUIRED -> "При обновлении расписания потребуется пароль ЭИОС."
        else -> null
    }
    val back: (@Composable () -> Unit)? = if (state.section == ScheduleSection.OWN && state.scheduleHistory.size > 1) {
        {
            KemsuIconButton(
                KemsuIcon.Back,
                "Назад",
                onClick = {
                    focus.clearFocus()
                    model.closeSchedule()
                },
                onHeader = true
            )
        }
    } else null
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
        scheduleKey, state.scheduleVisit, selectedDay, state.offline, state.authorization.phase.waitsForUser,
    state.cacheClearing, state.logoutPending, state.hasSession, state.section,
        checkingCache, loadingDay, refreshing, dayLoadFailed, state.dayLoadFailures, state.dayLoads, schedule,
        state.academicPeriod, state.observedWeeks
    ) {
        if (state.shouldEnsureScheduleDay(selectedDay)) {
            refreshChoice?.let { model.ensureScheduleDay(it, selectedDay) }
        }
    }
  DisposableEffect(model) {
    onDispose { model.cancelParticipantLookup() }
  }

    val focus = LocalFocusManager.current
    BackHandler(enabled = isActive && opened != null) {
        focus.clearFocus()
        model.closeSchedule()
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
