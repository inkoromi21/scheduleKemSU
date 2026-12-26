package ru.schedulekemsu.app.domain.model

import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.EiosAuthState

/**
 * Secret-free identity of the active EIOS account derived from the single session owner.
 *
 * [sessionGeneration] distinguishes a new sign-in (including immediate re-login under the same
 * [login]) from continuing an existing session. [teacherName] preserves teacher account metadata
 * and is never used as a unique user identifier.
 */
internal data class AccountIdentity(
  val login: String,
  val role: AccountType? = null,
  val teacherName: String? = null,
  val sessionGeneration: Long = 0L,
) {
  fun matchesAccount(other: AccountIdentity?): Boolean {
    if (other == null) {
      return false
    }
    return sessionGeneration == other.sessionGeneration &&
      login == other.login &&
      role == other.role &&
      teacherName == other.teacherName
  }

  fun matchesScheduleAccount(other: AccountIdentity?): Boolean {
    if (other == null) {
      return false
    }
    return sessionGeneration == other.sessionGeneration &&
      login == other.login &&
      teacherName == other.teacherName &&
      (role == other.role || (role == null && other.role == AccountType.STUDENT))
  }
}

/**
 * Atomic snapshot of authorization phase and active [AccountIdentity] published together
 * so observers never observe a new session paired with a previous account.
 */
internal data class AuthSessionState(
  val authorization: EiosAuthState = EiosAuthState(),
  val account: AccountIdentity? = null,
)
