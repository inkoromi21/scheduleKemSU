package ru.schedulekemsu.app.ui.state

import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.CacheUsage
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.EiosAuthState
import ru.schedulekemsu.app.ProfileRequest
import ru.schedulekemsu.app.ProfileStudy
import ru.schedulekemsu.app.ScheduleDirectoryEntry
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.UserProfile
import ru.schedulekemsu.app.presentation.schedule.ScheduleUiState
import ru.schedulekemsu.app.ui.design.AppThemeMode
import ru.schedulekemsu.app.ui.schedule.ScheduleSearchCategory

internal data class AppUiState(
  val ready: Boolean,
  val hasSession: Boolean,
  val logoutPending: Boolean,
  val preparingSchedule: Boolean,
  val authStorageUnavailable: Boolean,
  val sessionBusy: Boolean = false,
  val sessionMessage: String? = null,
)

internal data class SearchUiState(
    val directories: Map<Catalog, List<ScheduleDirectoryEntry>>,
    val directoryLoading: Set<Catalog>,
    val directoryErrors: Map<Catalog, String>,
    val query: String,
    val category: ScheduleSearchCategory,
    val offline: Boolean,
    val authorization: EiosAuthState
)

internal data class ProfileUiState(
    val profile: UserProfile?,
    val profileStudies: List<ProfileStudy>?,
    val profileStudiesLoading: Boolean,
    val profileLoading: Boolean,
    val profileCacheReading: Boolean,
    val pendingProfileParts: Set<ProfileRequest>,
    val profileMessage: String?,
    val profileRetryable: Boolean,
    val accountType: AccountType?,
    val authorization: EiosAuthState,
    val cacheClearing: Boolean,
    val logoutPending: Boolean,
    val personalSyncActive: Boolean,
    val offline: Boolean,
    val directoryLoading: Set<Catalog>,
    val personalSchedules: List<TimeTable>,
    val savedSubgroups: Map<Int, Int>,
    val subgroupWrites: Set<Int>,
    val subgroupMessage: String?,
    val themeMode: AppThemeMode,
    val themeMessage: String?,
    val busy: Boolean
)

internal data class CacheSettingsUiState(
    val profile: UserProfile?,
    val saved: List<TimeTable>,
    val cacheUsage: CacheUsage?,
    val cacheUsageLoading: Boolean,
    val cacheClearing: Boolean,
    val cacheMessage: String?,
    val busy: Boolean,
    val logoutPending: Boolean
)

internal fun ScreenState.toAppUiState() = AppUiState(
  ready = ready,
  hasSession = hasSession,
  logoutPending = logoutPending,
  preparingSchedule = preparingSchedule,
  authStorageUnavailable = authStorageUnavailable,
  sessionBusy = busy,
  sessionMessage = message,
)

internal fun ScreenState.toScheduleUiState() = ScheduleUiState(
    hasSession = hasSession,
    busy = busy,
    logoutPending = logoutPending,
    cacheClearing = cacheClearing,
    accountType = accountType,
    teacherName = teacherName,
    section = section,
    message = message,
    scheduleSearchVisible = scheduleSearchVisible,
  selectedDay = selectedDay,
    schedule = schedule,
    saved = saved,
    authorization = authorization,
    preparingSchedule = preparingSchedule,
    personalSyncActive = personalSyncActive,
    personalScheduleError = personalScheduleError,
    openedSchedule = openedSchedule,
    scheduleVisit = scheduleVisit,
    scheduleHistory = scheduleHistory,
    academicPeriod = academicPeriod,
    observedWeeks = observedWeeks,
    refreshMessages = refreshMessages, dayMessages = dayMessages,
    refreshErrors = refreshErrors,
    manualRefreshes = manualRefreshes,
    openingSchedules = openingSchedules,
    dayLoadFailures = dayLoadFailures,
    dayLoads = dayLoads,
    offline = offline,
    partialScheduleUpdate = partialScheduleUpdate,
    subgroupWrites = subgroupWrites,
    subgroupMessage = subgroupMessage,
    savedSubgroups = savedSubgroups
)

internal fun ScreenState.toSearchUiState() = SearchUiState(
    directories = directories,
    directoryLoading = directoryLoading,
    directoryErrors = directoryErrors,
    query = scheduleSearchQuery,
    category = scheduleSearchCategory,
    offline = offline,
    authorization = authorization
)

internal fun ScreenState.toProfileUiState() = ProfileUiState(
    profile = profile,
    profileStudies = profileStudies,
    profileStudiesLoading = profileStudiesLoading,
    profileLoading = profileLoading,
    profileCacheReading = profileCacheReading,
    pendingProfileParts = pendingProfileParts,
    profileMessage = profileMessage,
    profileRetryable = profileRetryable,
    accountType = accountType,
    authorization = authorization,
    cacheClearing = cacheClearing,
    logoutPending = logoutPending,
    personalSyncActive = personalSyncActive,
    offline = offline,
    directoryLoading = directoryLoading,
    personalSchedules = personalSchedules,
    savedSubgroups = savedSubgroups,
    subgroupWrites = subgroupWrites,
    subgroupMessage = subgroupMessage,
    themeMode = themeMode,
    themeMessage = themeMessage,
    busy = busy
)

internal fun ScreenState.toCacheSettingsUiState() = CacheSettingsUiState(
    profile = profile,
    saved = saved,
    cacheUsage = cacheUsage,
    cacheUsageLoading = cacheUsageLoading,
    cacheClearing = cacheClearing,
    cacheMessage = cacheMessage,
    busy = busy,
    logoutPending = logoutPending
)
