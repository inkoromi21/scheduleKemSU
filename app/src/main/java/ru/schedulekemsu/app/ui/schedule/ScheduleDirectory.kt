package ru.schedulekemsu.app.ui.schedule

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.intl.LocaleList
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
import ru.schedulekemsu.app.ui.design.DirectoryRow
import ru.schedulekemsu.app.ui.design.KemsuButton
import ru.schedulekemsu.app.ui.design.KemsuCard
import ru.schedulekemsu.app.ui.design.KemsuDimensions
import ru.schedulekemsu.app.ui.design.KemsuIcon
import ru.schedulekemsu.app.ui.design.KemsuIconButton
import ru.schedulekemsu.app.ui.design.KemsuLineIcon
import ru.schedulekemsu.app.ui.design.KemsuSegment
import ru.schedulekemsu.app.ui.design.KemsuSegmentedControl
import ru.schedulekemsu.app.ui.design.KemsuShimmer
import ru.schedulekemsu.app.ui.design.KemsuText
import ru.schedulekemsu.app.ui.design.KemsuTextField
import ru.schedulekemsu.app.ui.design.LocalKemsuColors
import ru.schedulekemsu.app.ui.design.loadingSemantics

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
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // Reserve a result row even when the IME leaves little space for the filters.
            val reserved = minOf(KemsuDimensions.DirectoryHeight, maxHeight / 2)
            Column(
                Modifier.fillMaxWidth().heightIn(max = maxHeight - reserved)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = KemsuDimensions.ScreenInset)
                    .padding(top = KemsuDimensions.ContentInset)
            ) {
                DirectorySearch(query, { newQuery ->
                    if (query != newQuery) {
                        listState.requestScrollToItem(0)
                        model.updateScheduleSearchQuery(newQuery)
                    }
                }) { focus.clearFocus() }
                KemsuSegmentedControl {
                    for (option in searchCategories) {
                        KemsuSegment(
                            label = option.title,
                            selected = option == category,
                            onClick = {
                                focus.clearFocus()
                                if (category != option) {
                                    listState.requestScrollToItem(0)
                                    model.updateScheduleSearchCategory(option)
                                }
                            }
                        )
                    }
                }
            }
        }

        // Wait for the saved query's matches before measuring the restored list position.
        if (results == null && hasEntries) return@Column
        KemsuShimmer(active = showSkeleton) {
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f).loadingSemantics(showSkeleton, "Загрузка справочника"),
                state = listState,
                contentPadding = PaddingValues(
                    start = KemsuDimensions.ScreenInset, end = KemsuDimensions.ScreenInset,
                    bottom = KemsuDimensions.SectionGap
                )
            ) {
                if (offline) {
                    item(key = "offline") {
                        DirectoryStatus(
                            if (hasEntries) "Нет сети · сохранённые данные" else "Справочник недоступен без сети",
                            if (hasEntries) null else "На устройстве пока нет сохранённых записей.",
                            titleColor = LocalKemsuColors.current.warning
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
                    items(4, key = { "loading-" + it }) {
                        DirectoryEntrySkeleton(institute = category.catalog == Catalog.GROUPS)
                    }
                } else if (needsAuth && !hasEntries && !offline) {
                    item(key = "authorization") {
                        DirectoryStatus(
                            "Обновите расписание, чтобы восстановить вход в ЭИОС.",
                            titleColor = LocalKemsuColors.current.warning
                        )
                    }
                } else if (failed && !offline) {
                    item(key = "error") {
                        DirectoryStatus(
                            if (hasEntries) "Справочник обновлён не полностью" else "Не удалось загрузить справочник",
                            titleColor = MaterialTheme.colorScheme.error,
                            onRetry = { model.retryDirectories(category) }
                        )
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
    search: (String) -> Unit,
    clearFocus: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    KemsuTextField(
        query,
        search,
        Modifier.fillMaxWidth().semantics { contentDescription = "Группа или фамилия" },
        interactionSource = interactionSource,
        placeholder = {
            if (query.isEmpty() && !focused) {
                Text("Группа или фамилия", Modifier.clearAndSetSemantics {}, style = KemsuText.Body)
            }
        },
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
    DirectoryRow(
        institute = true,
        modifier = Modifier.semantics {
            stateDescription = if (expanded) "Развёрнуто" else "Свёрнуто"
        }.clickable(
            role = Role.Button,
            onClickLabel = if (expanded) "Свернуть" else "Развернуть",
            onClick = toggle
        )
    ) {
        KemsuLineIcon(KemsuIcon.Institute, tint = palette.primary)
        Text(name, Modifier.weight(1f).semantics { heading() }, style = KemsuText.Body)
        KemsuLineIcon(KemsuIcon.Down, Modifier.size(KemsuDimensions.ChevronIcon).rotate(if (expanded) 180f else 0f))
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
    val indent = if (showInstitute) Modifier else Modifier.padding(
        start = KemsuDimensions.GroupStart, end = KemsuDimensions.GroupEnd
    )
    Column(Modifier.fillMaxWidth().then(indent)) {
        DirectoryRow(
            institute = false,
            modifier = Modifier.clickable(role = Role.Button, onClickLabel = "Открыть расписание") { onChoose(choice) }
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
                }, style = KemsuText.Body)
                if (details.isNotEmpty()) {
                    Text(details.joinToString(" · "), style = KemsuText.GroupDetail, color = palette.onSurfaceVariant)
                }
            }
            KemsuLineIcon(KemsuIcon.Next, Modifier.size(KemsuDimensions.ChevronIcon), palette.primary)
        }
    }
}

@Composable
private fun DirectoryStatus(
    title: String,
    detail: String? = null,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
    onRetry: (() -> Unit)? = null
) {
    KemsuCard(
        Modifier.fillMaxWidth().padding(bottom = KemsuDimensions.Gap)
            .semantics { liveRegion = LiveRegionMode.Polite },
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        verticalArrangement = Arrangement.spacedBy(KemsuDimensions.SmallGap)
    ) {
        Text(title, style = KemsuText.Body, color = titleColor)
        detail?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = KemsuText.Meta) }
        onRetry?.let { KemsuButton("Повторить", onClick = it, secondary = true) }
    }
}
