package ru.schedulekemsu.app.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("ru.schedulekemsu.app.AccountType")
internal enum class AccountType { STUDENT, TEACHER }

/**
 * Secret-free identity of the active EIOS account derived from the single session owner.
 *
 * [sessionGeneration] distinguishes a new sign-in (including immediate re-login under the same
 * [login]) from continuing an existing session. [userId] carries the optional confirmed server
 * user identifier (`auth.userInfo.id`) without replacing [login] or [sessionGeneration].
 * [teacherName] preserves teacher account metadata and is never used as a unique user identifier.
 */
internal data class AccountIdentity(
  val login: String,
  val role: AccountType? = null,
  val teacherName: String? = null,
  val sessionGeneration: Long = 0L,
  val userId: Long? = null,
) {
  fun matchesAccount(other: AccountIdentity?): Boolean {
    if (other == null) {
      return false
    }
    return sessionGeneration == other.sessionGeneration &&
      login == other.login &&
      role == other.role &&
      teacherName == other.teacherName &&
      matchesOptionalUserId(other.userId)
  }

  fun matchesScheduleAccount(other: AccountIdentity?): Boolean {
    if (other == null) {
      return false
    }
    return sessionGeneration == other.sessionGeneration &&
      login == other.login &&
      teacherName == other.teacherName &&
      matchesOptionalUserId(other.userId) &&
      (role == other.role || (role == null && other.role == AccountType.STUDENT))
  }

  private fun matchesOptionalUserId(otherUserId: Long?): Boolean =
    userId == null || otherUserId == null || userId == otherUserId
}

/**
 * Atomic snapshot of authorization phase and active [AccountIdentity] published together
 * so observers never observe a new session paired with a previous account.
 */
internal data class AuthSessionState(
  val authorization: EiosAuthState = EiosAuthState(),
  val account: AccountIdentity? = null,
)
