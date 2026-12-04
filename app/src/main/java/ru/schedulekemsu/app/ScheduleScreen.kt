package ru.schedulekemsu.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.statusBarsPadding
import kotlinx.coroutines.launch

private val gridLine = Color(0xFFB8B8B8)
private val weekdayLabels = listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс")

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
    Scaffold(
        Modifier.imePadding(),
        topBar = {
            val auth = state.authorization
            val notice = when (auth.phase) {
                EiosAuthPhase.CODE_REQUIRED -> "Для обновления расписания подтвердите вход в ЭИОС."
                EiosAuthPhase.PASSWORD_REQUIRED -> "Для обновления расписания введите актуальный пароль ЭИОС."
                else -> auth.problem?.message
            }
            if (notice != null) {
                Column(Modifier.statusBarsPadding().fillMaxWidth().padding(horizontal = 16.dp)) {
                    Text(notice)
                    when (auth.phase) {
                        EiosAuthPhase.CODE_REQUIRED ->
                            TextButton(model::openRecoveryDialog, enabled = !state.busy) { Text("Ввести код") }
                        EiosAuthPhase.PASSWORD_REQUIRED ->
                            TextButton(model::openPasswordDialog, enabled = !state.busy) { Text("Ввести пароль") }
                        else -> Unit
                    }
                }
            }
        },
        bottomBar = { ScheduleTabs(state, model) }
    ) { padding ->
        val contentKey = state.scheduleVisit?.id ?: state.section.name
        tabState.SaveableStateProvider(contentKey) {
            ScheduleContent(state, model, Modifier.padding(padding))
        }
    }
    state.relatedScheduleOptions?.let { options ->
        AlertDialog(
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
private fun ScheduleTabs(state: ScreenState, model: ScheduleViewModel) {
    val focus = LocalFocusManager.current
    Column(Modifier.background(Color.White).navigationBarsPadding()) {
        HorizontalDivider(color = gridLine)
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup()) {
            for (section in ScheduleSection.entries) {
                val weight = when (section) {
                    ScheduleSection.OWN -> 1.2f
                    ScheduleSection.TEACHERS -> 1.5f
                    ScheduleSection.GROUPS, ScheduleSection.PROFILE -> 1f
                }
                BottomTab(
                    section.title, state.section == section, !state.busy,
                    {
                        focus.clearFocus()
                        model.selectSection(section)
                    },
                    Modifier.weight(weight).fillMaxHeight()
                )
            }
        }
    }
}

@Composable
private fun BottomTab(title: String, selected: Boolean, enabled: Boolean, click: () -> Unit, modifier: Modifier) {
    Column(
        modifier.heightIn(min = 54.dp).selectable(selected, enabled = enabled, role = Role.Tab, onClick = click)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Spacer(Modifier.width(72.dp).height(2.dp).background(if (selected) Color.Black else Color.Transparent))
        Spacer(Modifier.height(5.dp))
        Text(
            title, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
        )
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun ScheduleContent(state: ScreenState, model: ScheduleViewModel, modifier: Modifier) {
    val opened = state.openedSchedule
    val directory = state.catalog.takeIf { opened == null }
    val groups = directory == Catalog.GROUPS
    val schedule = state.visibleSchedule
    val refreshChoice = state.refreshableSchedule
    var selectedDay by rememberSaveable(refreshChoice?.key) {
        mutableIntStateOf(state.scheduleVisit?.selectedDay ?: kemerovoDay())
    }
    val pullState = rememberPullToRefreshState()
    val refreshing = refreshChoice?.key in state.manualRefreshes
    val refreshEnabled = refreshChoice != null && state.hasSession && !state.busy && !state.logoutPending
    var browsedSubgroup by rememberSaveable(state.scheduleVisit?.id) { mutableStateOf<Int?>(null) }
    val focus = LocalFocusManager.current
    val clearFocus = { focus.clearFocus() }
    BackHandler(enabled = !state.busy && (opened != null || state.section != ScheduleSection.OWN)) {
        clearFocus()
        if (opened != null) model.closeSchedule() else model.selectSection(ScheduleSection.OWN)
    }
    val visibleFavorites = remember(state.favorites, state.pendingFavorites) { state.visibleFavorites }
    val favorites = remember(visibleFavorites) { visibleFavorites.map(Choice::key).toSet() }
    val entries = remember(state.directory, visibleFavorites, directory) {
        (state.directory + visibleFavorites.filter { it.kind == directory?.kind }.map { ScheduleDirectoryEntry(it) })
            .distinctBy { it.choice.key }
    }
    var favoritesOnly by rememberSaveable(directory?.name) { mutableStateOf(false) }
    var faculty by rememberSaveable(directory?.name) { mutableStateOf<String?>(null) }
    var course by rememberSaveable(directory?.name) { mutableStateOf<Int?>(null) }
    var program by rememberSaveable(directory?.name) { mutableStateOf<String?>(null) }
    var studyForm by rememberSaveable(directory?.name) { mutableStateOf<String?>(null) }
    var department by rememberSaveable(directory?.name) { mutableStateOf<String?>(null) }
    val matches = remember(entries, state.search, favorites, favoritesOnly, faculty, course, program, studyForm, department) {
        entries.filter { entry ->
            entry.choice.matchesNameQuery(state.search) && (!favoritesOnly || entry.choice.key in favorites) &&
                (faculty == null || entry.faculty == faculty) && (course == null || entry.course == course) &&
                (program == null || entry.program == program) &&
                (studyForm == null || entry.studyForm == studyForm) && (department == null || entry.department == department)
        }.sortedByDescending { it.choice.key in favorites }
    }
    val listState = rememberLazyListState()
    var lastSearch by rememberSaveable { mutableStateOf(state.search) }
    LaunchedEffect(directory, state.search) {
        if (directory != null && lastSearch != state.search) {
            listState.scrollToItem(0)
            lastSearch = state.search
        }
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
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item(key = "heading") {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val title = when (opened?.kind) {
                        ScheduleKind.GROUP -> "Расписание группы"
                        ScheduleKind.TEACHER -> "Расписание преподавателя"
                        else -> state.section.title
                    }
                    ScreenTitle(title, Modifier.weight(1f))
                    if (state.section != ScheduleSection.PROFILE) {
                        TextButton(model::logout) { Text("Выйти") }
                    }
                }
            }

            if (state.section == ScheduleSection.PROFILE) {
                item(key = "logout") {
                    TextButton(model::logout) { Text("Выйти из аккаунта") }
                }
                return@LazyColumn
            }
            if (opened != null) {
                item(key = "back-to-directory") {
                    TextButton(model::closeSchedule, enabled = !state.busy) {
                        Text(if (state.scheduleHistory.isEmpty()) "К списку" else "Назад")
                    }
                }
            }
            if (directory != null) {
                item(key = "directory-search") { DirectorySearch(state, model, clearFocus) }
                item(key = "directory-filters") {
                    Column {
                        TextButton({ favoritesOnly = !favoritesOnly }) {
                            Text(if (favoritesOnly) "Показать все" else "Только избранное")
                        }
                        DirectoryFilter("Институт", faculty, entries.mapNotNull { it.faculty }) { faculty = it }
                        if (groups) {
                            DirectoryFilter("Курс", course, entries.mapNotNull { it.course }) { course = it }
                            DirectoryFilter("Направление подготовки", program, entries.mapNotNull { it.program }) { program = it }
                            DirectoryFilter("Форма обучения", studyForm, entries.mapNotNull { it.studyForm }) { studyForm = it }
                        } else {
                            DirectoryFilter("Кафедра", department, entries.mapNotNull { it.department }) { department = it }
                        }
                        if (favoritesOnly || faculty != null || department != null ||
                            course != null || program != null || studyForm != null
                        ) {
                            TextButton({
                                favoritesOnly = false
                                faculty = null
                                department = null
                                course = null
                                program = null
                                studyForm = null
                            }) { Text("Сбросить фильтры") }
                        }
                    }
                }
            }
            if (state.busy) {
                item(key = "progress") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            }
            state.message?.let { message ->
                item(key = "message") {
                    Text(message)
                }
            }

            val owner = opened ?: schedule?.choice
            if (owner != null) {
                item(key = "schedule-owner") {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(owner.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        if (owner.kind == ScheduleKind.GROUP || owner.kind == ScheduleKind.TEACHER) {
                            FavoriteButton(owner, favorites, state.pendingFavorites.keys, model::setFavorite)
                        }
                    }
                }
            }

            when {
                directory != null -> {
                    if (matches.isEmpty() && !state.busy) {
                        item(key = "empty-directory") {
                            Text(if (entries.isEmpty()) "Справочник ещё не загружен." else "По заданным условиям ничего не найдено.")
                        }
                    }
                    items(matches, key = { it.choice.id }) { entry ->
                        val choice = entry.choice
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).clickable(enabled = !state.busy) {
                                clearFocus()
                                model.choose(choice)
                            }.padding(vertical = 10.dp)) {
                                Text(choice.name)
                                val details = listOfNotNull(
                                    entry.faculty, entry.course?.let { "$it курс" }, entry.program, entry.studyForm, entry.department
                                )
                                if (details.isNotEmpty()) Text(details.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                            }
                            FavoriteButton(choice, favorites, state.pendingFavorites.keys, model::setFavorite)
                        }
                        HorizontalDivider(color = gridLine)
                    }
                }
                schedule != null -> {
                    item(key = "table") {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (schedule.choice.key in state.refreshErrors && !refreshing)
                                Text("Не удалось обновить расписание. Показаны сохранённые данные.")
                            val personalGroupId = state.personalStudentTimetable?.choice?.id
                            val browsingGroup = opened?.kind == ScheduleKind.GROUP
                            val selectedSubgroup = if (browsingGroup) browsedSubgroup
                                else personalGroupId?.let(state::displayedSubgroup)
                            val selectSubgroup: ((Int?) -> Unit)? = when {
                                browsingGroup -> { id -> browsedSubgroup = id }
                                personalGroupId != null -> { id -> model.showSubgroup(personalGroupId, id) }
                                else -> null
                            }
                            ScheduleCalendar(
                                schedule, state.academicPeriod, selectedDay, { selectedDay = it },
                                selectedSubgroup, selectSubgroup, state.observedWeeks
                            ) { lesson, day, kind ->
                                model.openLessonParticipant(schedule.choice, lesson, day, kind)
                            }
                        }
                    }
                    if (state.section == ScheduleSection.OWN && opened == null) {
                        items(state.personalSchedules.filter { it != schedule }, key = { it.choice.id }) { other ->
                            TextButton({ model.showPersonalSchedule(other) }, enabled = !state.busy) { Text(other.choice.name) }
                        }
                    }
                }
                opened != null -> item(key = "no-loaded-timetable") {
                    Text(if (opened.key in state.refreshErrors) "Не удалось загрузить расписание."
                        else "Расписание ещё не загружено.")
                }
                else -> item(key = "no-schedule") {
                    Text(
                        if (state.accountType == null) "ЭИОС пока не сообщила тип аккаунта."
                        else "Расписание пока недоступно."
                    )
                }
            }
        }
        if (refreshEnabled || refreshing) {
            PullToRefreshDefaults.Indicator(
                state = pullState,
                isRefreshing = refreshing,
                modifier = Modifier.align(Alignment.TopCenter),
                containerColor = Color.White,
                color = Color.Black
            )
        }
    }
}

@Composable
private fun FavoriteButton(
    choice: Choice,
    favorites: Set<Pair<ScheduleKind, Int>>,
    pending: Set<Pair<ScheduleKind, Int>>,
    onChange: (Choice, Boolean) -> Unit
) {
    val favorite = choice.key in favorites
    IconToggleButton(
        checked = favorite,
        onCheckedChange = { onChange(choice, it) },
        enabled = choice.key !in pending,
        modifier = Modifier.semantics {
            contentDescription = if (favorite) "Убрать из избранного" else "Добавить в избранное"
        }
    ) { Text(if (favorite) "★" else "☆") }
}

@Composable
private fun DirectorySearch(state: ScreenState, model: ScheduleViewModel, clearFocus: () -> Unit) {
    val query = state.search
    OutlinedTextField(
        query,
        model::search,
        Modifier.fillMaxWidth(),
        label = { Text(if (state.catalog == Catalog.GROUPS) "Поиск по названию группы" else "Поиск по ФИО") },
        leadingIcon = {
            Canvas(Modifier.size(22.dp)) {
                val stroke = 1.8.dp.toPx()
                drawCircle(Color.Black, radius = size.width * 0.29f, center = center * 0.82f, style = Stroke(stroke))
                drawLine(Color.Black, center * 1.22f, Offset(size.width * 0.91f, size.height * 0.91f), stroke)
            }
        },
        trailingIcon = if (query.isEmpty()) null else {
            {
                IconButton({ model.search("") }, modifier = Modifier.semantics { contentDescription = "Очистить поиск" }) {
                    Text("×", style = MaterialTheme.typography.titleLarge)
                }
            }
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Search,
            hintLocales = LocaleList("ru-RU")
        ),
        keyboardActions = KeyboardActions(onSearch = { clearFocus() })
    )
}

@Composable
private fun <T : Comparable<T>> DirectoryFilter(label: String, selected: T?, values: List<T>, select: (T?) -> Unit) {
    if (values.isEmpty() && selected == null) return
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton({ expanded = true }) { Text(if (selected == null) label else "$label: $selected") }
        DropdownMenu(expanded, { expanded = false }) {
            DropdownMenuItem(text = { Text("Все") }, onClick = {
                select(null)
                expanded = false
            })
            for (value in values.distinct().sorted()) {
                DropdownMenuItem(text = { Text(value.toString()) }, onClick = {
                    select(value)
                    expanded = false
                })
            }
        }
    }
}

@Composable
private fun ScheduleCalendar(
    schedule: TimeTable, activePeriod: AcademicPeriod?, selectedDay: Int, onDaySelected: (Int) -> Unit,
    selectedSubgroup: Int?, onSubgroupSelected: ((Int?) -> Unit)?,
    observedWeeks: Map<Int, ObservedAcademicWeek>,
    onParticipantClick: (Lesson, Int, ScheduleKind) -> Unit
) {
    val startDay = remember { selectedDay }
    var anchorMonday by rememberSaveable { mutableIntStateOf(mondayOf(startDay)) }
    val centerPage = 26
    val pager = rememberPagerState(initialPage = centerPage) { centerPage * 2 + 1 }
    val scope = rememberCoroutineScope()
    val observations = remember(schedule, observedWeeks) { schedule.observedWeeks() + observedWeeks }
    val panelMonday = anchorMonday + (pager.currentPage - centerPage) * 7
    val confirmedWeek = confirmedWeekForPanel(panelMonday, selectedDay, activePeriod, observations)
    val timetable = schedule.tableOn(selectedDay, activePeriod)
    val dayData = remember(timetable, selectedDay) { timetable?.dayInPeriod(selectedDay) }
    val receivedAtLabel = remember(dayData) { dayData?.snapshot?.formatReceivedAt() }
    val subgroupNames = if (schedule.choice.kind == ScheduleKind.GROUP) {
        (timetable ?: schedule).subgroupNamesById
    } else emptyMap()
    if (onSubgroupSelected != null && (subgroupNames.isNotEmpty() || selectedSubgroup != null)) {
        SubgroupFilter(schedule.choice.id, selectedSubgroup, subgroupNames, onSubgroupSelected)
    }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            formatScheduleDay(panelMonday, "LLLL yyyy").replaceFirstChar { it.uppercase() },
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelLarge
        )
        TextButton(onClick = {
            val today = kemerovoDay()
            val todayMonday = mondayOf(today)
            val todayPage = centerPage + (todayMonday - anchorMonday) / 7
            onDaySelected(today)
            scope.launch {
                if (todayPage in 0 until pager.pageCount) {
                    pager.scrollToPage(todayPage)
                } else {
                    anchorMonday = todayMonday
                    pager.scrollToPage(centerPage)
                }
            }
        }) { Text("Сегодня") }
    }
    val parityLabel = when (confirmedWeek?.parity) {
        Week.EVEN -> "Чётная"
        Week.ODD -> "Нечётная"
        else -> null
    }
    val weekLabel = listOfNotNull(confirmedWeek?.number?.let { "Учебная неделя $it" }, parityLabel)
    if (weekLabel.isNotEmpty()) {
        Text(weekLabel.joinToString(" · "), style = MaterialTheme.typography.labelLarge)
    }
    HorizontalPager(
        state = pager,
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(end = 9.dp),
        pageSpacing = 6.dp
    ) { page ->
        Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val monday = anchorMonday + (page - centerPage) * 7
            weekdayLabels.forEachIndexed { index, label ->
                val day = monday + index
                DaySquare(day, label, day == selectedDay, Modifier.weight(1f)) { onDaySelected(day) }
            }
        }
    }
    if (receivedAtLabel != null) {
        val shape = RoundedCornerShape(4.dp)
        Text(
            "Актуально на $receivedAtLabel",
            modifier = Modifier.border(1.dp, gridLine, shape).padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall
        )
    }
    Text(
        formatScheduleDay(selectedDay, "EEEE, d MMMM yyyy").replaceFirstChar { it.uppercase() },
        style = MaterialTheme.typography.labelLarge
    )
    val lessons = dayData?.lessons
    val visibleLessons = if (selectedSubgroup == null) lessons else lessons?.filter {
        it.audience.includesSubgroup(selectedSubgroup) != false
    }
    when {
        visibleLessons == null -> Text("На выбранную неделю расписание не загружено.")
        lessons.isNullOrEmpty() -> Text("Пар нет.")
        visibleLessons.isEmpty() -> Text("Для выбранной подгруппы пар нет.")
        else -> LessonTable(
            visibleLessons, schedule.week == null && schedule.snapshot.referenceWeek == null,
            schedule.choice.kind, subgroupNames
        ) { lesson, kind ->
            onParticipantClick(lesson, selectedDay, kind)
        }
    }
}

private fun subgroupLabel(id: Int, name: String?): String =
    name?.takeIf(String::isNotBlank) ?: "Подгруппа (ID $id)"

@Composable
private fun SubgroupFilter(groupId: Int, selected: Int?, names: Map<Int, String?>, select: (Int?) -> Unit) {
    var expanded by remember(groupId) { mutableStateOf(false) }
    val all = "Все подгруппы"
    Box {
        TextButton({ expanded = true }) {
            Text(selected?.let { subgroupLabel(it, names[it]) } ?: all)
        }
        DropdownMenu(expanded, { expanded = false }) {
            DropdownMenuItem(text = { Text(all) }, onClick = {
                expanded = false
                select(null)
            })
            for ((id, name) in names.toSortedMap()) {
                DropdownMenuItem(text = { Text(subgroupLabel(id, name)) }, onClick = {
                    expanded = false
                    select(id)
                })
            }
        }
    }
}

@Composable
private fun DaySquare(day: Int, label: String, selected: Boolean, modifier: Modifier, click: () -> Unit) {
    val shape = RoundedCornerShape(4.dp)
    val color = if (selected) Color.White else Color.Black
    Column(
        modifier.aspectRatio(1f).clip(shape).background(if (selected) Color.Black else Color.White)
            .border(1.dp, if (selected) Color.Black else gridLine, shape)
            .selectable(selected, role = Role.Button, onClick = click)
            .semantics { contentDescription = formatScheduleDay(day, "EEEE, d MMMM") },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(label, color = color, style = MaterialTheme.typography.labelMedium)
        Text(formatScheduleDay(day, "d"), color = color, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun LessonTable(
    lessons: List<Lesson>, showParity: Boolean, ownerKind: ScheduleKind?, subgroupNames: Map<Int, String?>,
    onParticipantClick: (Lesson, ScheduleKind) -> Unit
) {
    Column(Modifier.fillMaxWidth().border(1.dp, gridLine)) {
        TableRow("Время", "Пара", "Ауд.", header = true)
        lessons.forEach { lesson ->
            HorizontalDivider(color = gridLine)
            val parity = if (!showParity) null else when (lesson.week) {
                Week.EVEN -> "Чётная неделя"
                Week.ODD -> "Нечётная неделя"
                Week.BOTH -> null
            }
            val participants = listOfNotNull(
                lesson.teacherName?.let { ScheduleKind.TEACHER to it },
                lesson.groupName?.let { ScheduleKind.GROUP to it }
            )
            val metadata = if (participants.isEmpty()) listOfNotNull(lesson.details.takeIf(String::isNotBlank))
                else listOfNotNull(lesson.lessonType, lesson.periodType)
            val audienceLabel = when (ownerKind) {
                ScheduleKind.GROUP, ScheduleKind.TEACHER -> when (val audience = lesson.audience) {
                    LessonAudience.Unknown -> "Состав не указан".takeIf { subgroupNames.isNotEmpty() }
                    LessonAudience.WholeGroup -> "Вся группа".takeIf { ownerKind == ScheduleKind.GROUP }
                    is LessonAudience.Subgroups -> audience.namesById.entries.sortedBy { it.key }
                        .joinToString(", ") { (id, name) -> subgroupLabel(id, name ?: subgroupNames[id]) }
                }
                else -> null
            }
            val details = (metadata + listOfNotNull(parity)).joinToString(" · ")
            TableRow(
                lesson.time, lesson.subject, lesson.room ?: "—", details,
                participants = participants, ownerKind = ownerKind, audienceLabel = audienceLabel
            ) { kind -> onParticipantClick(lesson, kind) }
        }
    }
}

@Composable
private fun TableRow(
    time: String, subject: String, room: String, details: String = "", header: Boolean = false,
    participants: List<Pair<ScheduleKind, String>> = emptyList(), ownerKind: ScheduleKind? = null,
    audienceLabel: String? = null,
    onParticipantClick: (ScheduleKind) -> Unit = {}
) {
    val style = if (header) MaterialTheme.typography.labelLarge else MaterialTheme.typography.bodyMedium
    val weight = if (header) FontWeight.Bold else FontWeight.Normal
    Row(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(time, Modifier.weight(1.05f).padding(horizontal = 8.dp, vertical = 10.dp), style = style, fontWeight = weight)
        Box(Modifier.fillMaxHeight().width(1.dp).background(gridLine))
        Column(Modifier.weight(2.65f).padding(horizontal = 8.dp, vertical = 10.dp)) {
            Text(subject, style = style, fontWeight = weight)
            if (details.isNotBlank()) {
                Text(details, style = MaterialTheme.typography.bodySmall)
            }
            for ((kind, name) in participants) {
                if (kind == ownerKind) {
                    Text(name, style = MaterialTheme.typography.bodySmall)
                } else {
                    Text(
                        name,
                        Modifier.clickable(role = Role.Button) { onParticipantClick(kind) }.padding(vertical = 4.dp),
                        style = MaterialTheme.typography.bodySmall,
                        textDecoration = TextDecoration.Underline
                    )
                }
            }
            if (audienceLabel != null) {
                Text(
                    audienceLabel,
                    Modifier.padding(top = 4.dp)
                        .border(1.dp, gridLine, RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium
                )
            }
        }
        Box(Modifier.fillMaxHeight().width(1.dp).background(gridLine))
        Text(room, Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 10.dp), style = style, fontWeight = weight)
    }
}
