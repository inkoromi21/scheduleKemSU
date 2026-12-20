package ru.schedulekemsu.app.ui.schedule

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosAuthProblem
import ru.schedulekemsu.app.ScheduleDirectoryEntry
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleViewModel
import ru.schedulekemsu.app.ui.state.SearchUiState
import ru.schedulekemsu.app.matchesNameQuery
import ru.schedulekemsu.app.withSpacedInitials
import ru.schedulekemsu.app.ui.design.DirectoryEntrySkeleton
import ru.schedulekemsu.app.ui.design.KemsuCard
import ru.schedulekemsu.app.ui.design.KemsuDimensions
import ru.schedulekemsu.app.ui.design.KemsuIcon
import ru.schedulekemsu.app.ui.design.KemsuIconButton
import ru.schedulekemsu.app.ui.design.KemsuLineIcon
import ru.schedulekemsu.app.ui.design.KemsuShape
import ru.schedulekemsu.app.ui.design.KemsuShimmer
import ru.schedulekemsu.app.ui.design.KemsuText
import ru.schedulekemsu.app.ui.design.KemsuTextField

internal enum class ScheduleSearchCategory(val title: String, val catalog: Catalog) {
    ALL("Все", Catalog.TEACHERS),
    TEACHERS("Преподаватели", Catalog.TEACHERS),
    GROUPS("Группы", Catalog.GROUPS)
}

private val searchCategories = listOf(ScheduleSearchCategory.TEACHERS, ScheduleSearchCategory.GROUPS)

internal data class DirectoryMatches(
    val catalog: Catalog,
    val institutes: Map<String, List<ScheduleDirectoryEntry>>,
    val flat: List<ScheduleDirectoryEntry> = emptyList()
)

internal fun directoryMatches(
    directories: Map<Catalog, List<ScheduleDirectoryEntry>>,
    category: ScheduleSearchCategory,
    query: String
): List<DirectoryMatches> {
    return listOf(category.catalog).mapNotNull { catalog ->
        val entries = directories[catalog].orEmpty().filter { query.isBlank() || it.choice.matchesNameQuery(query) }
        if (entries.isEmpty()) return@mapNotNull null
        if (catalog == Catalog.TEACHERS) {
            DirectoryMatches(catalog, emptyMap(), flat = entries)
        } else {
            val institutes = entries.groupBy { it.faculty?.trim()?.takeIf(String::isNotEmpty) }
            val named = institutes.entries.filter { it.key != null }.sortedBy { it.key }
                .associate { checkNotNull(it.key) to it.value }
            val unspecified = institutes[null]
            DirectoryMatches(catalog, if (unspecified == null) named else named + ("Институт не указан" to unspecified))
        }
    }
}

internal class DirectoryState(
    val expanded: MutableState<ArrayList<String>>,
    val collapsedMatches: MutableState<ArrayList<String>>,
    val listState: LazyListState
)

@Composable
internal fun rememberDirectoryState(query: String, category: ScheduleSearchCategory): DirectoryState {
    val expanded = rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    val collapsed = rememberSaveable(query, category) { mutableStateOf(arrayListOf<String>()) }
    val list = rememberLazyListState()
    return remember(query, category, expanded, collapsed, list) {
        DirectoryState(expanded, collapsed, list)
    }
}

@Composable
internal fun ScheduleDirectory(
    state: SearchUiState,
    model: ScheduleViewModel,
    modifier: Modifier,
    directory: DirectoryState,
    onChoose: (Choice) -> Unit
) {
    val query = state.query
    val category = state.category
    var expanded by directory.expanded
    var collapsedMatches by directory.collapsedMatches
    val searching = query.isNotBlank()
    val focus = LocalFocusManager.current
    val listState = directory.listState
    val directories = state.directories
    var results by remember(directories, category, query) { mutableStateOf<List<DirectoryMatches>?>(null) }
    LaunchedEffect(directories, category, query) {
        results = withContext(Dispatchers.Default) { directoryMatches(directories, category, query) }
    }

    val offline = state.offline || state.authorization.problem == EiosAuthProblem.OFFLINE
    val hasEntries = !directories[category.catalog].isNullOrEmpty()
    val pending = category.catalog in state.directoryLoading && !hasEntries
    val failed = category.catalog in state.directoryErrors
    val needsAuth = state.authorization.phase.waitsForUser
    val showSkeleton = pending && !offline && !needsAuth
    val choose: (Choice) -> Unit = {
        focus.clearFocus()
        onChoose(it)
    }

    Column(modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = KemsuDimensions.ScreenInset, vertical = KemsuDimensions.SectionGap),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DirectorySearch(query, category, { newQuery ->
                if (query != newQuery) {
                    listState.requestScrollToItem(0)
                    model.updateScheduleSearchQuery(newQuery)
                }
            }) { focus.clearFocus() }
            Row(
                Modifier.fillMaxWidth().selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap)
            ) {
                for (option in searchCategories) {
                    val selected = option == category
                    val palette = MaterialTheme.colorScheme
                    Surface(
                        Modifier.weight(1f),
                        shape = KemsuShape.Compact,
                        color = if (selected) palette.secondaryContainer else palette.surfaceContainerLow,
                        contentColor = if (selected) palette.onSecondaryContainer else palette.onSurface
                    ) {
                        Text(
                            option.title,
                            Modifier.selectable(selected, role = Role.Tab, onClick = {
                                focus.clearFocus()
                                if (category != option) {
                                    listState.requestScrollToItem(0)
                                    model.updateScheduleSearchCategory(option)
                                }
                            }).padding(horizontal = 4.dp, vertical = 10.dp),
                            style = MaterialTheme.typography.labelMedium,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }

        // Wait for the saved query's matches before measuring the restored list position.
        if (results == null && hasEntries) return@Column
        KemsuShimmer(active = showSkeleton) {
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f),
                state = listState,
                contentPadding = PaddingValues(
                    start = KemsuDimensions.ScreenInset, end = KemsuDimensions.ScreenInset,
                    bottom = KemsuDimensions.SectionGap
                ),
                verticalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap)
            ) {
                if (offline) {
                    item(key = "offline") {
                        DirectoryStatus(
                            if (hasEntries) "Нет сети · сохранённые данные" else "Справочник недоступен без сети",
                            if (hasEntries) null else "На устройстве пока нет сохранённых записей."
                        )
                    }
                }

                for (section in results.orEmpty()) {
                    items(section.flat, key = { "teacher:" + it.choice.id }) { entry ->
                        DirectoryEntry(entry, query, showInstitute = true, onChoose = choose)
                    }
                    for ((institute, entries) in section.institutes) {
                        val key = section.catalog.name + ":" + institute
                        val open = if (searching) key !in collapsedMatches else key in expanded
                        item(key = key) {
                            InstituteHeader(institute, open) {
                                if (searching) {
                                    collapsedMatches = ArrayList(
                                        if (open) collapsedMatches + key else collapsedMatches - key
                                    )
                                } else {
                                    expanded = ArrayList(if (open) expanded - key else expanded + key)
                                }
                            }
                        }
                        if (open) {
                            items(entries, key = { section.catalog.name + ":entry:" + it.choice.id }) { entry ->
                                DirectoryEntry(entry, query, showInstitute = false, onChoose = choose)
                            }
                        }
                    }
                }

                if (showSkeleton) {
                    items(4, key = { "loading-" + it }) { DirectoryEntrySkeleton() }
                } else if (needsAuth && !hasEntries && !offline) {
                    item(key = "authorization") {
                        DirectoryStatus("Обновите расписание, чтобы восстановить вход в ЭИОС.")
                    }
                } else if (failed && !offline) {
                    item(key = "error") {
                        DirectoryStatus(if (hasEntries) "Справочник обновлён не полностью" else "Не удалось загрузить справочник")
                        TextButton(onClick = { model.retryDirectories(category) }) { Text("Повторить") }
                    }
                } else if (results?.isEmpty() == true && (!offline || hasEntries)) {
                    item(key = "empty") {
                        DirectoryStatus(
                            if (searching) "Ничего не найдено" else "Справочник пока пуст",
                            if (searching) "Проверьте запрос или смените фильтр." else null
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DirectorySearch(
    query: String,
    category: ScheduleSearchCategory,
    search: (String) -> Unit,
    clearFocus: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    KemsuTextField(
        query,
        search,
        Modifier.fillMaxWidth(),
        interactionSource = interactionSource,
        placeholder = { if (query.isEmpty() && !focused) Text("Группа или фамилия") },
        leadingIcon = { KemsuLineIcon(KemsuIcon.Search) },
        trailingIcon = if (query.isBlank()) null else {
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
private fun InstituteHeader(name: String, expanded: Boolean, toggle: () -> Unit) {
    val palette = MaterialTheme.colorScheme
    KemsuCard(
        Modifier.fillMaxWidth(),
        containerColor = palette.surfaceContainerLow,
        contentPadding = PaddingValues(0.dp)
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = KemsuDimensions.TouchTarget)
                .clickable(role = Role.Button, onClickLabel = if (expanded) "Свернуть" else "Развернуть", onClick = toggle)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            KemsuLineIcon(KemsuIcon.Institute, Modifier.size(18.dp), palette.primary)
            Text(name, Modifier.weight(1f).semantics { heading() }, style = KemsuText.LessonTitle)
            KemsuLineIcon(KemsuIcon.Down, Modifier.size(18.dp).rotate(if (expanded) 180f else 0f))
        }
    }
}

@Composable
private fun DirectoryEntry(entry: ScheduleDirectoryEntry, query: String, showInstitute: Boolean, onChoose: (Choice) -> Unit) {
    val palette = MaterialTheme.colorScheme
    val choice = entry.choice
    val details = listOfNotNull(
        entry.faculty.takeIf { showInstitute }, entry.department,
        entry.course?.let { "$it курс" }, entry.program, entry.studyForm
    )
    Column(Modifier.fillMaxWidth().padding(start = if (showInstitute) 0.dp else 12.dp)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = KemsuDimensions.TouchTarget)
                .clickable(role = Role.Button, onClickLabel = "Открыть расписание") { onChoose(choice) }
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            KemsuLineIcon(if (choice.kind == ScheduleKind.TEACHER) KemsuIcon.Profile else KemsuIcon.Groups)
            Column(Modifier.weight(1f)) {
                val teacher = choice.kind == ScheduleKind.TEACHER
                val displayName = if (teacher) choice.name.withSpacedInitials() else choice.name
                val match = (if (teacher) query.withSpacedInitials() else query)
                    .trim().replace('ё', 'е', ignoreCase = true)
                val start = if (match.isEmpty()) -1 else displayName.replace('ё', 'е', ignoreCase = true)
                    .indexOf(match, ignoreCase = true)
                Text(buildAnnotatedString {
                    append(displayName)
                    if (start >= 0) addStyle(SpanStyle(background = palette.primaryContainer), start, start + match.length)
                }, style = KemsuText.LessonTitle)
                if (details.isNotEmpty()) {
                    Text(details.joinToString(" · "), style = KemsuText.Meta, color = palette.onSurfaceVariant)
                }
            }
            KemsuLineIcon(KemsuIcon.Next, Modifier.size(16.dp), palette.primary)
        }
        HorizontalDivider(color = palette.outlineVariant)
    }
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
