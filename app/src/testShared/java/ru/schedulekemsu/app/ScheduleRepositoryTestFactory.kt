package ru.schedulekemsu.app

import kotlin.time.TimeSource
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.auth.LocalSessionRestorer
import ru.schedulekemsu.app.data.calendar.AcademicCalendarRepository
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.local.AndroidPhotoCodec
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.network.SessionAuthorizedClient
import ru.schedulekemsu.app.data.profile.PhotoCodec
import ru.schedulekemsu.app.data.profile.ProfileRepository
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.schedule.external.ExternalScheduleRepository
import ru.schedulekemsu.app.data.schedule.load.ScheduleTableLoader
import ru.schedulekemsu.app.data.schedule.own.OwnScheduleRepository
import ru.schedulekemsu.app.data.schedule.sync.SemesterSynchronizer
import ru.schedulekemsu.app.data.settings.SettingsRepository
import ru.schedulekemsu.app.data.study.StudyRepository

/** The fixture owns the supplied API and storage. All references belong to one test graph. */
internal class ScheduleRepositoryTestGraph(
  val api: EiosApi,
  val sessionManager: EiosSessionManager,
  val authorizedClient: SessionAuthorizedClient,
  val requestGate: ScheduleRequestGate,
  val authRepository: AuthRepository,
  val calendarRepository: AcademicCalendarRepository,
  val cacheStore: ScheduleCacheStore,
  val ownScheduleRepository: OwnScheduleRepository,
  val externalScheduleRepository: ExternalScheduleRepository,
  val tableLoader: ScheduleTableLoader,
  val semesterSynchronizer: SemesterSynchronizer,
  val studyRepository: StudyRepository,
  val profileRepository: ProfileRepository,
  val directoryRepository: DirectoryRepository,
  val settingsRepository: SettingsRepository,
  val localSessionRestorer: LocalSessionRestorer,
)

internal fun scheduleRepositoryTestGraph(
  api: EiosApi,
  local: LocalData? = null,
  saveSession: suspend (Session) -> Unit = {},
  authClock: TimeSource = TimeSource.Monotonic,
  restoreStoredSession: suspend () -> Session? = { null },
  policy: NetworkPolicy = NetworkPolicy(),
  clock: NetworkClock = SystemNetworkClock,
  photoCodec: PhotoCodec = AndroidPhotoCodec,
): ScheduleRepositoryTestGraph {
  val sessionManager = EiosSessionManager(api, authClock, saveSession)
  val authRepository = AuthRepository(
    sessionManager = sessionManager,
    clearAccountStorage = { local?.clearAccount() },
    readStoredSession = restoreStoredSession,
  )
  val authorizedClient = SessionAuthorizedClient(sessionManager)
  val requestGate = ScheduleRequestGate(
    authorizedClient = authorizedClient,
    clock = clock,
    browser = api.browser,
  )
  val directoryRepository = DirectoryRepository(
    authorizedClient = authorizedClient,
    requestGate = requestGate,
    authorization = authRepository.authorization,
    directoryPause = api::paused,
    local = local,
    policy = policy,
    clock = clock,
    browser = api.browser,
  )
  val cacheStore = ScheduleCacheStore(authorizedClient, local)
  val calendarRepository = AcademicCalendarRepository(
    authorizedClient,
    requestGate,
    cacheStore,
    clock,
  )
  val studyRepository = StudyRepository(
    authorizedClient = authorizedClient,
    requestGate = requestGate,
    local = local,
    onSemesterChanged = calendarRepository::invalidateSemesterCalendar,
  )
  val profileRepository = ProfileRepository(
    authorizedClient = authorizedClient,
    studyRepository = studyRepository,
    authorization = authRepository.authorization,
    local = local,
    policy = policy,
    clock = clock,
    browser = api.browser,
    photoCodec = photoCodec,
  )
  val tableLoader = ScheduleTableLoader(
    authorizedClient = authorizedClient,
    requestGate = requestGate,
    calendarRepository = calendarRepository,
    studyRepository = studyRepository,
    isPersonal = cacheStore::isPersonal,
    clock = clock,
  )
  val semesterSynchronizer = SemesterSynchronizer(
    requestGate = requestGate,
    cacheStore = cacheStore,
    calendarRepository = calendarRepository,
    tableLoader = tableLoader,
    clock = clock,
  )
  val ownScheduleRepository = OwnScheduleRepository(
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
  val externalScheduleRepository = ExternalScheduleRepository(
    requestGate = requestGate,
    cacheStore = cacheStore,
    tableLoader = tableLoader,
    semesterSynchronizer = semesterSynchronizer,
    policy = policy,
    clock = clock,
  )
  val settingsRepository = SettingsRepository(
    cacheStore = cacheStore,
    authorizedClient = authorizedClient,
    local = local,
    clearMemoryCaches = {
      directoryRepository.clearMemoryCache()
      studyRepository.clearMemoryCache()
      profileRepository.clearMemoryCache()
      cacheStore.clearMemoryCache()
      requestGate.resetScope()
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
  // Keep the original four listeners. AppContainer also registers SettingsRepository.
  authRepository.addSessionChangeListener(requestGate::onSessionChanged)
  authRepository.addSessionChangeListener(directoryRepository::onSessionChanged)
  authRepository.addSessionChangeListener(studyRepository::onSessionChanged)
  authRepository.addSessionChangeListener(profileRepository::onSessionChanged)
  authRepository.addSessionChangeListener(cacheStore::onSessionChanged)
  return ScheduleRepositoryTestGraph(
    calendarRepository = calendarRepository,
    cacheStore = cacheStore,
    api = api,
    sessionManager = sessionManager,
    authorizedClient = authorizedClient,
    requestGate = requestGate,
    authRepository = authRepository,
    ownScheduleRepository = ownScheduleRepository,
    externalScheduleRepository = externalScheduleRepository,
    tableLoader = tableLoader,
    semesterSynchronizer = semesterSynchronizer,
    studyRepository = studyRepository,
    profileRepository = profileRepository,
    directoryRepository = directoryRepository,
    settingsRepository = settingsRepository,
    localSessionRestorer = localSessionRestorer,
  )
}

// Keep the legacy entry point until the last facade consumers migrate in I.3a.15.
internal fun scheduleRepository(
  api: EiosApi,
  local: LocalData? = null,
  saveSession: suspend (Session) -> Unit = {},
  authClock: TimeSource = TimeSource.Monotonic,
  restoreStoredSession: suspend () -> Session? = { null },
  policy: NetworkPolicy = NetworkPolicy(),
  clock: NetworkClock = SystemNetworkClock,
  photoCodec: PhotoCodec = AndroidPhotoCodec,
): ScheduleRepository {
  val graph = scheduleRepositoryTestGraph(
    api = api,
    local = local,
    saveSession = saveSession,
    authClock = authClock,
    restoreStoredSession = restoreStoredSession,
    policy = policy,
    clock = clock,
    photoCodec = photoCodec,
  )
  return ScheduleRepository(
    api = graph.api,
    authRepository = graph.authRepository,
    ownScheduleRepository = graph.ownScheduleRepository,
    externalScheduleRepository = graph.externalScheduleRepository,
    cacheStore = graph.cacheStore,
    calendarRepository = graph.calendarRepository,
    tableLoader = graph.tableLoader,
    semesterSynchronizer = graph.semesterSynchronizer,
    studyRepository = graph.studyRepository,
    profileRepository = graph.profileRepository,
    directoryRepository = graph.directoryRepository,
    settingsRepository = graph.settingsRepository,
    localSessionRestorer = graph.localSessionRestorer,
  )
}
