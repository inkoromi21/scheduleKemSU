package ru.schedulekemsu.app.presentation.search

import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.EiosAuthState
import ru.schedulekemsu.app.ScheduleDirectoryEntry
import ru.schedulekemsu.app.matchesNameQuery

internal enum class ScheduleSearchCategory(val title: String, val catalog: Catalog) {
  ALL("Все", Catalog.TEACHERS),
  TEACHERS("Преподаватели", Catalog.TEACHERS),
  GROUPS("Группы", Catalog.GROUPS),
}

internal data class DirectoryMatches(
  val catalog: Catalog,
  val institutes: Map<String, List<ScheduleDirectoryEntry>>,
  val flat: List<ScheduleDirectoryEntry> = emptyList(),
)

/**
 * Independent immutable UI state for schedule directory search, categories, filtered results,
 * loading indicators, and error reporting.
 */
internal data class SearchUiState(
  val visible: Boolean = false,
  val query: String = "",
  val category: ScheduleSearchCategory = ScheduleSearchCategory.TEACHERS,
  val directories: Map<Catalog, List<ScheduleDirectoryEntry>> = emptyMap(),
  val results: List<DirectoryMatches> = emptyList(),
  val resultsReady: Boolean = true,
  val directoryLoading: Set<Catalog> = emptySet(),
  val directoryErrors: Map<Catalog, String> = emptyMap(),
  val offline: Boolean = false,
  val authorization: EiosAuthState = EiosAuthState(),
) {
  val activeCatalog: Catalog
    get() = category.catalog

  val hasEntries: Boolean
    get() = !directories[activeCatalog].isNullOrEmpty()

  val isLoading: Boolean
    get() = activeCatalog in directoryLoading && !hasEntries

  val error: String?
    get() = directoryErrors[activeCatalog]

  val needsAuth: Boolean
    get() = authorization.phase.waitsForUser
}

internal fun directoryMatches(
  directories: Map<Catalog, List<ScheduleDirectoryEntry>>,
  category: ScheduleSearchCategory,
  query: String,
): List<DirectoryMatches> {
  val catalog = category.catalog
  val entries = directories[catalog]
    .orEmpty()
    .filter { entry -> query.isBlank() || entry.choice.matchesNameQuery(query) }
  if (entries.isEmpty()) {
    return emptyList()
  }
  val section = if (catalog == Catalog.TEACHERS) {
    DirectoryMatches(catalog, emptyMap(), flat = entries)
  } else {
    val institutes = entries.groupBy { entry -> entry.faculty?.trim()?.takeIf(String::isNotEmpty) }
    val named = institutes.entries
      .filter { entry -> entry.key != null }
      .sortedBy { entry -> entry.key }
      .associate { entry -> checkNotNull(entry.key) to entry.value }
    val unspecified = institutes[null]
    val grouped = if (unspecified == null) {
      named
    } else {
      named + (UNSPECIFIED_INSTITUTE to unspecified)
    }
    DirectoryMatches(catalog, grouped)
  }
  return listOf(section)
}

private const val UNSPECIFIED_INSTITUTE = "Институт не указан"
