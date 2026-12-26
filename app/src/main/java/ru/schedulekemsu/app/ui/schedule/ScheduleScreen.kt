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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosAuthPhase
import ru.schedulekemsu.app.ObservedAcademicWeek
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.presentation.profile.ProfileUiState
import ru.schedulekemsu.app.presentation.schedule.ScheduleUiState
import ru.schedulekemsu.app.presentation.settings.SettingsUiState
import ru.schedulekemsu.app.ui.design.AppThemeMode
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

internal data class ScheduleScreenActions(
  val onSelectDay: (Int) -> Unit,
  val onRefreshVisibleSchedule: (Int, Boolean) -> Unit,
  val onEnsureScheduleDay: (Choice, Int) -> Unit,
  val onRetryInitialSchedule: () -> Unit,
  val onOpenLessonParticipant: (Choice, String, Int, ScheduleKind) -> Unit,
  val onCancelParticipantLookup: () -> Unit,
  val onReturnToOwn: () -> Unit,
)

@Composable
internal fun ScheduleScreenTopBar(
  state: ScheduleUiState,
  isSettings: Boolean,
  isProfile: Boolean,
  isSearch: Boolean,
  canNavigateBack: Boolean,
  onNavigateBack: () -> Unit,
  onOpenProfileSettings: () -> Unit,
  onOpenSearch: () -> Unit,
) {
  when {
    isSettings -> KemsuTopBar(
      "Настройки",
      leading = {
        KemsuIconButton(
          KemsuIcon.Back,
          "К профилю",
          onNavigateBack,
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
          onNavigateBack,
          onHeader = true,
        )
      },
    )

    else -> ScheduleTopBar(
      state = state,
      canNavigateBack = canNavigateBack,
      onNavigateBack = onNavigateBack,
      openProfileSettings = onOpenProfileSettings,
      onSearch = onOpenSearch,
    )
  }
}

@Composable
internal fun ScheduleDestinationScreen(
  state: ScheduleUiState,
  initialDay: Int,
  isActive: Boolean,
  actions: ScheduleScreenActions,
  modifier: Modifier = Modifier,
  returnToTodayTrigger: Int = 0,
  daysState: LazyListState = rememberLazyListState(
    initialFirstVisibleItemIndex = SCHEDULE_DAYS_BEFORE_ANCHOR,
  ),
  listState: LazyListState = rememberLazyListState(),
) {
  var savedDay by rememberSaveable { mutableIntStateOf(initialDay) }
  var firstDay by rememberSaveable {
    mutableIntStateOf(mondayOf(savedDay) - SCHEDULE_DAYS_BEFORE_ANCHOR)
  }
  var handledReturnToToday by remember { mutableIntStateOf(0) }
  var restoringDay by remember(isActive) {
    mutableStateOf(isActive && state.selectedDay != savedDay && returnToTodayTrigger == 0)
  }
  val selectedDay = if (isActive && !restoringDay) state.selectedDay else savedDay

  LaunchedEffect(isActive, state.selectedDay, savedDay) {
    if (isActive && restoringDay && state.selectedDay != savedDay) {
      actions.onSelectDay(savedDay)
    } else if (isActive) {
      restoringDay = false
      savedDay = state.selectedDay
    }
  }
  LaunchedEffect(returnToTodayTrigger, isActive) {
    if (isActive && returnToTodayTrigger != 0 && returnToTodayTrigger != handledReturnToToday) {
      handledReturnToToday = returnToTodayTrigger
      val today = kemerovoDay()
      savedDay = today
      actions.onSelectDay(today)
      firstDay = mondayOf(today) - SCHEDULE_DAYS_BEFORE_ANCHOR
      daysState.scrollToItem(SCHEDULE_DAYS_BEFORE_ANCHOR)
      listState.scrollToItem(0)
    }
  }

  ScheduleContent(
    state = state,
    actions = actions,
    modifier = modifier,
    selectedDay = selectedDay,
    onDaySelected = { day ->
      savedDay = day
      actions.onSelectDay(day)
    },
    daysState = daysState,
    listState = listState,
    firstDay = firstDay,
    onManualRefresh = { actions.onRefreshVisibleSchedule(selectedDay, false) },
    isActive = isActive,
  )
}

@Composable
internal fun ProfilePage(
  scheduleState: ScheduleUiState,
  profileState: ProfileUiState,
  settingsState: SettingsUiState,
  groupsDirectoryLoading: Boolean,
  settings: Boolean,
  onRetryProfile: () -> Unit,
  onSelectSubgroup: (Int, Int?) -> Unit,
  onSelectTheme: (AppThemeMode) -> Unit,
  onLogout: () -> Unit,
  modifier: Modifier = Modifier,
) {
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
          onSelectTheme = onSelectTheme,
          onLogout = onLogout,
          sessionBusy = scheduleState.busy,
          logoutPending = scheduleState.logoutPending,
        )
      } else {
        ProfileContent(
          state = profileState,
          onRetry = onRetryProfile,
          onSelectSubgroup = onSelectSubgroup,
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
internal fun ScheduleTabs(
  enabled: Boolean,
  isProfile: Boolean,
  onSelectSection: (ScheduleSection) -> Unit,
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
        enabled = enabled,
        onClick = {
          focus.clearFocus()
          onSelectSection(section)
        },
        modifier = Modifier.weight(1f).fillMaxHeight(),
      )
    }
  }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun ScheduleContent(
  state: ScheduleUiState,
  actions: ScheduleScreenActions,
  modifier: Modifier,
  selectedDay: Int,
  onDaySelected: (Int) -> Unit,
  daysState: LazyListState,
  listState: LazyListState,
  firstDay: Int,
  onManualRefresh: () -> Unit,
  isActive: Boolean,
) {
  val opened = state.openedSchedule
  val schedule = state.visibleSchedule
  val refreshChoice = state.refreshableSchedule
  val pullState = rememberPullToRefreshState()
  val scheduleKey = refreshChoice?.key
  val refreshing = scheduleKey in state.manualRefreshes
  val calendar = state.academicCalendar
  val afterSemester = state.isAfterSemester(selectedDay)
  val missingDay = state.isMissingDay(selectedDay, afterSemester)
  val dayLoadFailed = state.isDayLoadFailed(scheduleKey, selectedDay)
  val checkingCache = scheduleKey in state.openingSchedules
  val loadingDay = scheduleKey in state.dayLoads
  val scheduleLoading = state.isScheduleLoading(selectedDay)
  val academicWeek = remember(schedule, selectedDay, calendar) {
    state.academicWeek(selectedDay)
  }
  val loadedContentReveal = rememberLoadingReveal(scheduleLoading)
  val refreshEnabled = state.canPullRefresh(afterSemester, refreshChoice != null, checkingCache)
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
      refreshChoice?.let { actions.onEnsureScheduleDay(it, selectedDay) }
    }
  }
  DisposableEffect(actions) {
    onDispose { actions.onCancelParticipantLookup() }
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
          ScheduleMissingDayItem(
            state = state,
            opened = opened,
            refreshChoice = refreshChoice,
            scheduleKey = scheduleKey,
            daysState = daysState,
            firstDay = firstDay,
            selectedDay = selectedDay,
            academicWeek = academicWeek,
            scheduleLoading = scheduleLoading,
            refreshEnabled = refreshEnabled,
            onDaySelected = onDaySelected,
            actions = actions,
          )
        }

        schedule != null -> item(key = "timetable") {
          ScheduleLoadedItem(
            state = state,
            schedule = schedule,
            opened = opened,
            scheduleKey = scheduleKey,
            daysState = daysState,
            firstDay = firstDay,
            selectedDay = selectedDay,
            dayLoadFailed = dayLoadFailed,
            timetableMinHeight = timetableMinHeight,
            onDaySelected = onDaySelected,
            actions = actions,
            modifier = loadedContentReveal,
          )
        }

        else -> item(key = "no-schedule") {
          ScheduleEmptyItem(
            state = state,
            refreshEnabled = refreshEnabled,
            onRetry = actions.onRetryInitialSchedule,
          )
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

private fun ScheduleUiState.isAfterSemester(selectedDay: Int): Boolean =
  academicPeriod?.let { selectedDay > it.lastDay } == true

private fun ScheduleUiState.isMissingDay(selectedDay: Int, afterSemester: Boolean): Boolean =
  !afterSemester && refreshableSchedule != null && !isDayCovered(selectedDay)

private fun ScheduleUiState.isDayLoadFailed(
  scheduleKey: Pair<ScheduleKind, Int>?,
  selectedDay: Int,
): Boolean = scheduleKey?.let { ScheduleDayRequest(it, mondayOf(selectedDay)) } in dayLoadFailures

private fun ScheduleUiState.canPullRefresh(
  afterSemester: Boolean,
  hasRefreshChoice: Boolean,
  checkingCache: Boolean,
): Boolean {
  val ready = !afterSemester && hasSession && !offline && !busy && !cacheClearing && !logoutPending
  val idle = if (hasRefreshChoice) !checkingCache else !personalSyncActive
  return ready && idle
}

@Composable
private fun ScheduleMissingDayItem(
  state: ScheduleUiState,
  opened: Choice?,
  refreshChoice: Choice?,
  scheduleKey: Pair<ScheduleKind, Int>?,
  daysState: LazyListState,
  firstDay: Int,
  selectedDay: Int,
  academicWeek: ObservedAcademicWeek?,
  scheduleLoading: Boolean,
  refreshEnabled: Boolean,
  onDaySelected: (Int) -> Unit,
  actions: ScheduleScreenActions,
) {
  Column {
    opened?.let {
      ScheduleSource(it, actions.onReturnToOwn)
      Spacer(Modifier.height(KemsuDimensions.SourceGap))
    }
    ScheduleWeekDays(daysState, firstDay, selectedDay, onDaySelected)
    ScheduleDayHeading(selectedDay, academicWeek, weekLoading = scheduleLoading)
    if (scheduleLoading) {
      ScheduleAgendaSkeleton(showGroup = refreshChoice?.kind == ScheduleKind.TEACHER)
    } else {
      val fallback = if (state.offline) {
        "Нет интернета. Расписание на эту дату не сохранено."
      } else {
        "Не удалось загрузить расписание на выбранную дату."
      }
      val text = if (state.offline) {
        state.scheduleVisit?.cacheReadWarning ?: fallback
      } else {
        state.message
          ?: scheduleKey?.let { state.dayMessages[ScheduleDayRequest(it, mondayOf(selectedDay))] }
          ?: fallback
      }
      Text(
        text,
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (state.offline) {
          LocalKemsuColors.current.warning
        } else {
          MaterialTheme.colorScheme.error
        },
        style = KemsuText.Body,
      )
      Spacer(Modifier.height(KemsuDimensions.SourceGap))
      KemsuButton(
        "Повторить загрузку",
        onClick = { actions.onRefreshVisibleSchedule(selectedDay, true) },
        enabled = refreshEnabled,
        secondary = true,
      )
    }
  }
}

@Composable
private fun ScheduleLoadedItem(
  state: ScheduleUiState,
  schedule: TimeTable,
  opened: Choice?,
  scheduleKey: Pair<ScheduleKind, Int>?,
  daysState: LazyListState,
  firstDay: Int,
  selectedDay: Int,
  dayLoadFailed: Boolean,
  timetableMinHeight: Dp,
  onDaySelected: (Int) -> Unit,
  actions: ScheduleScreenActions,
  modifier: Modifier = Modifier,
) {
  Column(modifier) {
    val selectedSubgroup = state.personalStudentTimetable?.choice?.id
      ?.let(state.savedSubgroups::get)
    ScheduleTimetable(
      schedule = schedule,
      calendar = state.academicCalendar,
      selectedDay = selectedDay,
      onDaySelected = onDaySelected,
      daysState = daysState,
      firstDay = firstDay,
      selectedSubgroup = selectedSubgroup,
      failed = dayLoadFailed,
      refreshFailed = scheduleKey in state.refreshErrors,
      onRetry = { actions.onRefreshVisibleSchedule(selectedDay, true) },
      modifier = Modifier.heightIn(min = timetableMinHeight),
      header = {
        opened?.let {
          ScheduleSource(it, actions.onReturnToOwn)
          Spacer(Modifier.height(KemsuDimensions.SourceGap))
        }
        state.message?.let {
          Text(it)
          Spacer(Modifier.height(KemsuDimensions.SourceGap))
        }
      },
      status = { ScheduleStatus(state) },
      onParticipantClick = { name, day, kind ->
        actions.onOpenLessonParticipant(schedule.choice, name, day, kind)
      },
    )
  }
}

@Composable
private fun ScheduleEmptyItem(
  state: ScheduleUiState,
  refreshEnabled: Boolean,
  onRetry: () -> Unit,
) {
  Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap)) {
    Text(
      when {
        state.offline -> "Нет интернета. Сохранённого личного расписания нет."
        state.personalScheduleError != null -> state.personalScheduleError
        state.accountType == null -> "ЭИОС пока не сообщила тип аккаунта."
        else -> "Расписание пока недоступно."
      },
      Modifier.semantics { liveRegion = LiveRegionMode.Polite },
      color = when {
        state.offline -> LocalKemsuColors.current.warning
        state.personalScheduleError != null -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
      },
      style = KemsuText.Body,
    )
    if (!state.personalSyncActive) {
      KemsuButton(
        "Повторить загрузку",
        onRetry,
        enabled = refreshEnabled,
        secondary = true,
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
