package ru.schedulekemsu.app.presentation.profile

import ru.schedulekemsu.app.ProfileRequest
import ru.schedulekemsu.app.ProfileStudy
import ru.schedulekemsu.app.UserProfile
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.domain.model.EiosAuthState

/**
 * Independent immutable UI state for the user profile screen, own study groups,
 * photo presentation metadata, loading progress, and error reporting.
 */
internal data class ProfileUiState(
  val account: AccountIdentity? = null,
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
) {
  val hasSession: Boolean get() = account != null
  val accountType: AccountType? get() = account?.role
}
