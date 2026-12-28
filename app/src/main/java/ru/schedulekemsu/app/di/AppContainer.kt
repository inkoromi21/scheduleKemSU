package ru.schedulekemsu.app.di

import android.app.job.JobScheduler
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import ru.schedulekemsu.app.BuildConfig
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosClientIdentity
import ru.schedulekemsu.app.EiosSessionManager
import ru.schedulekemsu.app.LocalData
import ru.schedulekemsu.app.NetworkClock
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.PreferencesLimitStore
import ru.schedulekemsu.app.ScheduleNavigationTarget
import ru.schedulekemsu.app.ScheduleViewModel
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.SystemNetworkClock
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.auth.LocalSessionRestorer
import ru.schedulekemsu.app.data.auth.StoredSessionReader
import ru.schedulekemsu.app.data.calendar.AcademicCalendarRepository
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.local.AndroidPhotoCodec
import ru.schedulekemsu.app.data.network.AndroidNetworkStatusProvider
import ru.schedulekemsu.app.data.network.EiosAuthorizedClient
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.network.SessionAuthorizedClient
import ru.schedulekemsu.app.data.profile.PhotoCodec
import ru.schedulekemsu.app.data.profile.ProfileRepository
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.schedule.external.ExternalScheduleRepository
import ru.schedulekemsu.app.data.schedule.load.ScheduleTableLoader
import ru.schedulekemsu.app.data.schedule.own.OwnScheduleRepository
import ru.schedulekemsu.app.data.schedule.sync.SemesterSynchronizer
import ru.schedulekemsu.app.data.settings.AppearanceSettings
import ru.schedulekemsu.app.data.settings.AppearanceStore
import ru.schedulekemsu.app.data.settings.InMemoryAppearanceStore
import ru.schedulekemsu.app.data.settings.LocalDataSettingsStorage
import ru.schedulekemsu.app.data.settings.SettingsRepository
import ru.schedulekemsu.app.data.settings.SettingsStorage
import ru.schedulekemsu.app.data.study.StudyRepository
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.presentation.auth.AuthViewModel
import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
import ru.schedulekemsu.app.presentation.schedule.external.ExternalScheduleViewModel
import ru.schedulekemsu.app.presentation.schedule.operation.OwnedJobRegistry
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleOperations
import ru.schedulekemsu.app.presentation.search.SearchViewModel
import ru.schedulekemsu.app.presentation.session.AppSessionViewModel
import ru.schedulekemsu.app.presentation.settings.SettingsViewModel

/**
 * Single process-level composition root creating and wiring shared infrastructure
 * and eight repositories via explicit manual constructor injection.
 */
internal class AppContainer internal constructor(
  val policy: NetworkPolicy,
  val clock: NetworkClock,
  val network: NetworkCoordinator,
  val networkStatus: NetworkStatusProvider,
  val api: EiosApi,
  val localData: LocalData? = null,
  appearanceStore: AppearanceStore = InMemoryAppearanceStore(),
  settingsStorage: SettingsStorage? = localData?.let(::LocalDataSettingsStorage),
  photoCodec: PhotoCodec = AndroidPhotoCodec,
  readStoredSession: suspend () -> Session? = { localData?.readSession() },
  clearAccountStorage: suspend () -> Unit = { localData?.clearAccount() },
  saveSession: suspend (Session) -> Unit = { session -> localData?.saveSession(session) },
  verboseDiagnostics: Boolean = false,
  private val diagnosticLog: (String) -> Unit = {},
  private val containerScope: CoroutineScope? = null,
  private val viewModelScopeFactory: (() -> CoroutineScope)? = null,
) {
  val sessionManager = EiosSessionManager(api = api, saveSession = saveSession)
  val authorizedClient: EiosAuthorizedClient = SessionAuthorizedClient(sessionManager)
  val requestGate = ScheduleRequestGate(
    authorizedClient = authorizedClient,
    clock = clock,
    browser = api.browser,
  )
  private val storedSessionReader = StoredSessionReader(readStoredSession)

  val authRepository = AuthRepository(
    sessionManager = sessionManager,
    clearAccountStorage = clearAccountStorage,
    readStoredSession = storedSessionReader::readOnce,
  )
  val directoryRepository = DirectoryRepository(
    authorizedClient = authorizedClient,
    requestGate = requestGate,
    authorization = authRepository.authorization,
    directoryPause = api::paused,
    local = localData,
    policy = policy,
    clock = clock,
    browser = api.browser,
    diagnosticLog = diagnosticLog,
  )
  val cacheStore = ScheduleCacheStore(authorizedClient, localData)
  val calendarRepository = AcademicCalendarRepository(
    authorizedClient,
    requestGate,
    cacheStore,
    clock,
  )
  val studyRepository: StudyRepository
  val profileRepository: ProfileRepository
  val ownScheduleRepository: OwnScheduleRepository
  val externalScheduleRepository: ExternalScheduleRepository

  init {
    studyRepository = StudyRepository(
      authorizedClient = authorizedClient,
      requestGate = requestGate,
      local = localData,
      onSemesterChanged = calendarRepository::invalidateSemesterCalendar,
    )
    profileRepository = ProfileRepository(
      authorizedClient = authorizedClient,
      studyRepository = studyRepository,
      authorization = authRepository.authorization,
      local = localData,
      policy = policy,
      clock = clock,
      browser = api.browser,
      photoCodec = photoCodec,
      verboseDiagnostics = verboseDiagnostics,
    )
    val tableLoader = ScheduleTableLoader(
      authorizedClient = authorizedClient,
      requestGate = requestGate,
      calendarRepository = calendarRepository,
      studyRepository = studyRepository,
      isPersonal = cacheStore::isPersonal,
      clock = clock,
      diagnosticLog = diagnosticLog,
    )
    val semesterSynchronizer = SemesterSynchronizer(
      requestGate = requestGate,
      cacheStore = cacheStore,
      calendarRepository = calendarRepository,
      tableLoader = tableLoader,
      clock = clock,
    )
    ownScheduleRepository = OwnScheduleRepository(
      authorizedClient = authorizedClient,
      studyRepository = studyRepository,
      directoryRepository = directoryRepository,
      requestGate = requestGate,
      cacheStore = cacheStore,
      tableLoader = tableLoader,
      semesterSynchronizer = semesterSynchronizer,
      policy = policy,
      clock = clock,
    )
    externalScheduleRepository = ExternalScheduleRepository(
      requestGate = requestGate,
      cacheStore = cacheStore,
      tableLoader = tableLoader,
      semesterSynchronizer = semesterSynchronizer,
      policy = policy,
      clock = clock,
    )
    authRepository.addSessionChangeListener(requestGate::onSessionChanged)
    authRepository.addSessionChangeListener(directoryRepository::onSessionChanged)
    authRepository.addSessionChangeListener(studyRepository::onSessionChanged)
    authRepository.addSessionChangeListener(profileRepository::onSessionChanged)
    authRepository.addSessionChangeListener(cacheStore::onSessionChanged)
  }

  val settingsRepository = SettingsRepository(
    cacheStore = cacheStore,
    authorizedClient = authorizedClient,
    appearanceStore = appearanceStore,
    storage = settingsStorage,
    clearMemoryCaches = {
      directoryRepository.clearMemoryCache()
      studyRepository.clearMemoryCache()
      profileRepository.clearMemoryCache()
      cacheStore.clearMemoryCache()
      requestGate.resetScope()
    },
  ).also { repository ->
    authRepository.addSessionChangeListener(repository::onSessionChanged)
  }

  val scheduleOperations = ScheduleOperations(
    registry = OwnedJobRegistry(),
    currentAccount = authRepository::currentAccount,
    cacheGeneration = {
      settingsRepository.cacheClearState.value.let { if (it.clearing) null else it.generation }
    },
  )

  val localSessionRestorer = LocalSessionRestorer(
    calendarRepository = calendarRepository,
    authRepository = authRepository,
    authorizedClient = authorizedClient,
    studyRepository = studyRepository,
    profileRepository = profileRepository,
    cacheStore = cacheStore,
    settingsRepository = settingsRepository,
  )

  val accountStorageContext: CoroutineContext
    get() = localData?.accountContext ?: EmptyCoroutineContext

  val authViewModelFactory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <Model : ViewModel> create(modelClass: Class<Model>): Model {
      require(modelClass.isAssignableFrom(AuthViewModel::class.java)) {
        "Unsupported ViewModel class: ${modelClass.name}"
      }
      val injectedScope = viewModelScopeFactory?.invoke()
      val viewModel = if (injectedScope != null) {
        AuthViewModel(
          authRepository = authRepository,
          networkStatus = networkStatus,
          coroutineScope = injectedScope,
        )
      } else {
        AuthViewModel(
          authRepository = authRepository,
          networkStatus = networkStatus,
        )
      }
      return viewModel as Model
    }
  }

  val profileViewModelFactory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <Model : ViewModel> create(modelClass: Class<Model>): Model {
      require(modelClass.isAssignableFrom(ProfileViewModel::class.java)) {
        "Unsupported ViewModel class: ${modelClass.name}"
      }
      val injectedScope = viewModelScopeFactory?.invoke()
      val viewModel = if (injectedScope != null) {
        ProfileViewModel(
          studyRepository = studyRepository,
          profileRepository = profileRepository,
          authRepository = authRepository,
          settingsRepository = settingsRepository,
          scheduleCache = cacheStore.localCache,
          network = network,
          networkStatus = networkStatus,
          accountStorageContextProvider = { accountStorageContext },
          coroutineScope = injectedScope,
        )
      } else {
        ProfileViewModel(
          studyRepository = studyRepository,
          profileRepository = profileRepository,
          authRepository = authRepository,
          settingsRepository = settingsRepository,
          scheduleCache = cacheStore.localCache,
          network = network,
          networkStatus = networkStatus,
          accountStorageContextProvider = { accountStorageContext },
        )
      }
      return viewModel as Model
    }
  }

  val searchViewModelFactory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <Model : ViewModel> create(modelClass: Class<Model>): Model {
      require(modelClass.isAssignableFrom(SearchViewModel::class.java)) {
        "Unsupported ViewModel class: ${modelClass.name}"
      }
      val injectedScope = viewModelScopeFactory?.invoke()
      val viewModel = if (injectedScope != null) {
        SearchViewModel(
          directoryRepository = directoryRepository,
          authRepository = authRepository,
          network = network,
          networkStatus = networkStatus,
          cacheClearState = settingsRepository.cacheClearState,
          accountStorageContextProvider = { accountStorageContext },
          coroutineScope = injectedScope,
        )
      } else {
        SearchViewModel(
          directoryRepository = directoryRepository,
          authRepository = authRepository,
          network = network,
          networkStatus = networkStatus,
          cacheClearState = settingsRepository.cacheClearState,
          accountStorageContextProvider = { accountStorageContext },
        )
      }
      return viewModel as Model
    }
  }

  val settingsViewModelFactory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <Model : ViewModel> create(modelClass: Class<Model>): Model {
      require(modelClass.isAssignableFrom(SettingsViewModel::class.java)) {
        "Unsupported ViewModel class: ${modelClass.name}"
      }
      val injectedScope = viewModelScopeFactory?.invoke()
      val viewModel = if (injectedScope != null) {
        SettingsViewModel(
          settingsRepository = settingsRepository,
          authRepository = authRepository,
          accountStorageContextProvider = { accountStorageContext },
          coroutineScope = injectedScope,
        )
      } else {
        SettingsViewModel(
          settingsRepository = settingsRepository,
          authRepository = authRepository,
          accountStorageContextProvider = { accountStorageContext },
        )
      }
      return viewModel as Model
    }
  }

  val appSessionViewModelFactory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      require(modelClass.isAssignableFrom(AppSessionViewModel::class.java)) {
        "Unsupported ViewModel class: ${modelClass.name}"
      }
      val scope = viewModelScopeFactory?.invoke()
      return if (scope == null) {
        AppSessionViewModel(
          authRepository,
          localSessionRestorer,
          settingsRepository,
          cacheStore,
          scheduleOperations,
        )
      } else {
        AppSessionViewModel(
          authRepository,
          localSessionRestorer,
          settingsRepository,
          cacheStore,
          scheduleOperations,
          scope,
        )
      } as T
    }
  }

  fun externalScheduleViewModelFactory(
    target: ScheduleNavigationTarget,
    account: AccountIdentity,
    savedState: SavedStateHandle,
  ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      require(modelClass == ExternalScheduleViewModel::class.java)
      return ExternalScheduleViewModel(
        target, account, savedState, scheduleOperations, authRepository, externalScheduleRepository,
        cacheStore, directoryRepository, settingsRepository, networkStatus, {
          accountStorageContext
        },
        diagnosticLog, viewModelScopeFactory?.invoke(),
      ) as T
    }
  }

  val scheduleViewModelFactory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      require(modelClass.isAssignableFrom(ScheduleViewModel::class.java)) {
        "Unsupported ViewModel class: ${modelClass.name}"
      }
      val injectedScope = viewModelScopeFactory?.invoke()
      val viewModel = if (injectedScope != null) {
        ScheduleViewModel(
          scheduleOperations = scheduleOperations,
          cacheStore = cacheStore,
          authRepository = authRepository,
          ownScheduleRepository = ownScheduleRepository,
          externalScheduleRepository = externalScheduleRepository,
          directoryRepository = directoryRepository,
          settingsRepository = settingsRepository,
          networkStatus = networkStatus,
          accountStorageContextProvider = { accountStorageContext },
          diagnosticLog = diagnosticLog,
          coroutineScope = injectedScope,
        )
      } else {
        ScheduleViewModel(
          scheduleOperations = scheduleOperations,
          cacheStore = cacheStore,
          authRepository = authRepository,
          ownScheduleRepository = ownScheduleRepository,
          externalScheduleRepository = externalScheduleRepository,
          directoryRepository = directoryRepository,
          settingsRepository = settingsRepository,
          networkStatus = networkStatus,
          accountStorageContextProvider = { accountStorageContext },
          diagnosticLog = diagnosticLog,
        )
      }
      return viewModel as T
    }
  }

  suspend fun close() {
    scheduleOperations.revokeAll()
    containerScope?.cancel()
    api.close()
    localData?.close()
  }

  companion object {
    private const val EIOS_BASE_URL = "https://api-next.kemsu.ru/"
    private const val LEGACY_BULK_JOB_ID = 901

    fun create(context: Context): AppContainer {
      val appContext = context.applicationContext
      // Remove the persisted bulk download job when upgrading from earlier builds.
      appContext.getSystemService(JobScheduler::class.java)?.cancel(LEGACY_BULK_JOB_ID)

      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      val policy = NetworkPolicy()
      val clock = SystemNetworkClock
      val network = NetworkCoordinator(policy, clock, PreferencesLimitStore(appContext))
      val networkStatus = AndroidNetworkStatusProvider(appContext, scope)
      val api = EiosApi(
        androidVersion = Build.VERSION.RELEASE,
        version = BuildConfig.VERSION_NAME,
        baseUrl = EIOS_BASE_URL,
        coordinator = network,
        browser = BuildConfig.DEBUG,
        systemUserAgent = { EiosClientIdentity.androidUserAgent(appContext) },
        isOffline = { !networkStatus.current().online },
      )
      val localData = LocalData(appContext)
      val appearance = AppearanceSettings(appContext)
      val diagnosticLog: (String) -> Unit = { message ->
        if (BuildConfig.DEBUG) {
          runCatching { Log.d("KemsuCheck", message) }
        }
      }
      return AppContainer(
        policy = policy,
        clock = clock,
        network = network,
        networkStatus = networkStatus,
        api = api,
        localData = localData,
        appearanceStore = appearance,
        photoCodec = AndroidPhotoCodec,
        verboseDiagnostics = BuildConfig.DEBUG,
        diagnosticLog = diagnosticLog,
        containerScope = scope,
      )
    }
  }
}
