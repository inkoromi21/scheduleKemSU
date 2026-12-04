package ru.schedulekemsu.app

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl

internal class ScheduleRuntime private constructor(context: Context) {
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val data = LocalData(context)
    val repository = ScheduleRepository(
        EiosApi(
            Build.VERSION.RELEASE,
            BuildConfig.VERSION_NAME,
            "https://api-next.kemsu.ru/".toHttpUrl(),
            isOffline = { connectivity?.scheduleConnection()?.online == false }
        ),
        local = data,
        saveSession = data::saveSession
    )
    val universityJobs = UniversityJobs(context)
    private val priority = MutableStateFlow(0)
    private val sessionLock = Mutex()
    private var restored = false
    var universitySyncAllowed = true
        private set
    var authorizationRevision = 0L
        private set

    suspend fun restoreLocalSession(): Session? = sessionLock.withLock {
        if (!restored) {
            repository.session = data.readSession()
            restored = true
        }
        repository.session
    }

    fun beginPriority() = priority.update { it + 1 }
    fun endPriority() = priority.update { it - 1 }
    suspend fun awaitPriority() { priority.first { it == 0 } }

    fun enableUniversitySync(authRecovered: Boolean = false) {
        universitySyncAllowed = true
        if (authRecovered) authorizationRevision++
        universityJobs.ensure(authRecovered)
    }

    fun cancelUniversitySync() {
        universitySyncAllowed = false
        universityJobs.cancel()
    }

    companion object {
        private var instance: ScheduleRuntime? = null

        @Synchronized
        fun get(context: Context): ScheduleRuntime =
            instance ?: ScheduleRuntime(context.applicationContext).also { instance = it }
    }
}
