package ru.schedulekemsu.app

import kotlin.time.TimeSource
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.auth.LocalSessionRestorer
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.local.AndroidPhotoCodec
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.network.SessionAuthorizedClient
import ru.schedulekemsu.app.data.profile.PhotoCodec
import ru.schedulekemsu.app.data.profile.ProfileRepository
import ru.schedulekemsu.app.data.schedule.ScheduleRepository as DomainScheduleRepository
import ru.schedulekemsu.app.data.settings.SettingsRepository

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
  lateinit var domainScheduleRepository: DomainScheduleRepository
  val profileRepository = ProfileRepository(
    authorizedClient = authorizedClient,
    requestGate = requestGate,
    authorization = authRepository.authorization,
    local = local,
    policy = policy,
    clock = clock,
    browser = api.browser,
    photoCodec = photoCodec,
    onSemesterChanged = { domainScheduleRepository.invalidateSemesterCalendar() },
  )
  domainScheduleRepository = DomainScheduleRepository(
    authorizedClient = authorizedClient,
    requestGate = requestGate,
    local = local,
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
  )
  val settingsRepository = SettingsRepository(
    authorizedClient = authorizedClient,
    local = local,
    clearMemoryCaches = {
      directoryRepository.clearMemoryCache()
      profileRepository.clearMemoryCache()
      domainScheduleRepository.clearMemoryCache()
      requestGate.resetScope()
    },
  )
  val localSessionRestorer = LocalSessionRestorer(
    authRepository = authRepository,
    authorizedClient = authorizedClient,
    profileRepository = profileRepository,
    scheduleRepository = domainScheduleRepository,
    settingsRepository = settingsRepository,
  )
  val facade = ScheduleRepository(
    api = api,
    authRepository = authRepository,
    scheduleRepository = domainScheduleRepository,
    profileRepository = profileRepository,
    directoryRepository = directoryRepository,
    settingsRepository = settingsRepository,
    localSessionRestorer = localSessionRestorer,
  )
  authRepository.addSessionChangeListener(requestGate::onSessionChanged)
  authRepository.addSessionChangeListener(directoryRepository::onSessionChanged)
  authRepository.addSessionChangeListener(profileRepository::onSessionChanged)
  authRepository.addSessionChangeListener(domainScheduleRepository::onSessionChanged)
  return facade
}
