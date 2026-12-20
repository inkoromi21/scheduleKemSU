package ru.schedulekemsu.app.presentation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.EiosRecoveryCodeRequired
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.ScheduleRepository
import ru.schedulekemsu.app.ui.schedule.ScheduleSearchCategory
import ru.schedulekemsu.app.ui.state.ScheduleSection
import ru.schedulekemsu.app.ui.state.ScreenState
import kotlin.coroutines.CoroutineContext

internal class ScheduleSearchController(
    private val screen: MutableStateFlow<ScreenState>,
    private val scope: CoroutineScope,
    private val repository: ScheduleRepository,
    private val network: NetworkCoordinator,
    private val accountContext: () -> CoroutineContext,
    private val online: () -> Boolean
) {
    private class DirectoryRequest(val job: Job, val work: NetworkWork)

    private val directoryRequests = mutableMapOf<Catalog, DirectoryRequest>()

    fun activeRequests(): List<Job> = directoryRequests.values.map { it.job }

    fun warmDirectories() {
        loadDirectory(Catalog.TEACHERS, NetworkPriority.SYNC)
        loadDirectory(Catalog.GROUPS, NetworkPriority.SYNC)
    }

    fun openScheduleSearch() {
        val current = screen.value
        if (!current.hasSession || current.logoutPending || current.section != ScheduleSection.OWN) return
        screen.update { it.withScheduleSearchVisibility(true) }
        for (catalog in listOf(Catalog.TEACHERS, Catalog.GROUPS)) {
            if (catalog !in current.directories && catalog !in current.directoryErrors) loadDirectory(catalog)
        }
    }

    fun closeScheduleSearch() {
        screen.update { it.withScheduleSearchVisibility(false) }
    }

    fun updateScheduleSearchQuery(query: String) {
        screen.update { it.withScheduleSearchQuery(query) }
    }

    fun updateScheduleSearchCategory(category: ScheduleSearchCategory) {
        screen.update { it.withScheduleSearchCategory(category) }
    }

    fun resetScheduleSearch() {
        screen.update { it.resetScheduleSearchState() }
    }

    fun retryDirectories(category: ScheduleSearchCategory) {
        loadDirectory(category.catalog)
    }

    fun loadDirectory(catalog: Catalog, priority: NetworkPriority = NetworkPriority.INTERACTIVE): Job? {
        val kind = catalog.kind ?: return null
        val account = repository.session ?: return null
        val current = screen.value
        if (!current.hasSession || current.logoutPending || current.cacheClearing) return null
        directoryRequests[catalog]?.let {
            network.promote(it.work, priority)
            return it.job
        }
        val work = NetworkWork(priority)
        val job = scope.launch(work + accountContext(), start = CoroutineStart.LAZY) {
            suspend fun publishLocal() {
                val entries = repository.scheduleDirectory(kind)
                screen.update {
                    if (it.logoutPending || it.cacheClearing || repository.session?.login != account.login) it
                    else it.copy(directories = it.directories + (catalog to entries))
                }
            }
            val hasEntries = { screen.value.directories[catalog]?.isNotEmpty() == true }
            try {
                if (catalog !in screen.value.directories) publishLocal()
                if (online() && !repository.authorization.value.phase.waitsForUser) {
                    val hadEntries = hasEntries()
                    val refreshed = repository.loadScheduleDirectory(
                        catalog = catalog,
                        onFirstGroups = { if (!hadEntries) publishLocal() }
                    )
                    if (refreshed) publishLocal()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: EiosRecoveryCodeRequired) {
                // The authorization state shows the recovery action in search.
            } catch (_: Exception) {
                screen.update {
                    if (it.logoutPending || it.cacheClearing) it
                    else it.copy(directoryErrors = it.directoryErrors + (catalog to "Не удалось обновить справочник."))
                }
            } finally {
                directoryRequests.remove(catalog)
                screen.update { it.copy(directoryLoading = it.directoryLoading - catalog) }
            }
        }
        directoryRequests[catalog] = DirectoryRequest(job, work)
        screen.update { it.copy(directoryLoading = it.directoryLoading + catalog, directoryErrors = it.directoryErrors - catalog) }
        job.start()
        return job
    }
}
