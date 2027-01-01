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
import ru.schedulekemsu.app.PersonalScheduleAvailability
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.domain.model.EiosAuthPhase
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.presentation.schedule.ScheduleDayUiState
import ru.schedulekemsu.app.presentation.schedule.ScheduleDisplay
import ru.schedulekemsu.app.presentation.schedule.ScheduleSection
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
  state: ScheduleDisplay,
  isSettings: Boolean,
  isSearch: Boolean,
  canNavigateBack: Boolean,
  onNavigateBack: () -> Unit,
  onOpenProfileSettings: () -> Unit,
  onOpenSearch: () -> Unit,
) {
  if (isSettings || isSearch) {
    KemsuTopBar(
      if (isSettings) {
        "Настройки"
      } else {
        "Поиск расписания"
      },
      leading = {
        KemsuIconButton(
          KemsuIcon.BACK,
          if (isSettings) {
            "К профилю"
          } else {
            "К расписанию"
          },
          onNavigateBack,
          onHeader = true,
        )
      },
    )
  } else {
    ScheduleTopBar(state, canNavigateBack, onNavigateBack, onOpenProfileSettings, onOpenSearch)
  }
}

@Composable
internal fun ScheduleDestinationScreen(
  state: ScheduleDisplay,
  isActive: Boolean,
  actions: ScheduleScreenActions,
  modifier: Modifier = Modifier,
  returnToTodayTrigger: Int = 0,
  daysState: LazyListState = rememberLazyListState(
    initialFirstVisibleItemIndex = SCHEDULE_DAYS_BEFORE_ANCHOR,
  ),
  listState: LazyListState = rememberLazyListState(),
) {
  var savedDay by rememberSaveable { mutableIntStateOf(state.selectedDay) }
  var firstDay by rememberSaveable {
    mutableIntStateOf(mondayOf(savedDay) - SCHEDULE_DAYS_BEFORE_ANCHOR)
  }
  var handledReturnToToday by remember { mutableIntStateOf(0) }
  var restoringDay by remember(isActive) {
    mutableStateOf(
      state.scheduleVisit == null && isActive && state.selectedDay != savedDay &&
        returnToTodayTrigger == 0,
    )
  }
  val selectedDay = if (isActive && !restoringDay) {
    state.selectedDay
  } else {
    savedDay
  }

  LaunchedEffect(isActive, state.selectedDay, actions) {
    if (isActive && restoringDay && state.selectedDay != savedDay) {
      actions.onSelectDay(savedDay)
    } else if (isActive) {
      restoringDay = false
      savedDay = state.selectedDay
    }
  }
  LaunchedEffect(returnToTodayTrigger, isActive, actions) {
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
    isActive = isActive,
  )
}

@Composable
private fun ScheduleTopBar(
  state: ScheduleDisplay,
  canNavigateBack: Boolean,
  onNavigateBack: () -> Unit,
  openProfileSettings: () -> Unit,
  onSearch: () -> Unit,
) {
  val focus = LocalFocusManager.current
  val notice = state.message.takeIf { state.section == ScheduleSection.OWN }
    ?: "При обновлении расписания потребуется пароль ЭИОС.".takeIf {
      state.authorization.phase == EiosAuthPhase.PASSWORD_REQUIRED
    }
  val showBack = state.section == ScheduleSection.OWN && canNavigateBack
  val back: (@Composable () -> Unit)? = if (showBack) {
    {
      KemsuIconButton(
        KemsuIcon.BACK,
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
    KemsuTopBar(
      title = state.section.title,
      leading = back,
      action = {
        when (state.section) {
          ScheduleSection.OWN ->
            KemsuIconButton(KemsuIcon.SEARCH, "Поиск расписания", onSearch, onHeader = true)

          ScheduleSection.PROFILE ->
            KemsuIconButton(
              KemsuIcon.SETTINGS,
              "Настройки",
              openProfileSettings,
              onHeader = true
            )
        }
      }
    )
    if (notice != null &&
      (state.section == ScheduleSection.PROFILE || state.refreshableSchedule == null)
    ) {
      // Keep the content reachable even for multiline notices in landscape.
      BoxWithConstraints(Modifier.fillMaxWidth()) {
        Column(
          Modifier.fillMaxWidth()
            .windowInsetsPadding(
              WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
            )
            .heightIn(max = maxHeight / 3)
            .verticalScroll(rememberScrollState())
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(
              horizontal = KemsuDimensions.ScreenInset,
              vertical = KemsuDimensions.SmallGap
            )
        ) {
          Text(
            notice,
            style = KemsuText.Body,
            color = if (state.section ==
              ScheduleSection.PROFILE
            ) {
              LocalKemsuColors.current.warning
            } else {
              LocalContentColor.current
            }
          )
        }
      }
    }
  }
}

@Composable
private fun ScheduleSource(choice: Choice?, reset: () -> Unit) {
  if (choice == null) {
    return
  }
  val (icon, label) = when (choice.kind) {
    ScheduleKind.GROUP -> KemsuIcon.GROUPS to "Группа ${choice.name}"
    ScheduleKind.TEACHER -> KemsuIcon.PROFILE to choice.name.withSpacedInitials()
    ScheduleKind.ROOM -> KemsuIcon.LOCATION to choice.title
    null -> KemsuIcon.INSTITUTE to choice.title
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
    KemsuIconButton(KemsuIcon.CLOSE, "Вернуться к своему расписанию", reset, compact = true)
  }
  Spacer(Modifier.height(KemsuDimensions.SourceGap))
}

@Composable
internal fun ScheduleTabs(
  enabled: Boolean,
  isProfile: Boolean,
  onSelectSection: (ScheduleSection) -> Unit,
) {
  val focus = LocalFocusManager.current
  val selected = if (isProfile) {
    ScheduleSection.PROFILE
  } else {
    ScheduleSection.OWN
  }
  KemsuBottomBar {
    for (section in ScheduleSection.entries) {
      val icon = when (section) {
        ScheduleSection.OWN -> KemsuIcon.CALENDAR
        ScheduleSection.PROFILE -> KemsuIcon.PROFILE
      }
      KemsuBottomTab(
        title = section.title,
        icon = icon,
        selected = section == selected,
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
  state: ScheduleDisplay,
  actions: ScheduleScreenActions,
  modifier: Modifier,
  selectedDay: Int,
  onDaySelected: (Int) -> Unit,
  daysState: LazyListState,
  listState: LazyListState,
  firstDay: Int,
  isActive: Boolean,
) {
  val opened = state.openedSchedule
  val day = remember(state, selectedDay) { ScheduleDayUiState(state, selectedDay) }
  val schedule = day.schedule
  val pullState = rememberPullToRefreshState()
  val loadedContentReveal = rememberLoadingReveal(day.loading)
  val ensure = isActive && day.needsEnsure
  LaunchedEffect(
    actions,
    state.account?.sessionGeneration,
    state.scheduleVisit?.id,
    day.choice?.key,
    selectedDay,
    ensure,
  ) {
    if (ensure) {
      day.choice?.let { actions.onEnsureScheduleDay(it, selectedDay) }
    }
  }
  DisposableEffect(actions.onCancelParticipantLookup) {
    onDispose { actions.onCancelParticipantLookup() }
  }

  BoxWithConstraints(
    modifier.fillMaxSize().pullToRefresh(
      state = pullState,
      isRefreshing = day.refreshing,
      enabled = day.canRefresh,
      onRefresh = { actions.onRefreshVisibleSchedule(day.day, false) }
    )
  ) {
    val hasTimetable = schedule != null && !day.missing
    val topPadding = if (schedule == null &&
      !day.loading
    ) {
      KemsuDimensions.ScreenInset
    } else {
      KemsuDimensions.ContentInset
    }
    val timetableMinHeight = (maxHeight - topPadding).coerceAtLeast(0.dp)
    LazyColumn(
      Modifier.fillMaxSize(),
      state = listState,
      contentPadding = PaddingValues(
        start = KemsuDimensions.ScreenInset,
        end = KemsuDimensions.ScreenInset,
        top = topPadding,
        bottom = if (hasTimetable) {
          0.dp
        } else {
          topPadding
        }
      ),
      verticalArrangement = Arrangement.spacedBy(KemsuDimensions.SourceGap)
    ) {
      if (schedule == null && opened == null) {
        state.message?.let { message -> item(key = "message") { Text(message) } }
      }

      when {
        day.loading || day.missing -> item(key = "timetable") {
          ScheduleMissingDayItem(
            state = state,
            day = day,
            daysState = daysState,
            firstDay = firstDay,
            onDaySelected = onDaySelected,
            actions = actions,
          )
        }

        schedule != null -> item(key = "timetable") {
          ScheduleLoadedItem(
            state = state,
            day = day,
            daysState = daysState,
            firstDay = firstDay,
            timetableMinHeight = timetableMinHeight,
            onDaySelected = onDaySelected,
            actions = actions,
            modifier = loadedContentReveal,
          )
        }

        else -> item(key = "no-schedule") {
          ScheduleEmptyItem(
            state = state,
            refreshEnabled = day.canRefresh,
            onRetry = actions.onRetryInitialSchedule,
          )
        }
      }
    }
    if (day.canRefresh || day.refreshing) {
      PullToRefreshDefaults.Indicator(
        state = pullState,
        isRefreshing = day.refreshing,
        modifier = Modifier.align(Alignment.TopCenter),
        containerColor = MaterialTheme.colorScheme.surface,
        color = MaterialTheme.colorScheme.onSurface
      )
    }
  }
}

@Composable
private fun ScheduleMissingDayItem(
  state: ScheduleDisplay,
  day: ScheduleDayUiState,
  daysState: LazyListState,
  firstDay: Int,
  onDaySelected: (Int) -> Unit,
  actions: ScheduleScreenActions,
) {
  Column {
    ScheduleSource(state.openedSchedule, actions.onReturnToOwn)
    ScheduleWeekDays(daysState, firstDay, day.day, onDaySelected)
    ScheduleDayHeading(day.day, day.academicWeek, weekLoading = day.loading)
    if (day.loading) {
      ScheduleAgendaSkeleton(showGroup = day.choice?.kind == ScheduleKind.TEACHER)
    } else {
      Text(
        day.missingMessage,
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
        onClick = { actions.onRefreshVisibleSchedule(day.day, true) },
        enabled = day.canRefresh,
        secondary = true,
      )
    }
  }
}

@Composable
private fun ScheduleLoadedItem(
  state: ScheduleDisplay,
  day: ScheduleDayUiState,
  daysState: LazyListState,
  firstDay: Int,
  timetableMinHeight: Dp,
  onDaySelected: (Int) -> Unit,
  actions: ScheduleScreenActions,
  modifier: Modifier = Modifier,
) {
  Column(modifier) {
    ScheduleTimetable(
      selected = day,
      onDaySelected = onDaySelected,
      daysState = daysState,
      firstDay = firstDay,
      onRetry = { actions.onRefreshVisibleSchedule(day.day, true) },
      modifier = Modifier.heightIn(min = timetableMinHeight),
      header = {
        ScheduleSource(state.openedSchedule, actions.onReturnToOwn)
        state.message?.let {
          Text(it)
          Spacer(Modifier.height(KemsuDimensions.SourceGap))
        }
      },
      onParticipantClick = actions.onOpenLessonParticipant,
    )
  }
}

@Composable
private fun ScheduleEmptyItem(
  state: ScheduleDisplay,
  refreshEnabled: Boolean,
  onRetry: () -> Unit,
) {
  Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap)) {
    Text(
      when {
        state.offline -> "Нет интернета. Сохранённого личного расписания нет."

        state.sync.error != null -> state.sync.error

        state.sync.availability == PersonalScheduleAvailability.NO_PERSONAL_SCHEDULE ->
          "Сведения о группе и личном расписании отсутствуют в ответе ЭИОС. " +
            "Можно воспользоваться поиском расписания."

        state.sync.availability == PersonalScheduleAvailability.EMPTY_SCHEDULE ->
          "ЭИОС вернула пустое личное расписание на текущий период."

        state.sync.availability == PersonalScheduleAvailability.ACCESS_RESTRICTED ->
          "Доступ к личному расписанию ограничен ЭИОС."

        state.account?.role == null -> "Личное расписание пока недоступно."

        else -> "Расписание пока недоступно."
      },
      Modifier.semantics { liveRegion = LiveRegionMode.Polite },
      color = when {
        state.offline -> LocalKemsuColors.current.warning
        state.sync.error != null -> MaterialTheme.colorScheme.error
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
internal fun ScheduleStatus(day: ScheduleDayUiState) {
  val problem = day.status
  val partialUpdate = day.partialUpdate
  if (problem == null && !partialUpdate) {
    return
  }

  val colors = LocalKemsuColors.current
  val statusColor = when {
    day.statusWarning -> colors.warning
    day.refreshFailed -> MaterialTheme.colorScheme.error
    else -> colors.ink
  }
  KemsuCard(
    modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    shape = KemsuShape.Compact,
    contentPadding = PaddingValues(
      horizontal = KemsuDimensions.RowGap,
      vertical = KemsuDimensions.Gap
    ),
    verticalArrangement = Arrangement.spacedBy(KemsuDimensions.SmallGap)
  ) {
    if (problem != null) {
      Text(problem, color = statusColor, style = MaterialTheme.typography.bodySmall)
    }
    if (partialUpdate) {
      Text(
        "Обновление выполнено частично. Не все расписания удалось обновить. Сохранены последние успешно полученные данные.",
        color = colors.warning,
        style = MaterialTheme.typography.bodySmall
      )
    }
  }
}
