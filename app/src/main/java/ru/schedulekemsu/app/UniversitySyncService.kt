package ru.schedulekemsu.app

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

internal class UniversityJobs(private val context: Context) {
    private val scheduler get() = context.getSystemService(JobScheduler::class.java)

    fun ensure(authRecovered: Boolean) {
        val pending = scheduler?.getPendingJob(JOB_ID)
        if (pending == null || (authRecovered && pending.extras.getBoolean(WAITING_FOR_AUTH))) {
            schedule(0L)
        }
    }

    fun schedule(delay: Long, waitingForAuth: Boolean = false) {
        val extras = PersistableBundle().apply { putBoolean(WAITING_FOR_AUTH, waitingForAuth) }
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, UniversitySyncService::class.java))
            .setPersisted(true)
            .setMinimumLatency(delay)
            .setBackoffCriteria(30_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .setExtras(extras)
        if (Build.VERSION.SDK_INT >= 28) {
            job.setRequiredNetwork(NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build())
        } else {
            // Android 7 and 8 expose a generic connectivity constraint. The worker checks Wi-Fi itself.
            job.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        }
        scheduler?.schedule(job.build())
    }

    fun cancel() { scheduler?.cancel(JOB_ID) }

    private companion object {
        const val JOB_ID = 901
        const val WAITING_FOR_AUTH = "waiting_for_auth"
    }
}

class UniversitySyncService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (running != null) return false
        val runtime = ScheduleRuntime.get(this)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val authorizationRevision = runtime.authorizationRevision
            val next = try {
                synchronize(runtime, params)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: AuthSessionLost) {
                null
            } catch (_: Exception) {
                NextSync(15 * 60_000L)
            }
            running = null
            jobFinished(params, false)
            if (next != null) main.post {
                if (runtime.universitySyncAllowed) {
                    if (next.waitingForAuth && runtime.authorizationRevision != authorizationRevision) {
                        runtime.universityJobs.schedule(0L)
                    } else {
                        runtime.universityJobs.schedule(next.delay, next.waitingForAuth)
                    }
                }
            }
        }
        running = job
        job.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val active = running ?: return false
        running = null
        active.cancel()
        return ScheduleRuntime.get(this).universitySyncAllowed
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun synchronize(runtime: ScheduleRuntime, params: JobParameters): NextSync? {
        if (!runtime.universitySyncAllowed || runtime.restoreLocalSession() == null) return null
        val delay = runtime.data.universitySyncDelay(System.currentTimeMillis())
        if (delay > 0L) return NextSync(delay)
        val connectivity = runtime.connectivity ?: return NextSync(15 * 60_000L)
        val network = if (Build.VERSION.SDK_INT >= 28) params.network else connectivity.scheduleConnection().wifi
        if (network == null || !connectivity.validatedWifi(network)) return NextSync(15 * 60_000L)
        if (runtime.repository.authorization.value.phase.waitsForUser) return NextSync(AUTH_RETRY, true)

        val next = UniversitySync(runtime.data, runtime.repository, connectivity).run(network, runtime::awaitPriority)
        return if (next == null) NextSync(AUTH_RETRY, true) else NextSync(next)
    }

    private data class NextSync(val delay: Long, val waitingForAuth: Boolean = false)

    private companion object {
        const val AUTH_RETRY = 60 * 60_000L
    }
}
