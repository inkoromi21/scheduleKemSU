package ru.schedulekemsu.app.ui.state

/**
 * Minimal application-shell UI state owned by [ru.schedulekemsu.app.ScheduleViewModel].
 * Tracks startup readiness, session lifecycle flags, and storage recovery status without
 * duplicating [ru.schedulekemsu.app.data.auth.AuthRepository] internals.
 */
internal data class AppUiState(
  val ready: Boolean = false,
  val hasSession: Boolean = false,
  val logoutPending: Boolean = false,
  val preparingSchedule: Boolean = false,
  val authStorageUnavailable: Boolean = false,
  val sessionBusy: Boolean = false,
  val sessionMessage: String? = null,
)
