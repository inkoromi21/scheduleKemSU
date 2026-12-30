package ru.schedulekemsu.app.data.network

import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import ru.schedulekemsu.app.EiosSessionUnavailable
import ru.schedulekemsu.app.NetworkClock
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.SystemNetworkClock
import ru.schedulekemsu.app.UnconfirmedSchedule
import ru.schedulekemsu.app.data.auth.SessionChangeEvent

internal class ScheduleReadBatch(val startedAt: Long = System.nanoTime()) :
  AbstractCoroutineContextElement(Key) {
  companion object Key : CoroutineContext.Key<ScheduleReadBatch>

  val calendar: MutableMap<String, JsonObject> = mutableMapOf()
}

internal data class ScheduleResponse(val body: JsonObject, val receivedAt: Long)

/**
 * Shared request coordination and deduplication gate for EIOS schedule/directory integration reads.
 *
 * Single instance per runtime: deduplicates in-flight requests, reuses fresh responses within a
 * [ScheduleReadBatch], enforces the temporary browser-mode endpoint allowlist, and isolates
 * request epochs across account switches, logouts, and cache clears.
 */
internal class ScheduleRequestGate(
  private val authorizedClient: EiosAuthorizedClient,
  private val clock: NetworkClock = SystemNetworkClock,
  private val browser: Boolean = false,
  private val nanoClock: () -> Long = System::nanoTime,
  private val promote: (NetworkWork, NetworkPriority) -> Unit = { _, _ -> },
) {
  private data class RequestKey(val epoch: Any, val method: String, val query: Map<String, Int>)

  private data class RecentResponse(val recordedAtNanos: Long, val response: ScheduleResponse)

  private class ActiveRequest(
    val deferred: CompletableDeferred<ScheduleResponse>,
    val work: NetworkWork?,
  )

  @Volatile
  private var requestEpoch: Any = Any()
  private val requests = ConcurrentHashMap<RequestKey, ActiveRequest>()
  private val recentResponses = linkedMapOf<RequestKey, RecentResponse>()

  val supportsPerWeekDownload: Boolean
    get() = !browser

  fun currentEpoch(): Any = requestEpoch

  fun onSessionChanged(event: SessionChangeEvent) {
    if (event == SessionChangeEvent.SESSION_REPLACED || event == SessionChangeEvent.LOGGED_OUT) {
      resetScope()
    }
  }

  fun resetScope() {
    synchronized(recentResponses) {
      requestEpoch = Any()
      recentResponses.clear()
    }
  }

  suspend fun <Result> withBatch(action: suspend () -> Result): Result =
    withContext(ScheduleReadBatch(nanoClock())) { action() }

  suspend fun read(method: String, query: Map<String, Int> = emptyMap()): JsonObject {
    val batch = currentCoroutineContext()[ScheduleReadBatch]
    val isCalendar = method == "currentDayInfo" || method == "weekList"
    if (isCalendar) {
      batch?.calendar?.get(method)?.let { cached -> return cached }
    }
    val result = requestOnce(method, query, batch?.startedAt).body
    if (isCalendar) {
      batch?.calendar?.put(method, result)
    }
    return result
  }

  suspend fun requestOnce(
    method: String,
    query: Map<String, Int> = emptyMap(),
    startedAt: Long? = null,
  ): ScheduleResponse {
    ensureSupportedMethod(method, query)
    val batchStartedAt = startedAt ?: currentCoroutineContext()[ScheduleReadBatch]?.startedAt
    val callerWork = currentCoroutineContext()[NetworkWork]
    val callerPriority = callerWork?.priority ?: NetworkPriority.INTERACTIVE
    val epoch = requestEpoch
    val key = RequestKey(epoch, method, query)
    while (true) {
      if (epoch !== requestEpoch) {
        throw EiosSessionUnavailable()
      }
      val entry = ActiveRequest(CompletableDeferred(), callerWork)
      val active = requests.putIfAbsent(key, entry)
      if (active != null) {
        active.work
          ?.takeIf { callerPriority.rank < it.priority.rank }
          ?.let { promote(it, callerPriority) }
        try {
          return active.deferred.await()
        } catch (_: CancellationException) {
          currentCoroutineContext().ensureActive()
          continue
        }
      }
      return executeOwnedRequest(key, epoch, method, query, batchStartedAt, entry)
    }
  }

  private suspend fun executeOwnedRequest(
    key: RequestKey,
    epoch: Any,
    method: String,
    query: Map<String, Int>,
    startedAt: Long?,
    entry: ActiveRequest,
  ): ScheduleResponse {
    try {
      val cached = findRecentResponse(key, startedAt)
      val completed = cached ?: fetchAndCache(key, epoch, method, query)
      entry.deferred.complete(completed)
      return completed
    } catch (error: Throwable) {
      requests.remove(key, entry)
      entry.deferred.completeExceptionally(error)
      throw error
    } finally {
      requests.remove(key, entry)
    }
  }

  private fun findRecentResponse(key: RequestKey, startedAt: Long?): ScheduleResponse? {
    val start = startedAt ?: return null
    return synchronized(recentResponses) {
      recentResponses[key]?.takeIf { entry -> entry.recordedAtNanos - start >= 0 }?.response
    }
  }

  private suspend fun fetchAndCache(
    key: RequestKey,
    epoch: Any,
    method: String,
    query: Map<String, Int>,
  ): ScheduleResponse {
    if (epoch !== requestEpoch) {
      throw EiosSessionUnavailable()
    }
    val completed = ScheduleResponse(
      body = authorizedClient.read("/api/schedule/integration/$method", query),
      receivedAt = clock.epochMillis(),
    )
    if (method in SHARED_SCHEDULE_METHODS) {
      synchronized(recentResponses) {
        if (requestEpoch === epoch) {
          recentResponses.remove(key)
          recentResponses[key] = RecentResponse(nanoClock(), completed)
          if (recentResponses.size > MAX_RECENT_RESPONSES) {
            recentResponses.remove(recentResponses.keys.first())
          }
        }
      }
    }
    return completed
  }

  private fun ensureSupportedMethod(method: String, query: Map<String, Int>) {
    // Never try mobile directory or week endpoints as a fallback for a browser session.
    if (!browser) {
      return
    }
    val supported = when (method) {
      "shedule", "facultyList", "teacherList2", "currentDayInfo" -> query.isEmpty()
      "groupSchedule" -> query.keys == setOf("groupId") && (query["groupId"] ?: 0) > 0
      "prepScheduleById" -> query.keys == setOf("prepId") && (query["prepId"] ?: 0) > 0
      "groupList" -> query.keys == setOf("facultyId") && (query["facultyId"] ?: 0) > 0
      else -> false
    }
    if (!supported) {
      throw UnconfirmedSchedule()
    }
  }

  private companion object {
    const val MAX_RECENT_RESPONSES = 24
    val SHARED_SCHEDULE_METHODS = setOf(
      "shedule",
      "groupSchedule",
      "prepScheduleById",
      "teacherList2",
      "currentDayInfo",
      "weekList",
      "getGroupSheduleTable",
      "prepSheduleTable",
      "auditorSchedule",
      "facultyList",
      "groupList",
      "teacherList",
      "scheduleAuditorList",
    )
  }
}
