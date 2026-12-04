package ru.schedulekemsu.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp

private const val WEEK_PAGE_COUNT = 53
private const val WEEK_CENTER_PAGE = WEEK_PAGE_COUNT / 2

@Composable
internal fun ScheduleScreen(state: ScreenState, model: ScheduleViewModel) {
    val tabState = rememberSaveableStateHolder()
    var savedVisitIds by rememberSaveable { mutableStateOf(longArrayOf()) }
    LaunchedEffect(state.scheduleVisit, state.scheduleHistory) {
        val activeIds = (state.scheduleHistory.mapNotNull { it.visit?.id } + listOfNotNull(state.scheduleVisit?.id)).toSet()
        for (id in savedVisitIds) {
            if (id !in activeIds) tabState.removeState(id)
        }
        savedVisitIds = activeIds.toLongArray()
    }
    val contentKey = state.scheduleVisit?.id ?: state.section.name
    tabState.SaveableStateProvider(contentKey) {
        val scheduleKey = state.refreshableSchedule?.key
        var selectedDay by rememberSaveable(scheduleKey) {
            mutableIntStateOf(state.scheduleVisit?.selectedDay ?: kemerovoDay())
        }
        var anchorMonday by rememberSaveable(scheduleKey) { mutableIntStateOf(mondayOf(selectedDay)) }
        val pager = key(scheduleKey) { rememberPagerState(initialPage = WEEK_CENTER_PAGE) { WEEK_PAGE_COUNT } }
        var calendarVisible by rememberSaveable(scheduleKey) { mutableStateOf(false) }
        val showCalendar = calendarVisible && scheduleKey != null
        val focus = LocalFocusManager.current
        Scaffold(
            Modifier.imePadding(),
            topBar = {
                if (showCalendar) {
                    KemsuTopBar(
                        title = "Календарь",
                        leading = { KemsuIconButton(KemsuIcon.Back, "К расписанию", { calendarVisible = false }, onHeader = true) }
                    )
                } else {
                    val openCalendar: (() -> Unit)? = if (scheduleKey != null) {
                        {
                            focus.clearFocus()
                            calendarVisible = true
                        }
                    } else null
                    ScheduleTopBar(state, model, openCalendar)
                }
            },
            bottomBar = { if (!showCalendar) ScheduleTabs(state, model) }
        ) { padding ->
            ScheduleContent(
                state, model,
                Modifier.padding(padding).consumeWindowInsets(padding)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
                selectedDay = selectedDay,
                onDaySelected = { selectedDay = it },
                pager = pager,
                anchorMonday = anchorMonday,
                calendarVisible = showCalendar,
                closeCalendar = { calendarVisible = false },
                selectCalendarDay = { day ->
                    selectedDay = day
                    val monday = mondayOf(day)
                    val page = WEEK_CENTER_PAGE + (monday - anchorMonday) / 7
                    if (page in 0 until pager.pageCount) {
                        pager.requestScrollToPage(page)
                    } else {
                        anchorMonday = monday
                        pager.requestScrollToPage(WEEK_CENTER_PAGE)
                    }
                    calendarVisible = false
                }
            )
        }
    }
    state.relatedScheduleOptions?.let { options ->
        KemsuDialog(
            onDismissRequest = model::closeRelatedScheduleOptions,
            title = { Text(if (options.choices.isEmpty()) "Связь не подтверждена" else "Выберите расписание") },
            text = {
                if (options.choices.isEmpty()) {
                    Text("В сохранённых расписаниях нет данных для надёжного перехода по этому занятию.")
                } else {
                    LazyColumn(Modifier.heightIn(max = 280.dp)) {
                        items(options.choices, key = { it.id }) { choice ->
                            TextButton({ model.chooseRelatedSchedule(choice) }) { Text(choice.name) }
                        }
                    }
                }
            },
            confirmButton = { TextButton(model::closeRelatedScheduleOptions) { Text("Закрыть") } }
        )
    }
}

@Composable
private fun ScheduleTopBar(state: ScreenState, model: ScheduleViewModel, openCalendar: (() -> Unit)?) {
    val opened = state.openedSchedule
    val owner = opened ?: state.visibleSchedule?.choice
    val title = when (opened?.kind) {
        ScheduleKind.GROUP -> "Расписание группы"
        ScheduleKind.TEACHER -> "Расписание преподавателя"
        else -> if (state.section == ScheduleSection.OWN) "Расписание" else state.section.title
    }
    val focus = LocalFocusManager.current
    val auth = state.authorization
    val notice = when (auth.phase) {
        EiosAuthPhase.CODE_REQUIRED -> "Для обновления расписания подтвердите вход в ЭИОС."
        EiosAuthPhase.PASSWORD_REQUIRED -> "Для обновления расписания введите актуальный пароль ЭИОС."
        else -> auth.problem?.message
    }
    val back: (@Composable () -> Unit)? = if (opened != null) {
        {
            KemsuIconButton(
                KemsuIcon.Back,
                if (state.scheduleHistory.isEmpty()) "К списку" else "Назад",
                onClick = {
                    focus.clearFocus()
                    model.closeSchedule()
                },
                enabled = !state.busy,
                onHeader = true
            )
        }
    } else null
    Column {
        KemsuTopBar(
            title = title, subtitle = owner?.name, leading = back,
            action = if (openCalendar != null) {
                { KemsuIconButton(KemsuIcon.Calendar, "Открыть календарь", openCalendar, onHeader = true) }
            } else null
        )
        if (notice != null && state.refreshableSchedule == null) {
            Column(
                Modifier.fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    .padding(horizontal = KemsuDimensions.ScreenInset, vertical = KemsuDimensions.SmallGap)
            ) {
                Text(notice, style = MaterialTheme.typography.bodyMedium)
                when (auth.phase) {
                    EiosAuthPhase.CODE_REQUIRED ->
                        TextButton(model::openRecoveryDialog, enabled = !state.busy) { Text("Ввести код") }
                    EiosAuthPhase.PASSWORD_REQUIRED ->
                        TextButton(model::openPasswordDialog, enabled = !state.busy) { Text("Ввести пароль") }
                    else -> Unit
                }
            }
        }
    }
}

@Composable
private fun ScheduleTabs(state: ScreenState, model: ScheduleViewModel) {
    val focus = LocalFocusManager.current
    KemsuBottomBar {
        for (section in ScheduleSection.entries) {
            val icon = when (section) {
                ScheduleSection.OWN -> KemsuIcon.Calendar
                ScheduleSection.TEACHERS -> KemsuIcon.Teachers
                ScheduleSection.GROUPS -> KemsuIcon.Groups
                ScheduleSection.PROFILE -> KemsuIcon.Profile
            }
            KemsuBottomTab(
                title = section.title,
                icon = icon,
                selected = state.section == section,
                enabled = !state.busy && !state.cacheClearing && !state.preparingSchedule,
                onClick = {
                    focus.clearFocus()
                    model.selectSection(section)
                },
                modifier = Modifier.weight(1f).fillMaxHeight()
            )
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun ScheduleContent(
    state: ScreenState,
    model: ScheduleViewModel,
    modifier: Modifier,
    selectedDay: Int,
    onDaySelected: (Int) -> Unit,
    pager: PagerState,
    anchorMonday: Int,
    calendarVisible: Boolean,
    closeCalendar: () -> Unit,
    selectCalendarDay: (Int) -> Unit
) {
    val opened = state.openedSchedule
    val directory = state.catalog.takeIf { opened == null }
    val schedule = state.visibleSchedule
    val refreshChoice = state.refreshableSchedule
    val pullState = rememberPullToRefreshState()
    val refreshing = refreshChoice?.key in state.manualRefreshes
    val initialScheduleLoading = schedule == null && !refreshing && !state.authorization.phase.waitsForUser &&
        state.message == null &&
        (state.initialPersonalLoading || opened?.key in state.openingSchedules)
    val loadedContentReveal = rememberLoadingReveal(initialScheduleLoading)
    val refreshEnabled = refreshChoice != null && state.hasSession && !state.offline && !state.busy && !state.logoutPending
    val focus = LocalFocusManager.current
    val clearFocus = { focus.clearFocus() }
    BackHandler(enabled = calendarVisible || (!state.busy && (opened != null || state.section != ScheduleSection.OWN))) {
        clearFocus()
        when {
            calendarVisible -> closeCalendar()
            opened != null -> model.closeSchedule()
            else -> model.selectSection(ScheduleSection.OWN)
        }
    }
    val listState = rememberLazyListState()

    if (calendarVisible) {
        ScheduleMonthCalendar(modifier, schedule, state.academicPeriod, selectedDay, selectCalendarDay)
        return
    }

    if (directory != null) {
        ScheduleDirectory(directory, state, model, modifier)
        return
    }

    Box(
        modifier.fillMaxSize().pullToRefresh(
            state = pullState,
            isRefreshing = refreshing,
            enabled = refreshEnabled,
            onRefresh = { refreshChoice?.let { model.refreshVisibleSchedule(it, selectedDay) } }
        )
    ) {
        LazyColumn(
            Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(
                horizontal = KemsuDimensions.ScreenInset,
                vertical = if (schedule == null && !initialScheduleLoading) 16.dp else KemsuDimensions.SectionGap
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (state.section == ScheduleSection.PROFILE) {
                item(key = "profile") { ProfileContent(state, model) }
                return@LazyColumn
            }
            if (state.busy && !initialScheduleLoading) {
                item(key = "progress") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            }
            state.message?.let { message ->
                item(key = "message") {
                    Text(message)
                }
            }

            when {
                initialScheduleLoading -> item(key = "timetable") {
                    Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
                        ScheduleWeekDays(pager, anchorMonday, WEEK_CENTER_PAGE, selectedDay, onDaySelected)
                        ScheduleAgendaSkeleton()
                        if (state.preparingSchedule) {
                            KemsuButton("Выйти", model::logout, Modifier.fillMaxWidth(), enabled = !state.busy, secondary = true)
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
                                activePeriod = state.academicPeriod,
                                selectedDay = selectedDay,
                                onDaySelected = onDaySelected,
                                pager = pager,
                                anchorMonday = anchorMonday,
                                centerPage = WEEK_CENTER_PAGE,
                                selectedSubgroup = selectedSubgroup,
                                status = { ScheduleStatus(state, model) },
                                onParticipantClick = { lesson, day, kind ->
                                    model.openLessonParticipant(schedule.choice, lesson, day, kind)
                                }
                            )
                        }
                    }
                    if (state.section == ScheduleSection.OWN && opened == null) {
                        items(state.personalSchedules.filter { it != schedule }, key = { it.choice.id }) { other ->
                            TextButton({ model.showPersonalSchedule(other) }, enabled = !state.busy) { Text(other.choice.name) }
                        }
                    }
                }
                opened != null -> item(key = "no-loaded-timetable") {
                    ScheduleStatus(state, model)
                }
                else -> item(key = "no-schedule") {
                    Text(
                        when {
                            state.offline || state.authorization.problem == EiosAuthProblem.OFFLINE ->
                                "Нет интернета. Сохранённого личного расписания нет."
                            state.accountType == null -> "ЭИОС пока не сообщила тип аккаунта."
                            else -> "Расписание пока недоступно."
                        }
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

@Composable
private fun ScheduleStatus(state: ScreenState, model: ScheduleViewModel) {
    val auth = state.authorization
    val key = state.refreshableSchedule?.key
    val refreshing = key in state.manualRefreshes
    val problem = when {
        auth.phase == EiosAuthPhase.CODE_REQUIRED ->
            "Чтобы обновить расписание, подтвердите вход в ЭИОС кодом. Можно сделать это позже."
        auth.phase == EiosAuthPhase.PASSWORD_REQUIRED ->
            "Для обновления расписания введите актуальный пароль ЭИОС. Можно сделать это позже."
        refreshing -> null
        state.offline || auth.problem == EiosAuthProblem.OFFLINE ->
            if (state.visibleSchedule == null) "Нет интернета. Сохранённого расписания нет."
            else "Нет интернета. Показаны сохранённые данные."
        auth.problem == EiosAuthProblem.SERVICE_UNAVAILABLE ->
            if (state.visibleSchedule == null) "ЭИОС временно недоступна."
            else "ЭИОС временно недоступна. Показаны сохранённые данные."
        key in state.refreshErrors ->
            if (state.visibleSchedule == null) "Не удалось загрузить расписание."
            else "Не удалось обновить расписание. Показаны последние успешно полученные данные."
        state.visibleSchedule == null -> "Расписание ещё не загружено."
        else -> null
    }
    val partialUpdate = state.partialScheduleUpdate && !refreshing
    if (problem == null && !partialUpdate) return

    KemsuCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = KemsuShape.Compact,
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = KemsuDimensions.Gap),
        verticalArrangement = Arrangement.spacedBy(KemsuDimensions.SmallGap)
    ) {
        if (problem != null) Text(problem, style = MaterialTheme.typography.bodySmall)
        if (partialUpdate) {
            Text(
                "Обновление выполнено частично. Не все расписания удалось обновить. Сохранены последние успешно полученные данные.",
                style = MaterialTheme.typography.bodySmall
            )
        }
        when (auth.phase) {
            EiosAuthPhase.CODE_REQUIRED ->
                TextButton(model::openRecoveryDialog, enabled = !state.busy) { Text("Подтвердить вход") }
            EiosAuthPhase.PASSWORD_REQUIRED ->
                TextButton(model::openPasswordDialog, enabled = !state.busy) { Text("Ввести пароль") }
            else -> Unit
        }
    }
}
