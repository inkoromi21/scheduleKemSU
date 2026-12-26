package ru.schedulekemsu.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import ru.schedulekemsu.app.presentation.schedule.ScheduleUiState
import ru.schedulekemsu.app.presentation.schedule.withPersonalSyncFinished
import ru.schedulekemsu.app.presentation.schedule.withScheduleRefreshFinished
import ru.schedulekemsu.app.presentation.schedule.withScheduleRefreshSlotStarted
import ru.schedulekemsu.app.ui.state.ScheduleDayRequest
import ru.schedulekemsu.app.ui.state.ScheduleRefreshSlotKey
import ru.schedulekemsu.app.ui.state.ScheduleSection

internal class OwnedJobRegistry<K> {
    private val lock = Any()
    private val tokens = mutableMapOf<K, Any>()
    private val jobs = mutableMapOf<K, Job>()

    fun register(
        key: K,
        token: Any,
        job: Job,
        onRegistered: () -> Unit = {},
        onReleased: () -> Unit
    ): Job? {
        val previous: Job?
        synchronized(lock) {
            previous = jobs[key]
            tokens[key] = token
            jobs[key] = job
            onRegistered()
            job.invokeOnCompletion {
                synchronized(lock) {
                    if (removeOwnedScheduleRefresh(key, token, job, tokens, jobs)) onReleased()
                }
            }
        }
        return previous
    }

    fun isOwner(key: K, token: Any): Boolean = synchronized(lock) { tokens[key] === token }

    fun contains(key: K): Boolean = synchronized(lock) { jobs.containsKey(key) }

    fun containsAny(predicate: (K) -> Boolean): Boolean = synchronized(lock) {
        jobs.keys.any(predicate)
    }

    fun keys(): Set<K> = synchronized(lock) { jobs.keys.toSet() }

    fun activeJobs(): List<Job> = synchronized(lock) { jobs.values.toList() }

    fun clear(): List<Job> = synchronized(lock) {
        val active = jobs.values.toList()
        tokens.clear()
        jobs.clear()
        active
    }
}

// Navigation, registration and publication run on viewModelScope's Main dispatcher.
// Completion can run on any thread. Its only UI mutation is the matching slot release,
// serialized with the next registration even for an already cancelled lazy Job.
internal class ScheduleOperations(private val screen: MutableStateFlow<ScheduleUiState>) {
    val opening = OwnedJobRegistry<Pair<ScheduleKind, Int>>()
    val refresh = OwnedJobRegistry<ScheduleRefreshSlotKey>()
    val sync = OwnedJobRegistry<Unit>()

  // Keep foreground precedence until this sync ends, even after the refresh completes.
  private val foregroundLock = Any()
  private val foregroundKeys = mutableSetOf<Pair<ScheduleKind, Int>>()

  fun syncCanPublish(key: Pair<ScheduleKind, Int>): Boolean =
    synchronized(foregroundLock) { key !in foregroundKeys }

    fun ownsRefresh(
        key: ScheduleRefreshSlotKey, token: Any, account: Session, session: Session?,
        section: ScheduleSection, visitId: Long?
    ): Boolean {
        val current = screen.value
        return refresh.isOwner(key, token) && account.matchesScheduleAccount(session) &&
            (current.hasSameAccount(account) || current.hasSameAccount(session)) &&
            current.hasSession && !current.logoutPending && !current.cacheClearing &&
            current.section == section && current.refreshableSchedule?.key == key.scheduleKey &&
            current.scheduleVisit?.id == visitId
    }

    fun startRefresh(
        key: ScheduleRefreshSlotKey, target: ScheduleDayRequest, userRequested: Boolean,
        token: Any, job: Job
    ) {
    if (sync.contains(Unit)) {
      synchronized(foregroundLock) { foregroundKeys += key.scheduleKey }
    }
        val previous = refresh.register(key, token, job, onRegistered = {
            screen.update { it.withScheduleRefreshSlotStarted(key.scheduleKey, target, key.slot, userRequested) }
        }) {
            screen.update { it.withScheduleRefreshFinished(key.scheduleKey, target, key.slot) }
        }
        previous?.cancel()
        job.start()
    }

  suspend fun readOpeningCache(isCurrent: (ScheduleUiState) -> Boolean, read: suspend () -> Unit) {
        try {
            awaitScheduleResult { read() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (!isCurrent(screen.value)) return
            val failure = error.cacheReadFailure(screen.value.visibleSchedule != null).record()
            screen.update {
                if (!isCurrent(it)) it
                else it.copy(scheduleVisit = it.scheduleVisit?.copy(cacheReadWarning = failure.message))
            }
        }
    }

    fun startOpening(key: Pair<ScheduleKind, Int>, token: Any, job: Job) {
        val previous = opening.register(key, token, job, onRegistered = {
            screen.update { it.copy(openingSchedules = it.openingSchedules + key) }
        }) {
            screen.update { it.copy(openingSchedules = it.openingSchedules - key) }
        }
        previous?.cancel()
        job.start()
    }

    fun startSync(token: Any, job: Job) {
    val activeRefreshKeys = refresh.keys().map { key -> key.scheduleKey }
    synchronized(foregroundLock) {
      foregroundKeys.clear()
      foregroundKeys.addAll(activeRefreshKeys)
    }
        val previous = sync.register(Unit, token, job, onRegistered = {
            screen.update { it.copy(personalSyncActive = true, personalSyncOwner = token, personalScheduleError = null) }
        }) {
            screen.update { it.withPersonalSyncFinished(token) }
        }
        previous?.cancel()
        job.start()
    }

    fun cancelVisible(): List<Job> {
        val jobs = opening.clear() + refresh.clear()
        screen.update { it.copy(openingSchedules = emptySet(), manualRefreshes = emptyMap(), dayLoads = emptyMap()) }
        jobs.forEach { it.cancel() }
        return jobs
    }

    fun cancelAll(): List<Job> {
        val background = sync.clear()
    synchronized(foregroundLock) { foregroundKeys.clear() }
        screen.update { it.copy(personalSyncActive = false, personalSyncOwner = null) }
        val visible = cancelVisible()
        background.forEach { it.cancel() }
        return background + visible
    }
}

// Bound the operation, leaving HTTP timeouts, admission and retry policy unchanged.
// Only this deadline becomes a transient error. Parent cancellation still propagates.
internal suspend fun <T : Any> awaitScheduleResult(
    timeoutMillis: Long = 60_000L, load: suspend () -> T
): T = withTimeoutOrNull(timeoutMillis) { load() } ?: throw EiosTransientFailure().also {
    it.initCause(java.net.SocketTimeoutException())
}

internal fun <Key> MutableMap<Key, Any>.removeOwnedToken(key: Key, token: Any): Boolean {
  if (this[key] !== token) {
    return false
  }
  remove(key)
  return true
}

internal fun <Key> removeOwnedScheduleRefresh(
  key: Key,
  token: Any,
  job: Job,
  tokens: MutableMap<Key, Any>,
  requests: MutableMap<Key, Job>,
): Boolean {
  if (tokens[key] !== token || requests[key] !== job) {
    return false
  }
  tokens.remove(key)
  requests.remove(key)
  return true
}
