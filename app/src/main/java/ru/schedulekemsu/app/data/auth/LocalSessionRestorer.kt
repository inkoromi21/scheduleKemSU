package ru.schedulekemsu.app.data.auth

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.schedulekemsu.app.RestoredLocalData
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.data.network.EiosAuthorizedClient
import ru.schedulekemsu.app.data.profile.ProfileRepository
import ru.schedulekemsu.app.data.schedule.ScheduleRepository as DomainScheduleRepository
import ru.schedulekemsu.app.data.settings.SettingsRepository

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
  private val profileRepository: ProfileRepository,
  private val scheduleRepository: DomainScheduleRepository,
  private val settingsRepository: SettingsRepository,
) {
  suspend fun restoreLocalData(): RestoredLocalData? {
    val restoredSession = authRepository.restoreStoredSession() ?: return null
    val account = authorizedClient.currentAccount() ?: return null
    if (account.login != restoredSession.login || !authorizedClient.isSameAccount(account)) {
      return null
    }
    val restoredProfile = profileRepository.restoreLocalProfile(account)
    val calendar = scheduleRepository.readLocalAcademicCalendar()
    val restored = RestoredLocalData(
      session = restoredSession,
      selectedSubgroups = settingsRepository.selectedSubgroups(),
      schedules = scheduleRepository.readLocalPersonalSchedules(account.login),
      academicPeriod = calendar.period,
      observedWeeks = calendar.observedWeeks,
      profile = restoredProfile,
    )
    if (!authorizedClient.isSameAccount(account)) {
      return null
    }
    scheduleRepository.seedLocalCache(restored.schedules, calendar)
    return restored
  }
}
