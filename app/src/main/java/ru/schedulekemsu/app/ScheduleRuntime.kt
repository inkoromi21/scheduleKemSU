package ru.schedulekemsu.app

import android.app.job.JobScheduler
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import ru.schedulekemsu.app.ui.design.AppearanceSettings

internal class ScheduleRuntime private constructor(context: Context) {
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val appearance = AppearanceSettings(context.applicationContext)
    private val data = LocalData(context)
    val accountStorageContext get() = data.accountContext
    private val policy = NetworkPolicy()
    private val clock = SystemNetworkClock
    val network = NetworkCoordinator(policy, clock, PreferencesLimitStore(context))
    val repository = ScheduleRepository(
        EiosApi(
            Build.VERSION.RELEASE,
            BuildConfig.VERSION_NAME,
            "https://api-next.kemsu.ru/".toHttpUrl(),
            coordinator = network,
            browser = BuildConfig.DEBUG,
            systemUserAgent = { EiosClientIdentity.androidUserAgent(context) },
            isOffline = { connectivity?.scheduleConnection()?.online == false }
        ),
        local = data,
        saveSession = data::saveSession,
        restoreStoredSession = ::restoreLocalSession,
        policy = policy,
        clock = clock
    )
    private val sessionLock = Mutex()
    private var restored = false
    init {
        // Remove the persisted bulk download job when upgrading from earlier builds.
        context.getSystemService(JobScheduler::class.java)?.cancel(901)
    }

    private suspend fun restoreLocalSession(): Session? = sessionLock.withLock {
        if (!restored) {
            repository.session = data.readSession()
            restored = true
        }
        repository.session
    }

    companion object {
        private var instance: ScheduleRuntime? = null

        @Synchronized
        fun get(context: Context): ScheduleRuntime =
            instance ?: ScheduleRuntime(context.applicationContext).also { instance = it }
    }
}
