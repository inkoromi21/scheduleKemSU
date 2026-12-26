package ru.schedulekemsu.app

import android.app.job.JobScheduler
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.local.AndroidPhotoCodec
import ru.schedulekemsu.app.data.network.EiosAuthorizedClient
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.network.SessionAuthorizedClient
import ru.schedulekemsu.app.data.profile.ProfileRepository
import ru.schedulekemsu.app.data.schedule.ScheduleRepository as DomainScheduleRepository
import ru.schedulekemsu.app.data.settings.AppearanceSettings
import ru.schedulekemsu.app.data.settings.SettingsRepository

internal class ScheduleRuntime private constructor(context: Context) {
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val appearance = AppearanceSettings(context.applicationContext)
    private val data = LocalData(context)
    val accountStorageContext get() = data.accountContext
    private val policy = NetworkPolicy()
    private val clock = SystemNetworkClock
    val network = NetworkCoordinator(policy, clock, PreferencesLimitStore(context))
  private val api = EiosApi(
    Build.VERSION.RELEASE,
    BuildConfig.VERSION_NAME,
    "https://api-next.kemsu.ru/".toHttpUrl(),
    coordinator = network,
    browser = BuildConfig.DEBUG,
    systemUserAgent = { EiosClientIdentity.androidUserAgent(context) },
    isOffline = { connectivity?.scheduleConnection()?.online == false },
  )
  private val sessionManager = EiosSessionManager(api, saveSession = data::saveSession)
  private val authorizedClient: EiosAuthorizedClient = SessionAuthorizedClient(sessionManager)
  private val requestGate = ScheduleRequestGate(
    authorizedClient = authorizedClient,
    clock = clock,
    browser = api.browser,
  )
    private val sessionLock = Mutex()
    private var restored = false
  val authRepository = AuthRepository(
    sessionManager = sessionManager,
    clearAccountStorage = data::clearAccount,
    readStoredSession = ::readStoredSessionOnce,
  )
  private val debugLog: (String) -> Unit = { message ->
    if (BuildConfig.DEBUG) {
      runCatching { android.util.Log.d("KemsuCheck", message) }
    }
  }
  val directoryRepository = DirectoryRepository(
    authorizedClient = authorizedClient,
    requestGate = requestGate,
    authorization = authRepository.authorization,
    directoryPause = api::paused,
    local = data,
    policy = policy,
    clock = clock,
    browser = api.browser,
    diagnosticLog = debugLog,
  )
  val profileRepository = ProfileRepository(
    authorizedClient = authorizedClient,
    requestGate = requestGate,
    authorization = authRepository.authorization,
    local = data,
    policy = policy,
    clock = clock,
    browser = api.browser,
    photoCodec = AndroidPhotoCodec,
    onSemesterChanged = { scheduleRepository.invalidateSemesterCalendar() },
    verboseDiagnostics = BuildConfig.DEBUG,
  )
  val scheduleRepository: DomainScheduleRepository = DomainScheduleRepository(
    authorizedClient = authorizedClient,
    requestGate = requestGate,
    local = data,
    policy = policy,
    clock = clock,
    loadCatalog = { catalog ->
      if (catalog == Catalog.OWN) {
        profileRepository.loadOwnGroups()
      } else {
        directoryRepository.catalog(catalog)
      }
    },
    readOwnGroups = profileRepository::currentOwnGroups,
    diagnosticLog = debugLog,
  )
  val settingsRepository = SettingsRepository(
    authorizedClient = authorizedClient,
    appearanceStore = appearance,
    local = data,
    clearMemoryCaches = {
      directoryRepository.clearMemoryCache()
      profileRepository.clearMemoryCache()
      scheduleRepository.clearMemoryCache()
      requestGate.resetScope()
    },
  )
  val repository = ScheduleRepository(
    api = api,
    authRepository = authRepository,
    authorizedClient = authorizedClient,
    scheduleRepository = scheduleRepository,
    profileRepository = profileRepository,
    directoryRepository = directoryRepository,
    settingsRepository = settingsRepository,
    local = data,
  ).also {
    authRepository.addSessionChangeListener(requestGate::onSessionChanged)
    authRepository.addSessionChangeListener(directoryRepository::onSessionChanged)
    authRepository.addSessionChangeListener(profileRepository::onSessionChanged)
    authRepository.addSessionChangeListener(scheduleRepository::onSessionChanged)
  }
    init {
        // Remove the persisted bulk download job when upgrading from earlier builds.
        context.getSystemService(JobScheduler::class.java)?.cancel(901)
    }

  private suspend fun readStoredSessionOnce(): Session? = sessionLock.withLock {
    if (!restored) {
      val stored = data.readSession()
      restored = true
      return stored
    }
    null
  }

    companion object {
        private var instance: ScheduleRuntime? = null

        @Synchronized
        fun get(context: Context): ScheduleRuntime =
            instance ?: ScheduleRuntime(context.applicationContext).also { instance = it }
    }
}
