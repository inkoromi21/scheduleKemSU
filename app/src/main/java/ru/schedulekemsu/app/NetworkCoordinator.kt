package ru.schedulekemsu.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.TimeMark

// Propagates through withContext and async. It never contains an account, URL or token.
internal class NetworkWork(
    priority: NetworkPriority,
    val schedule: NetworkOperation? = null
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<NetworkWork>

    @Volatile var priority = priority
        private set

    internal fun promoteTo(target: NetworkPriority) {
        if (target.rank < priority.rank) priority = target
    }
}

internal class NetworkCoordinator(
    private val policy: NetworkPolicy = NetworkPolicy(),
    private val clock: NetworkClock = SystemNetworkClock,
    private val store: LimitStore? = null,
    jitter: (Long) -> Long = { RateLimitPolicy.positiveJitter(it) }
) {
    internal data class Pending(
        val operation: NetworkOperation,
        val priority: NetworkPriority,
        val background: Boolean,
        val waited: Duration
    )

    private class Entry(
        val operation: NetworkOperation,
        val work: NetworkWork,
        val queuedAt: TimeMark,
        val target: NetworkTarget
    ) {
        val ready = CompletableDeferred<NetworkPaused?>()
        var http: NetworkHttpInfo? = null
        var failure: NetworkFailure? = null
        val priority get() = when (operation) {
            NetworkOperation.LOGIN, NetworkOperation.TWO_FACTOR, NetworkOperation.TOKEN_REFRESH -> NetworkPriority.AUTH
            else -> work.priority
        }
        // A refresh gets AUTH ordering but retains the initiating workload's quota.
        val background get() = work.priority == NetworkPriority.SYNC || work.priority == NetworkPriority.PREFETCH
    }

    private val limits = RateLimitPolicy(policy, clock, store, jitter)
    private val writer = Any()
    private val monitor = Any()
    private val queue = mutableListOf<Entry>()
    // Freeze the charge on admission. Promotion must not change a running request's accounting.
    private val running = mutableMapOf<Entry, Boolean>()

    fun pending(): List<Pending> = synchronized(monitor) {
        queue.map { Pending(it.operation, it.priority, it.background, it.queuedAt.elapsedNow()) }
    }

    fun promote(work: NetworkWork, target: NetworkPriority) = update { work.promoteTo(target) }

    fun paused(target: NetworkTarget = NetworkTarget.API) = synchronized(monitor) { limits.blocked(target) }

    suspend fun <T> execute(operation: NetworkOperation, block: suspend () -> T): T =
        exchange(operation, NetworkTarget.API, safeGet = false) { block() }

    // One retry budget for the logical GET, including redirects. Every attempt re-enters admission.
    suspend fun <T> exchange(
        operation: NetworkOperation,
        target: NetworkTarget,
        safeGet: Boolean,
        block: suspend ((NetworkHttpInfo) -> Unit) -> T
    ): T {
        var retry = safeGet && policy.maxSafeGetRetries > 0 &&
            operation != NetworkOperation.LOGIN && operation != NetworkOperation.TWO_FACTOR &&
            operation != NetworkOperation.TOKEN_REFRESH
        val work = currentCoroutineContext()[NetworkWork] ?: NetworkWork(NetworkPriority.INTERACTIVE)
        while (true) {
            val entry = Entry(operation, work, clock.monotonic.markNow(), target)
            val result = try {
                attempt(entry, block)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Photos expose HTTP errors through IOException, JSON endpoints return a response.
                val retryable = when (entry.failure?.kind) {
                    NetworkFailureKind.REQUEST_TIMEOUT -> entry.http?.status == 408
                    NetworkFailureKind.TIMEOUT, NetworkFailureKind.IO -> entry.http?.status?.let { it in 200..299 } ?: true
                    else -> false
                }
                if (!retry || !retryable || paused(target) != null) throw error
                retry = false
                continue
            }
            if (!retry || entry.http?.status != 408 || paused(target) != null) return result
            retry = false
        }
    }

    private suspend fun <T> attempt(entry: Entry, block: suspend ((NetworkHttpInfo) -> Unit) -> T): T {
        val context = currentCoroutineContext()
        context.ensureActive()
        val target = entry.target
        var completed = false
        try {
            update { queue.add(entry) }
            entry.ready.await()?.let { throw it }
            context.ensureActive()
            paused(target)?.let { throw it }
            return block { info ->
                entry.http = info
                if (info.status in RateLimitPolicy.overloaded || info.status == 408) {
                    val delay = RetryAfter.millis(info, clock.epochMillis())
                    update { limits.headers(target, info, delay) }
                }
            }.also { completed = true }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            context.ensureActive()
            entry.failure = NetworkFailure.classify(error)
            throw error
        } finally {
            update {
                if (running.remove(entry) == null) queue.remove(entry)
                else limits.finish(target, entry, entry.http, entry.failure?.isTransportFailure == true, completed)
            }
            if (store != null) synchronized(writer) {
                val changes = synchronized(monitor) { limits.takeChanges() }
                changes.forEach { (target, limit) -> store.save(target, limit) }
            }
        }
    }

    private inline fun update(change: () -> Unit) {
        val granted = mutableListOf<Entry>()
        val refused = mutableListOf<Pair<Entry, NetworkPaused>>()
        synchronized(monitor) {
            change()
            val iterator = queue.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val reason = limits.blocked(entry.target) ?: continue
                iterator.remove()
                refused += entry to reason
            }
            while (running.size < policy.maxConcurrentRequests) {
                val allowBackground = running.values.count { it } < policy.maxBackgroundRequests
                // minByOrNull picks the first eligible entry on ties (FIFO).
                val next = queue.asSequence().filter { limits.available(it.target) && (allowBackground || !it.background) }
                    .minByOrNull { it.priority.rank } ?: break
                queue.remove(next)
                limits.admit(next.target, next)
                running[next] = next.background
                granted.add(next)
            }
        }
        // Resuming an unconfined continuation may immediately run arbitrary client code.
        for ((entry, reason) in refused) entry.ready.complete(reason)
        for (entry in granted) entry.ready.complete(null)
    }
}
