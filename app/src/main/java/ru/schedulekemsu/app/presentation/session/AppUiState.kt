package ru.schedulekemsu.app.presentation.session

import ru.schedulekemsu.app.domain.model.AccountIdentity

/** Published by AppSessionViewModel after preparation, without credentials or form state. */
internal data class AppUiState(
  val ready: Boolean = false,
  val account: AccountIdentity? = null,
  val logoutPending: Boolean = false,
  val preparingSchedule: Boolean = false,
  val authStorageUnavailable: Boolean = false,
  val sessionBusy: Boolean = false,
  val sessionMessage: String? = null,
) {
  val hasSession: Boolean get() = account != null && !logoutPending
}
