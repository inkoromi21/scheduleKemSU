package ru.schedulekemsu.app

import kotlin.random.Random
import kotlin.time.TimeMark

internal enum class NetworkTarget { API, PHOTO_HOST }

internal data class SavedLimit(val untilEpochMillis: Long, val step: Int, val status: Int?)

internal interface LimitStore {
  fun load(target: NetworkTarget): SavedLimit?

  fun save(target: NetworkTarget, limit: SavedLimit?)
}

internal class NetworkPaused(
  val target: NetworkTarget,
  val remainingMillis: Long,
  http: NetworkHttpInfo?
) : EiosTransientFailure(http)

// One state per destination. All transitions run under the coordinator admission lock.
internal class RateLimitPolicy(
  private val policy: NetworkPolicy,
  private val clock: NetworkClock,
  private val store: LimitStore?,
  private val jitter: (Long) -> Long
) {
  private class State {
    var saved: SavedLimit? = null
    var http: NetworkHttpInfo? = null
    var start: TimeMark? = null
    var duration = 0L
    var probe: Any? = null
    var successes = 0
    val failures = ArrayDeque<TimeMark>()
    var dirty = false

    fun remaining() = remainingMillis(duration, start?.elapsedNow()?.inWholeMilliseconds ?: 0)
  }

  private val states = NetworkTarget.entries.associateWith { target ->
    State().apply {
      store?.load(target)?.let {
        saved = it
        http = it.status?.let { code -> NetworkHttpInfo(code) }
        start = clock.monotonic.markNow()
        duration = remainingMillis(it.untilEpochMillis, clock.epochMillis())
      }
    }
  }

  fun blocked(target: NetworkTarget): NetworkPaused? {
    val state = states.getValue(target)
    val left = state.remaining()
    return if (left > 0) {
      NetworkPaused(target, left, state.http)
    } else {
      null
    }
  }

  fun available(target: NetworkTarget) = states.getValue(target).probe == null

  fun admit(target: NetworkTarget, ticket: Any) {
    val state = states.getValue(target)
    if (state.saved != null) {
      state.probe = ticket
    }
  }

  fun headers(target: NetworkTarget, http: NetworkHttpInfo, serverDelay: Long?) {
    if (http.status in overloaded ||
      (http.status == 408 && serverDelay != null && serverDelay > 0)
    ) {
      pause(states.getValue(target), http, serverDelay)
    }
  }

  fun finish(
    target: NetworkTarget,
    ticket: Any,
    http: NetworkHttpInfo?,
    transportFailure: Boolean,
    completed: Boolean
  ) {
    val state = states.getValue(target)
    val probe = state.probe === ticket
    if (probe) {
      state.probe = null
    }
    // A pre-pause response cannot reopen the gate or complete a newer probe.
    if (state.saved != null && !probe) {
      return
    }
    if (transportFailure || http?.status == 408) {
      val failures = state.failures
      while (failures.isNotEmpty() &&
        failures.first().elapsedNow() >= policy.transportFailureWindow
      ) {
        failures.removeFirst()
      }
      failures.addLast(clock.monotonic.markNow())
      if (probe || failures.size >= policy.transportFailureThreshold) {
        pause(state, http, null)
      }
    } else if (probe && completed && http != null && http.status in 200..299) {
      // One probe, then one further serial exchange before restoring both slots.
      if (++state.successes >= RECOVERY_SUCCESSES) {
        state.saved = null
        state.start = null
        state.duration = 0
        state.http = null
        state.dirty = true
      }
    }
  }

  private fun pause(state: State, http: NetworkHttpInfo?, serverDelay: Long?) {
    val now = clock.epochMillis()
    val previous = state.saved
    val left = state.remaining()
    // Concurrent overloads extend the same pause. Only a failed probe advances the step.
    val next = if (left > 0) {
      previous!!.step
    } else {
      ((previous?.step ?: -1) + 1).coerceAtMost(MAX_BACKOFF_STEP)
    }
    val step = if (http?.status == 429 && serverDelay == null &&
      policy.rateLimitFallback >= policy.initialServerBackoff * 2
    ) {
      maxOf(next, 1)
    } else {
      next
    }
    val base = (policy.initialServerBackoff * (1 shl step)).coerceAtMost(
      policy.maxClientBackoff
    ).inWholeMilliseconds
    val client = when {
      http?.status != 429 -> base
      serverDelay == null -> maxOf(base, policy.rateLimitFallback.inWholeMilliseconds)
      serverDelay > 0 && step == 0 -> 0L
      else -> base
    }
    val extra = if (client == 0L) {
      0L
    } else {
      jitter(client).coerceIn(0L, client / 10)
    }
    val duration =
      maxOf(
        serverDelay ?: 0L,
        addMillis(client, extra).coerceAtMost(policy.maxClientBackoff.inWholeMilliseconds)
      )
    if (duration <= left) {
      return
    }
    state.start = clock.monotonic.markNow()
    state.duration = duration
    state.saved = SavedLimit(addMillis(now, duration), step, http?.status)
    state.http = http
    state.probe = null
    state.successes = 0
    state.failures.clear()
    state.dirty = true
  }

  // Snapshot under the admission lock, write only after releasing the permit.
  fun takeChanges(): Map<NetworkTarget, SavedLimit?> =
    states.filterValues { it.dirty }.mapValues { (_, state) ->
      state.dirty = false
      state.saved
    }

  companion object {
    // Keep 1 shl step positive in the persisted exponential backoff policy.
    const val MAX_BACKOFF_STEP = 30
    private const val RECOVERY_SUCCESSES = 2
    val overloaded = setOf(429, 500, 502, 503, 504)

    fun positiveJitter(base: Long) = Random.nextLong(base / 20 + 1)
  }
}
