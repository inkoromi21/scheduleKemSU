package ru.schedulekemsu.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.dp

@Composable
internal fun ScheduleDirectory(catalog: Catalog, state: ScreenState, model: ScheduleViewModel, modifier: Modifier) {
    val groups = catalog == Catalog.GROUPS
    val focus = LocalFocusManager.current
    val entries = remember(state.directory) { state.directory.distinctBy { it.choice.key } }
    var filtersExpanded by rememberSaveable { mutableStateOf(false) }
    var faculty by rememberSaveable { mutableStateOf<String?>(null) }
    var course by rememberSaveable { mutableStateOf<Int?>(null) }
    var program by rememberSaveable { mutableStateOf<String?>(null) }
    var studyForm by rememberSaveable { mutableStateOf<String?>(null) }
    var department by rememberSaveable { mutableStateOf<String?>(null) }
    val hasFilters = faculty != null || course != null || program != null || studyForm != null || department != null
    val matches = remember(entries, state.search, faculty, course, program, studyForm, department) {
        entries.filter { entry ->
            entry.choice.matchesNameQuery(state.search) &&
                (faculty == null || entry.faculty == faculty) && (course == null || entry.course == course) &&
                (program == null || entry.program == program) &&
                (studyForm == null || entry.studyForm == studyForm) && (department == null || entry.department == department)
        }
    }
    val listState = rememberLazyListState()
    var lastSearch by rememberSaveable { mutableStateOf(state.search) }
    LaunchedEffect(state.search) {
        if (lastSearch != state.search) {
            listState.scrollToItem(0)
            lastSearch = state.search
        }
    }

    val faculties = remember(entries) { entries.mapNotNull { it.faculty }.distinct().sorted() }
    val otherFilterValuesAvailable = remember(entries, groups) {
        if (groups) entries.any { it.course != null || it.program != null || it.studyForm != null }
        else entries.any { it.department != null }
    }
    val showFilters = otherFilterValuesAvailable || hasFilters
    val message = state.message
    val offline = state.offline || state.authorization.problem == EiosAuthProblem.OFFLINE
    val showOfflineSummary = offline && state.authorization.problem != EiosAuthProblem.OFFLINE && entries.isNotEmpty()
    val catalogLoading = state.directoryLoading == catalog && !state.authorization.phase.waitsForUser
    val awaitingDirectory = catalogLoading && state.directory.isEmpty()
    val awaitingInstitutes = awaitingDirectory && faculty == null && faculties.isEmpty()
    val showEmpty = !state.busy && !awaitingDirectory && matches.isEmpty()
    val emptyCatalog = showEmpty && entries.isEmpty()
    val reveal = rememberLoadingReveal(awaitingDirectory)
    KemsuShimmer(active = awaitingDirectory) {
        LazyColumn(
            modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(horizontal = KemsuDimensions.ScreenInset, vertical = KemsuDimensions.SectionGap),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "directory-search") {
                DirectorySearch(state.search, groups, model::search) { focus.clearFocus() }
            }
            if (faculties.isNotEmpty() || faculty != null || awaitingDirectory) {
                item(key = "directory-institutes") {
                    if (awaitingInstitutes) {
                        KemsuCard(
                            Modifier.fillMaxWidth().heightIn(min = KemsuDimensions.TouchTarget),
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = KemsuShape.Field,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 7.dp),
                            verticalArrangement = Arrangement.Center
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(Modifier.weight(1f)) { LoadingHint("Загружаем список институтов…") }
                                KemsuSkeleton(Modifier.size(16.dp))
                            }
                        }
                    } else {
                        DirectoryFilter("Институт", faculty, faculties) { faculty = it }
                    }
                }
            }
            if (showFilters) {
                item(key = "directory-controls") {
                    DirectoryToggle(
                        label = "Фильтры", checked = filtersExpanded, icon = KemsuIcon.Filter,
                        onCheckedChange = {
                            focus.clearFocus()
                            filtersExpanded = it
                        },
                        modifier = Modifier.fillMaxWidth(),
                        emphasized = hasFilters
                    )
                }
            }
            if (filtersExpanded && showFilters) {
                item(key = "directory-filters") {
                    val options = remember(entries) {
                        DirectoryOptions(
                            entries.mapNotNull { it.course }.distinct().sorted(),
                            entries.mapNotNull { it.program }.distinct().sorted(),
                            entries.mapNotNull { it.studyForm }.distinct().sorted(),
                            entries.mapNotNull { it.department }.distinct().sorted()
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap)) {
                        if (groups) {
                            DirectoryFilter("Курс", course, options.courses) { course = it }
                            DirectoryFilter("Направление подготовки", program, options.programs) { program = it }
                            DirectoryFilter("Форма обучения", studyForm, options.studyForms) { studyForm = it }
                        } else {
                            DirectoryFilter("Кафедра", department, options.departments) { department = it }
                        }
                        if (hasFilters) {
                            TextButton(onClick = {
                                faculty = null
                                course = null
                                program = null
                                studyForm = null
                                department = null
                            }) { Text("Сбросить фильтры") }
                        }
                    }
                }
            }
            if (state.busy && !catalogLoading) {
                item(key = "directory-progress") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            }
            if (message != null && !emptyCatalog) {
                item(key = "directory-message") {
                    DirectoryStatus(message)
                }
            }
            if (showOfflineSummary && message == null) {
                item(key = "directory-offline") { DirectoryStatus("Нет интернета. Поиск доступен по сохранённым записям.") }
            }
            if (showEmpty) {
                item(key = "directory-empty") {
                    when {
                        entries.isEmpty() -> DirectoryStatus(
                            if (offline) "Справочник недоступен без интернета" else "Справочник ещё не загружен",
                            message ?: if (offline) "На устройстве пока нет сохранённых записей." else null
                        )
                        else -> DirectoryStatus("Ничего не найдено", "Измените запрос или сбросьте фильтры.")
                    }
                }
            }
            if (awaitingDirectory) {
                item(key = "directory-results-heading") { LoadingHint("Загружаем справочник…") }
                items(4, key = { "directory-placeholder-$it" }) { DirectoryEntrySkeleton() }
            } else {
                items(matches, key = { it.choice.id }) { entry ->
                    DirectoryEntry(entry, state, model, modifier = reveal) { focus.clearFocus() }
                }
            }
        }
    }
}

private data class DirectoryOptions(
    val courses: List<Int>,
    val programs: List<String>,
    val studyForms: List<String>,
    val departments: List<String>
)

@Composable
private fun DirectorySearch(query: String, groups: Boolean, search: (String) -> Unit, clearFocus: () -> Unit) {
    val searchIconColor = MaterialTheme.colorScheme.onSurfaceVariant
    KemsuTextField(
        query,
        search,
        Modifier.fillMaxWidth(),
        label = { Text(if (groups) "Поиск по названию группы" else "Поиск по ФИО") },
        leadingIcon = { KemsuLineIcon(KemsuIcon.Search, tint = searchIconColor) },
        trailingIcon = if (query.isEmpty()) null else {
            { KemsuIconButton(KemsuIcon.Close, "Очистить поиск", { search("") }) }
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
private fun DirectoryToggle(
    label: String,
    checked: Boolean,
    icon: KemsuIcon,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    emphasized: Boolean = checked
) {
    val palette = MaterialTheme.colorScheme
    val highlighted = checked || emphasized
    Surface(
        modifier = modifier,
        shape = KemsuShape.Field,
        color = if (highlighted) palette.primaryContainer else palette.surfaceContainerLow,
        contentColor = if (highlighted) palette.onPrimaryContainer else palette.onSurface,
        border = BorderStroke(KemsuDimensions.Border, if (highlighted) palette.primaryContainer else palette.outlineVariant)
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = KemsuDimensions.TouchTarget)
                .toggleable(checked, role = Role.Checkbox, onValueChange = onCheckedChange)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap),
            verticalAlignment = Alignment.CenterVertically
        ) {
            KemsuLineIcon(icon, Modifier.size(16.dp))
            Text(label, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun <T : Comparable<T>> DirectoryFilter(label: String, value: T?, values: List<T>, select: (T?) -> Unit) {
    if (values.isEmpty() && value == null) return
    KemsuChoiceMenu(
        label = label,
        value = value,
        options = listOf<T?>(null) + values,
        optionLabel = { it?.toString() ?: "Все" },
        valueLabel = value?.toString(),
        onSelect = select
    )
}

@Composable
private fun DirectoryStatus(title: String, detail: String? = null) {
    KemsuCard(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = KemsuShape.Compact,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        detail?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium) }
    }
}

@Composable
private fun DirectoryEntry(
    entry: ScheduleDirectoryEntry,
    state: ScreenState,
    model: ScheduleViewModel,
    modifier: Modifier = Modifier,
    clearFocus: () -> Unit
) {
    val palette = MaterialTheme.colorScheme
    val choice = entry.choice
    val details = listOfNotNull(
        entry.faculty, entry.course?.let { "$it курс" }, entry.program, entry.studyForm, entry.department
    )
    KemsuCard(modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = KemsuDimensions.TouchTarget)
                .clickable(enabled = !state.busy, role = Role.Button, onClickLabel = "Открыть расписание") {
                    clearFocus()
                    model.choose(choice)
                }
                .padding(horizontal = KemsuDimensions.CardInset, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(choice.name, style = KemsuText.LessonTitle)
                if (details.isNotEmpty()) {
                    Text(details.joinToString(" · "), style = KemsuText.Meta, color = palette.onSurfaceVariant)
                }
            }
            KemsuLineIcon(KemsuIcon.Next, Modifier.size(16.dp), tint = palette.primary)
        }
    }
}
