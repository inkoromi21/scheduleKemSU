package ru.schedulekemsu.app

import kotlinx.coroutines.flow.Flow
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.network.EiosAuthorizedClient
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.profile.ProfileRepository
import ru.schedulekemsu.app.data.schedule.ScheduleRepository as DomainScheduleRepository

internal class ScheduleRepository(
    api: EiosApi,
  private val authRepository: AuthRepository,
  private val authorizedClient: EiosAuthorizedClient,
  private val requestGate: ScheduleRequestGate,
  private val scheduleRepository: DomainScheduleRepository,
  private val profileRepository: ProfileRepository,
  internal val directoryRepository: DirectoryRepository,
    private val local: LocalData? = null,
) {
    private val browser = api.browser
    val isBrowser: Boolean get() = browser
  val supportsPerWeekDownload: Boolean get() = scheduleRepository.supportsPerWeekDownload
  val authorization = authRepository.authorization
  val account = authRepository.account
  val profileStudyChanges: Flow<Int> = profileRepository.profileStudyChanges

  var session: Session?
    get() = authRepository.session
    set(value) {
      authRepository.session = value
    }

  suspend fun login(login: String, password: String) = authRepository.login(login, password)

    suspend fun confirm(login: String, code: String, password: String) =
    authRepository.confirm(login, code, password)

  suspend fun confirmRecovery(code: String) = authRepository.confirmRecovery(code)

  suspend fun requestRecoveryCode() = authRepository.requestRecoveryCode()

  suspend fun replacePassword(password: String) = authRepository.replacePassword(password)

  suspend fun cancelLogin() = authRepository.cancelLogin()

  suspend fun logout() = authRepository.logout()

    suspend fun cacheUsage(login: String): CacheUsage? {
    val account = authorizedClient.currentAccount()?.takeIf { it.login == login } ?: return null
        val usage = local?.cacheUsage(login) ?: return null
    return usage.takeIf { authorizedClient.isSameAccount(account) }
    }

    suspend fun clearCachedData(login: String) {
    val account = authorizedClient.currentAccount()
      ?.takeIf { it.login == login }
      ?: throw EiosSessionUnavailable()
    try {
      local?.clearCachedData(login)
      if (!authorizedClient.isSameAccount(account)) {
        throw EiosSessionUnavailable()
      }
    } finally {
      clearRepositoryCaches()
    }
    }

  suspend fun profileCache(stillCurrent: () -> Boolean = { true }): ProfileCache? =
    profileRepository.profileCache(stillCurrent)

  fun isPersonalScheduleFresh(cached: List<TimeTable>): Boolean =
    scheduleRepository.isPersonalScheduleFresh(cached)

  fun shouldRefreshPersonalSchedule(cached: List<TimeTable>, force: Boolean = false): Boolean =
    scheduleRepository.shouldRefreshPersonalSchedule(cached, force)

  fun shouldRefreshRelatedSchedule(table: TimeTable, force: Boolean = false): Boolean =
    scheduleRepository.shouldRefreshRelatedSchedule(table, force)

  fun shouldRefreshOnOpen(table: TimeTable, day: Int, calendar: LocalAcademicCalendar): Boolean =
    scheduleRepository.shouldRefreshOnOpen(table, day, calendar)

  suspend fun saveProfile(profile: UserProfile, stillCurrent: () -> Boolean = { true }) {
    profileRepository.saveProfile(profile, stillCurrent)
  }

  fun cachedProfile(): UserProfile? = profileRepository.cachedProfile()

  fun discardCachedProfile() {
    profileRepository.discardCachedProfile()
  }

  suspend fun readProfileStudies(login: String): List<ProfileStudy>? =
    profileRepository.readProfileStudies(login)

  suspend fun profile(
    previous: UserProfile?,
    refreshOwnGroups: Boolean,
    onPartFinished: (ProfileRequest) -> Unit,
    stillCurrent: () -> Boolean = { true },
    forceRefresh: Boolean = false,
    onPart: suspend (updated: UserProfile) -> Unit,
  ): UserProfile = profileRepository.profile(
    previous = previous,
    refreshOwnGroups = refreshOwnGroups,
    onPartFinished = onPartFinished,
    stillCurrent = stillCurrent,
    forceRefresh = forceRefresh,
    onPart = onPart,
  )

  private fun clearRepositoryCaches() {
    directoryRepository.clearMemoryCache()
    profileRepository.clearMemoryCache()
    scheduleRepository.clearMemoryCache()
    requestGate.resetScope()
  }

  suspend fun restoreSession() = authRepository.restoreSession()

    suspend fun restoreLocalData(): RestoredLocalData? {
    val restoredSession = authRepository.restoreStoredSession() ?: return null
    val account = authorizedClient.currentAccount() ?: return null
    if (account.login != restoredSession.login || !authorizedClient.isSameAccount(account)) {
      return null
    }
    val restoredProfile = profileRepository.restoreLocalProfile(account)
    val calendar = local?.cachedCalendar()
    val restored = RestoredLocalData(
      session = restoredSession,
      selectedSubgroups = local?.selectedSubgroups(account.login).orEmpty(),
      schedules = local?.readSchedules(account.login).orEmpty(),
      academicPeriod = calendar?.period,
      observedWeeks = calendar?.observedWeeks.orEmpty(),
      profile = restoredProfile,
    )
    if (!authorizedClient.isSameAccount(account)) {
      return null
    }
    return restored
    }

    suspend fun selectedSubgroups(): Map<Int, Int> {
    val account = authorizedClient.currentAccount() ?: return emptyMap()
        val selected = local?.selectedSubgroups(account.login).orEmpty()
    return selected.takeIf { authorizedClient.isSameAccount(account) }.orEmpty()
    }

    suspend fun saveSelectedSubgroup(groupId: Int, subgroupId: Int?): Map<Int, Int> {
    val account = authorizedClient.currentAccount() ?: throw EiosSessionUnavailable()
    if (!authorizedClient.isSameAccount(account)) {
      throw EiosSessionUnavailable()
    }
        val selected = local?.setSelectedSubgroup(account.login, groupId, subgroupId).orEmpty()
    if (!authorizedClient.isSameAccount(account)) {
      throw EiosSessionUnavailable()
    }
        return selected
    }

  suspend fun scheduleDirectory(kind: ScheduleKind): List<ScheduleDirectoryEntry> =
    directoryRepository.scheduleDirectory(kind)

  suspend fun relatedSchedules(
    name: String,
    kind: ScheduleKind,
    known: List<TimeTable>,
  ): List<Choice> = directoryRepository.relatedSchedules(name, kind, known)

  suspend fun mergeLocalSchedules(
    existing: List<TimeTable>,
    choices: suspend () -> List<Choice>,
  ): List<TimeTable> = scheduleRepository.mergeLocalSchedules(existing, choices)

  suspend fun refreshLocalSchedules(login: String, existing: List<TimeTable>): List<TimeTable> =
    scheduleRepository.refreshLocalSchedules(login, existing)

  suspend fun readOpenedSchedule(choice: Choice, existing: List<TimeTable>): TimeTable? =
    scheduleRepository.readOpenedSchedule(choice, existing)

  suspend fun saveSchedules(
    fresh: List<TimeTable>,
    stillCurrent: () -> Boolean = { true },
    canWrite: () -> Boolean = { true },
  ): List<TimeTable> = scheduleRepository.saveSchedules(fresh, stillCurrent, canWrite)

  suspend fun readLocalAcademicCalendar(): LocalAcademicCalendar =
    scheduleRepository.readLocalAcademicCalendar()

  suspend fun refreshSchedules(
    selected: Choice?,
    onUnavailable: (Choice, Exception) -> Unit = { _, _ -> },
    onTable: suspend (TimeTable) -> Unit = {},
    shouldContinue: () -> Boolean = { true },
  ): List<TimeTable> =
    scheduleRepository.refreshSchedules(selected, onUnavailable, onTable, shouldContinue)

  suspend fun synchronizeSchedules(
    cached: List<TimeTable>,
    stillCurrent: () -> Boolean,
    persist: suspend (List<TimeTable>, () -> Boolean) -> List<TimeTable>,
    onUnavailable: (Choice, Exception) -> Unit = { _, _ -> },
    onTable: suspend (TimeTable) -> Unit = {},
    onSemester: suspend (Choice) -> Unit = {},
  ): ScheduleSynchronization = scheduleRepository.synchronizeSchedules(
    cached = cached,
    stillCurrent = stillCurrent,
    persist = persist,
    onUnavailable = onUnavailable,
    onTable = onTable,
    onSemester = onSemester,
  )

  suspend fun readUniversitySchedule(choice: Choice): TimeTable? =
    scheduleRepository.readUniversitySchedule(choice)

  suspend fun loadRequestedSchedule(
    choice: Choice,
    knownPersonal: Boolean,
    selectedDay: Int? = null,
  ): TimeTable = scheduleRepository.loadRequestedSchedule(choice, knownPersonal, selectedDay)

  suspend fun loadMissingSemester(
    choice: Choice,
    cached: TimeTable?,
    preferredDay: Int? = null,
    onFirstTable: suspend (TimeTable) -> Unit = {},
  ): SemesterDownload =
    scheduleRepository.loadMissingSemester(choice, cached, preferredDay, onFirstTable)

  suspend fun loadScheduleDirectory(
    catalog: Catalog,
    onFirstGroups: suspend () -> Unit = {},
    force: Boolean = false,
    online: () -> Boolean = { true },
  ): Boolean = directoryRepository.loadScheduleDirectory(
    catalog = catalog,
    onFirstGroups = onFirstGroups,
    force = force,
    online = online,
  )

  fun partialGroups(): List<ScheduleDirectoryEntry> = directoryRepository.partialGroups()

  suspend fun catalog(catalog: Catalog, faculty: Int? = null): List<Choice> =
    if (catalog == Catalog.OWN) {
      profileRepository.loadOwnGroups()
    } else {
      directoryRepository.catalog(catalog, faculty)
    }

  suspend fun universityCalendar(): ScheduleCalendarData = scheduleRepository.universityCalendar()

  suspend fun load(
    choice: Choice,
    allowWeekFallback: Boolean = true,
    personal: Boolean = false,
    calendar: ScheduleCalendarData? = null,
    semesterWeekId: Int? = null,
    selectedDay: Int? = null,
  ): TimeTable = scheduleRepository.load(
    choice = choice,
    allowWeekFallback = allowWeekFallback,
    personal = personal,
    calendar = calendar,
    semesterWeekId = semesterWeekId,
    selectedDay = selectedDay,
  )
}
