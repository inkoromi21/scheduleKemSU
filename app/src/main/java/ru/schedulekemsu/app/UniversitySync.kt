package ru.schedulekemsu.app

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.io.IOException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal const val UNIVERSITY_SYNC_INTERVAL = 24 * 60 * 60_000L
internal data class UniversitySyncRun(val key: String, val period: String, val startedAt: Long)
internal data class SyncCheckpoint(val run: UniversitySyncRun, val task: String)

internal class SyncNeedsSession : EiosSessionUnavailable()
internal class SyncRateLimited(val retryAfterMillis: Long) : EiosSessionUnavailable()

internal data class ScheduleConnection(val online: Boolean = false, val wifi: Network? = null)

internal fun ConnectivityManager.scheduleConnection(): ScheduleConnection {
    val network = activeNetwork ?: return ScheduleConnection()
    val caps = getNetworkCapabilities(network) ?: return ScheduleConnection()
    return caps.scheduleConnection(network)
}

private fun NetworkCapabilities.scheduleConnection(network: Network): ScheduleConnection {
    val online = hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    val wifi = network.takeIf {
        online && hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    }
    return ScheduleConnection(online, wifi)
}

internal fun ConnectivityManager.validatedWifi(network: Network): Boolean =
    getNetworkCapabilities(network)?.scheduleConnection(network)?.wifi == network

internal fun ConnectivityManager.scheduleConnections() = callbackFlow {
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) { trySend(ScheduleConnection()) }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            trySend(capabilities.scheduleConnection(network))
        }
    }
    registerDefaultNetworkCallback(callback)
    trySend(scheduleConnection())
    awaitClose { unregisterNetworkCallback(callback) }
}.distinctUntilChanged()

// Socket and DNS routing also apply to token refreshes and redirects made by the bulk worker.
internal class UniversityWifi(
    private val connectivity: ConnectivityManager,
    private val network: Network,
    private val throttle: RequestThrottle,
    private val awaitPriority: suspend () -> Unit
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<UniversityWifi>

    private val pool = ConnectionPool()
    private val sockets = network.socketFactory
    private val dns = object : Dns {
        override fun lookup(hostname: String) = network.getAllByName(hostname).toList()
    }

    fun bind(client: OkHttpClient): OkHttpClient = client.newBuilder()
        .socketFactory(sockets).dns(dns).connectionPool(pool).build()

    suspend fun awaitDispatch() {
        throttle.awaitReady()
        awaitPriority()
    }

    suspend fun beforeRequest() {
        throttle.awaitTurn()
        if (!connectivity.validatedWifi(network)) throw IOException()
    }

    fun close() = pool.evictAll()
}

internal class RequestThrottle {
    private var nextRequest = 0L

    suspend fun awaitReady() {
        val remaining = nextRequest - SystemClock.elapsedRealtime()
        if (remaining > 0) delay(remaining)
        currentCoroutineContext().ensureActive()
    }

    suspend fun awaitTurn() {
        awaitReady()
        nextRequest = SystemClock.elapsedRealtime() + 1_000L
    }

    fun backOff(millis: Long) {
        nextRequest = maxOf(nextRequest, SystemClock.elapsedRealtime() + millis)
    }
}

internal class UniversitySync(
    private val data: LocalData,
    private val repository: ScheduleRepository,
    private val connectivity: ConnectivityManager
) {
    // A null delay parks the job until foreground authorization becomes available.
    suspend fun run(network: Network, awaitPriority: suspend () -> Unit): Long? = workerLock.withLock {
        val delayUntilDue = data.universitySyncDelay(System.currentTimeMillis())
        if (delayUntilDue > 0L) return@withLock delayUntilDue
        val wifi = UniversityWifi(connectivity, network, throttle, awaitPriority)
        try {
            withContext(Dispatchers.IO + wifi) {
                try {
                    withTimeoutOrNull(4 * 60_000L) {
                        downloadSemester()
                        UNIVERSITY_SYNC_INTERVAL
                    } ?: 30_000L
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: SyncNeedsSession) {
                    null
                } catch (_: EiosRecoveryCodeRequired) {
                    null
                } catch (limited: SyncRateLimited) {
                    throttle.backOff(limited.retryAfterMillis)
                    limited.retryAfterMillis
                } catch (_: DayChanged) {
                    30_000L
                } catch (_: Exception) {
                    15 * 60_000L
                }
            }
        } finally {
            wifi.close()
        }
    }

    private class DayChanged : Exception()

    private suspend fun downloadSemester() {
        val calendar = repository.universityCalendar()
        val run = data.beginUniversitySync(calendar.periodKey, System.currentTimeMillis())
        val progress = data.universitySyncProgress(run)
        suspend fun catalog(type: Catalog, faculty: Int? = null): List<Choice> {
            val key = "catalog:${type.name}:${faculty ?: ""}"
            return progress[key]?.let { Json.decodeFromString<List<Choice>>(it) }
                ?: repository.catalog(type, faculty, SyncCheckpoint(run, key))
        }

        val faculties = catalog(Catalog.FACULTIES)
        val teachers = catalog(Catalog.TEACHERS)
        val groups = faculties.flatMap { catalog(Catalog.GROUPS, it.id) }.distinctBy(Choice::id)

        suspend fun schedule(choice: Choice, weekId: Int? = null) {
            val key = "schedule:${choice.kind}:${choice.id}:${weekId ?: ""}"
            if (key in progress) return
            if (kemerovoDay() != calendar.day) throw DayChanged()
            val checkpoint = SyncCheckpoint(run, key)
            currentCoroutineContext()[UniversityWifi]?.awaitDispatch()
            if (data.completeCachedUniversitySchedule(choice, weekId, checkpoint)) return
            try {
                val table = repository.load(choice, calendar = calendar, semesterWeekId = weekId)
                data.saveUniversitySchedule(table, checkpoint)
            } catch (error: EiosSessionUnavailable) {
                throw error
            } catch (_: EiosError) {
                data.recordUnavailableUniversitySchedule(choice, weekId, checkpoint)
            } catch (_: SerializationException) {
                data.recordUnavailableUniversitySchedule(choice, weekId, checkpoint)
            }
        }

        for (choice in teachers) schedule(choice)
        // The API takes a week ID, and coverage of a single group response across other weeks is unverified.
        val orderedWeeks = listOfNotNull(calendar.currentWeekId) + calendar.weekIds.values
        for (weekId in orderedWeeks.distinct()) {
            for (choice in groups) schedule(choice, weekId)
        }
        for (choice in catalog(Catalog.ROOMS)) schedule(choice)
        data.finishUniversitySync(run, System.currentTimeMillis())
    }

    private companion object {
        val workerLock = Mutex()
        val throttle = RequestThrottle()
    }
}
