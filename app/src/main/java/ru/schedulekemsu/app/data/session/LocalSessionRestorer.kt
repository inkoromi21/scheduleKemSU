package ru.schedulekemsu.app.data.session

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.schedulekemsu.app.RestoredLocalData
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.calendar.AcademicCalendarRepository
import ru.schedulekemsu.app.data.network.EiosAuthorizedClient
import ru.schedulekemsu.app.data.profile.ProfileRepository
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.settings.SettingsRepository
import ru.schedulekemsu.app.data.study.StudyRepository

/**
 * Ensures stored session restoration from disk executes at most once per process container.
 */
internal class StoredSessionReader(private val readFromStorage: suspend () -> Session?) {
  private val lock = Mutex()
  private var restored = false

  suspend fun readOnce(): Session? = lock.withLock {
    if (!restored) {
      val stored = readFromStorage()
      restored = true
      return stored
    }
    null
  }
}

/**
 * Coordinates startup restoration of local session, profile, subgroups, personal schedules,
 * and academic calendar across the separated repositories without placing restoration logic
 * inside [ru.schedulekemsu.app.di.AppContainer].
 */
internal class LocalSessionRestorer(
  private val authRepository: AuthRepository,
  private val authorizedClient: EiosAuthorizedClient,
  private val studyRepository: StudyRepository,
  private val profileRepository: ProfileRepository,
  private val calendarRepository: AcademicCalendarRepository,
  private val cacheStore: ScheduleCacheStore,
  private val settingsRepository: SettingsRepository,
) {
  suspend fun restoreLocalData(): RestoredLocalData? {
    val restoredSession = authRepository.restoreStoredSession() ?: return null
    val account = authorizedClient.currentAccount() ?: return null
    if (account.login != restoredSession.login ||
      account.role != restoredSession.role ||
      account.teacherName != restoredSession.teacherName ||
      !authorizedClient.isSameAccount(account)
    ) {
      return null
    }
    val start = cacheStore.capture()
    val restoredProfile = profileRepository.restoreLocalProfile(account)
    if (!authorizedClient.isSameAccount(account)) {
      return null
    }
    studyRepository.restoreOwnGroups(account)
    if (!authorizedClient.isSameAccount(account)) return null
    val calendar = calendarRepository.readLocalAcademicCalendar()
    if (!authorizedClient.isSameAccount(account)) return null
    val restored = RestoredLocalData(
      account = account,
      selectedSubgroups = settingsRepository.selectedSubgroups(),
      schedules = cacheStore.readLocalPersonalSchedules(account.login),
      academicPeriod = calendar.period,
      observedWeeks = calendar.observedWeeks,
      profile = restoredProfile,
    )
    if (!authorizedClient.isSameAccount(account)) {
      return null
    }
    if (!cacheStore.seedLocalCache(restored.schedules, calendar, start)) {
      return null
    }
    return restored.takeIf { authorizedClient.isSameAccount(account) }
  }
}
