package ru.schedulekemsu.app.presentation.profile

import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.EiosAuthState
import ru.schedulekemsu.app.ProfileRequest
import ru.schedulekemsu.app.ProfileStudy
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.UserProfile

/**
 * Independent immutable UI state for the user profile screen, own study groups,
 * photo presentation metadata, loading progress, error reporting, and subgroup selection.
 */
internal data class ProfileUiState(
  val hasSession: Boolean = false,
  val accountType: AccountType? = null,
  val authorization: EiosAuthState = EiosAuthState(),
  val offline: Boolean = false,
  val profile: UserProfile? = null,
  val profileStudies: List<ProfileStudy>? = null,
  val profileStudiesLoading: Boolean = false,
  val profileLoading: Boolean = false,
  val profileCacheReading: Boolean = false,
  val pendingProfileParts: Set<ProfileRequest> = emptySet(),
  val profileMessage: String? = null,
  val profileRetryable: Boolean = false,
  val personalSchedules: List<TimeTable> = emptyList(),
  val savedSubgroups: Map<Int, Int> = emptyMap(),
  val subgroupWrites: Set<Int> = emptySet(),
  val subgroupMessage: String? = null,
)
