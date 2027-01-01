package ru.schedulekemsu.app.ui.schedule

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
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
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.intl.LocaleList
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.ScheduleDirectoryEntry
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.presentation.search.DirectoryMatches
import ru.schedulekemsu.app.presentation.search.ScheduleSearchCategory
import ru.schedulekemsu.app.presentation.search.SearchUiState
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
import ru.schedulekemsu.app.withSpacedInitials

private val searchCategories =
  listOf(ScheduleSearchCategory.TEACHERS, ScheduleSearchCategory.GROUPS)

private val stringListSaver = listSaver<List<String>, String>(
  save = { items -> items },
  restore = { items -> items },
)

internal class DirectoryState(
  val expanded: MutableState<List<String>>,
  val collapsedMatches: MutableState<List<String>>,
  val listState: LazyListState,
)

@Composable
internal fun rememberDirectoryState(
  query: String,
  category: ScheduleSearchCategory,
): DirectoryState {
  val expanded = rememberSaveable(stateSaver = stringListSaver) {
    mutableStateOf(emptyList())
  }
  val collapsed = rememberSaveable(query, category, stateSaver = stringListSaver) {
    mutableStateOf(emptyList())
  }
  val list = rememberLazyListState()
  return remember(query, category, expanded, collapsed, list) {
    DirectoryState(expanded, collapsed, list)
  }
}

@Composable
internal fun ScheduleDirectory(
  state: SearchUiState,
  directory: DirectoryState,
  onQueryChange: (String) -> Unit,
  onCategoryChange: (ScheduleSearchCategory) -> Unit,
  onRetry: (ScheduleSearchCategory) -> Unit,
  onChoose: (Choice) -> Unit,
  modifier: Modifier = Modifier,
) {
  val focus = LocalFocusManager.current
  val showSkeleton = state.isLoading && !state.offline && !state.needsAuth
  val choose: (Choice) -> Unit = { choice ->
    focus.clearFocus()
    onChoose(choice)
  }

  Column(modifier.fillMaxSize()) {
    DirectoryFilterHeader(
      query = state.query,
      category = state.category,
      listState = directory.listState,
      onQueryChange = onQueryChange,
      onCategoryChange = onCategoryChange,
      onClearFocus = { focus.clearFocus() },
    )
    // Wait for the saved query's matches before measuring the restored list position.
    if (!state.resultsReady && state.hasEntries && state.results.isEmpty()) {
      return@Column
    }
    KemsuShimmer(active = showSkeleton) {
      DirectoryResultsList(
        state = state,
        directory = directory,
        showSkeleton = showSkeleton,
        onRetry = { onRetry(state.category) },
        onChoose = choose,
        modifier = Modifier.fillMaxWidth().weight(1f),
      )
    }
  }
}

@Composable
private fun DirectoryFilterHeader(
  query: String,
  category: ScheduleSearchCategory,
  listState: LazyListState,
  onQueryChange: (String) -> Unit,
  onCategoryChange: (ScheduleSearchCategory) -> Unit,
  onClearFocus: () -> Unit,
) {
  BoxWithConstraints(Modifier.fillMaxWidth()) {
    // Reserve a result row even when the IME leaves little space for the filters.
    val reserved = minOf(KemsuDimensions.DirectoryHeight, maxHeight / 2)
    Column(
      Modifier
        .fillMaxWidth()
        .heightIn(max = maxHeight - reserved)
        .verticalScroll(rememberScrollState())
        .padding(horizontal = KemsuDimensions.ScreenInset)
        .padding(top = KemsuDimensions.ContentInset),
    ) {
      DirectorySearch(
        query = query,
        search = { newQuery ->
          if (query != newQuery) {
            listState.requestScrollToItem(0)
            onQueryChange(newQuery)
          }
        },
        clearFocus = onClearFocus,
      )
      KemsuSegmentedControl {
        for (option in searchCategories) {
          KemsuSegment(
            label = option.title,
            selected = option == category,
            onClick = {
              onClearFocus()
              if (category != option) {
                listState.requestScrollToItem(0)
                onCategoryChange(option)
              }
            },
          )
        }
      }
    }
  }
}

@Composable
private fun DirectoryResultsList(
  state: SearchUiState,
  directory: DirectoryState,
  showSkeleton: Boolean,
  onRetry: () -> Unit,
  onChoose: (Choice) -> Unit,
  modifier: Modifier = Modifier,
) {
  var expanded by directory.expanded
  var collapsedMatches by directory.collapsedMatches
  val searching = state.query.isNotBlank()

  LazyColumn(
    modifier.loadingSemantics(showSkeleton, "Загрузка справочника"),
    state = directory.listState,
    contentPadding = PaddingValues(
      start = KemsuDimensions.ScreenInset,
      end = KemsuDimensions.ScreenInset,
      bottom = KemsuDimensions.SectionGap,
    ),
  ) {
    if (state.offline) {
      item(key = "offline") {
        DirectoryStatus(
          title = if (state.hasEntries) {
            "Нет сети · сохранённые данные"
          } else {
            "Справочник недоступен без сети"
          },
          detail = if (state.hasEntries) {
            null
          } else {
            "На устройстве пока нет сохранённых записей."
          },
          titleColor = LocalKemsuColors.current.warning,
        )
      }
    }

    directorySections(
      results = state.results,
      query = state.query,
      searching = searching,
      expanded = expanded,
      collapsedMatches = collapsedMatches,
      onToggleInstitute = { key, open ->
        if (searching) {
          collapsedMatches = if (open) {
            collapsedMatches + key
          } else {
            collapsedMatches - key
          }
        } else {
          expanded = if (open) {
            expanded - key
          } else {
            expanded + key
          }
        }
      },
      onChoose = onChoose,
    )

    directoryFooter(
      state = state,
      showSkeleton = showSkeleton,
      searching = searching,
      onRetry = onRetry,
    )
  }
}

private fun LazyListScope.directorySections(
  results: List<DirectoryMatches>,
  query: String,
  searching: Boolean,
  expanded: List<String>,
  collapsedMatches: List<String>,
  onToggleInstitute: (String, Boolean) -> Unit,
  onChoose: (Choice) -> Unit,
) {
  for (section in results) {
    items(section.flat, key = { entry -> "teacher:" + entry.choice.id }) { entry ->
      DirectoryEntry(entry, query, showInstitute = true, onChoose = onChoose)
    }
    for ((institute, entries) in section.institutes) {
      val key = section.catalog.name + ":" + institute
      val open = if (searching) {
        key !in collapsedMatches
      } else {
        key in expanded
      }
      item(key = key) {
        InstituteHeader(institute, open) { onToggleInstitute(key, open) }
      }
      if (open) {
        items(
          entries,
          key = { entry -> section.catalog.name + ":entry:" + entry.choice.id },
        ) { entry ->
          DirectoryEntry(entry, query, showInstitute = false, onChoose = onChoose)
        }
      }
    }
  }
}

private fun LazyListScope.directoryFooter(
  state: SearchUiState,
  showSkeleton: Boolean,
  searching: Boolean,
  onRetry: () -> Unit,
) {
  val failed = state.error != null
  when {
    showSkeleton -> items(4, key = { index -> "loading-$index" }) {
      DirectoryEntrySkeleton(institute = state.activeCatalog == Catalog.GROUPS)
    }

    state.needsAuth && !state.offline -> item(key = "authorization") {
      DirectoryStatus(
        title = "Обновите расписание, чтобы восстановить вход в ЭИОС.",
        titleColor = LocalKemsuColors.current.warning,
      )
    }

    failed && !state.offline -> item(key = "error") {
      DirectoryStatus(
        title = if (state.hasEntries) {
          "Справочник обновлён не полностью"
        } else {
          "Не удалось загрузить справочник"
        },
        detail = state.error,
        titleColor = MaterialTheme.colorScheme.error,
        onRetry = onRetry,
      )
    }

    state.resultsReady && state.results.isEmpty() && (!state.offline || state.hasEntries) -> {
      item(key = "empty") {
        DirectoryStatus(
          title = if (searching) {
            "Ничего не найдено"
          } else {
            "Справочник пока пуст"
          },
          detail = if (searching) {
            "Проверьте запрос или смените фильтр."
          } else {
            null
          },
        )
      }
    }
  }
}

@Composable
private fun DirectorySearch(query: String, search: (String) -> Unit, clearFocus: () -> Unit) {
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
    leadingIcon = { KemsuLineIcon(KemsuIcon.SEARCH) },
    trailingIcon = if (query.isBlank()) {
      null
    } else {
      { KemsuIconButton(KemsuIcon.CLOSE, "Очистить поиск", { search("") }) }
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
      stateDescription = if (expanded) {
        "Развёрнуто"
      } else {
        "Свёрнуто"
      }
    }.clickable(
      role = Role.Button,
      onClickLabel = if (expanded) {
        "Свернуть"
      } else {
        "Развернуть"
      },
      onClick = toggle
    )
  ) {
    KemsuLineIcon(KemsuIcon.INSTITUTE, tint = palette.primary)
    Text(name, Modifier.weight(1f).semantics { heading() }, style = KemsuText.Body)
    KemsuLineIcon(
      KemsuIcon.DOWN,
      Modifier.size(KemsuDimensions.ChevronIcon).rotate(
        if (expanded) {
          180f
        } else {
          0f
        }
      )
    )
  }
}

@Composable
private fun DirectoryEntry(
  entry: ScheduleDirectoryEntry,
  query: String,
  showInstitute: Boolean,
  onChoose: (Choice) -> Unit
) {
  val palette = MaterialTheme.colorScheme
  val choice = entry.choice
  val details = listOfNotNull(
    entry.faculty.takeIf { showInstitute },
    entry.department,
    entry.course?.let { "$it курс" },
    entry.program,
    entry.studyForm
  )
  val indent = if (showInstitute) {
    Modifier
  } else {
    Modifier.padding(
      start = KemsuDimensions.GroupStart,
      end = KemsuDimensions.GroupEnd
    )
  }
  Column(Modifier.fillMaxWidth().then(indent)) {
    DirectoryRow(
      institute = false,
      modifier = Modifier.clickable(role = Role.Button, onClickLabel = "Открыть расписание") {
        onChoose(choice)
      }
    ) {
      KemsuLineIcon(
        if (choice.kind == ScheduleKind.TEACHER) {
          KemsuIcon.PROFILE
        } else {
          KemsuIcon.GROUPS
        }
      )
      Column(Modifier.weight(1f)) {
        val teacher = choice.kind == ScheduleKind.TEACHER
        val displayName = if (teacher) {
          choice.name.withSpacedInitials()
        } else {
          choice.name
        }
        val match = (
          if (teacher) {
            query.withSpacedInitials()
          } else {
            query
          }
          )
          .trim().replace('ё', 'е', ignoreCase = true)
        val start = if (match.isEmpty()) {
          -1
        } else {
          displayName.replace('ё', 'е', ignoreCase = true)
            .indexOf(match, ignoreCase = true)
        }
        Text(
          buildAnnotatedString {
            append(displayName)
            if (start >= 0) {
              addStyle(
                SpanStyle(background = palette.primaryContainer),
                start,
                start + match.length
              )
            }
          },
          style = KemsuText.Body
        )
        if (details.isNotEmpty()) {
          Text(
            details.joinToString(" · "),
            style = KemsuText.GroupDetail,
            color = palette.onSurfaceVariant
          )
        }
      }
      KemsuLineIcon(
        KemsuIcon.NEXT,
        Modifier.size(KemsuDimensions.ChevronIcon),
        palette.primary
      )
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
    detail?.let {
      Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = KemsuText.Meta)
    }
    onRetry?.let { KemsuButton("Повторить", onClick = it, secondary = true) }
  }
}
