package ru.schedulekemsu.app.presentation.auth

import ru.schedulekemsu.app.EiosAuthProblem
import ru.schedulekemsu.app.EiosAuthState
import ru.schedulekemsu.app.domain.model.AccountIdentity

/**
 * Immutable UI state for the authentication screen and interactive re-authentication dialogs.
 *
 * Passwords, tokens, cookies, and 2FA codes are never stored here. Global session ownership
 * remains exclusively in [ru.schedulekemsu.app.data.auth.AuthRepository] and
 * [ru.schedulekemsu.app.EiosSessionManager].
 */
internal data class AuthUiState(
  val login: String = "",
  val pendingLogin: String? = null,
  val busy: Boolean = false,
  val message: String? = null,
  val codeError: String? = null,
  val codeExpired: Boolean = false,
  val recoveryDialogVisible: Boolean = false,
  val passwordDialogVisible: Boolean = false,
  val authorization: EiosAuthState = EiosAuthState(),
  val account: AccountIdentity? = null,
  val offline: Boolean = false,
) {
  val hasSession: Boolean
    get() = account != null

  val authorizationNotice: String?
    get() = authorization.problem
      ?.takeUnless { problem -> problem == EiosAuthProblem.SERVICE_UNAVAILABLE }
      ?.message
}
