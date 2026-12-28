package ru.schedulekemsu.app.data.auth

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.EiosAuthState
import ru.schedulekemsu.app.EiosSessionManager
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AuthSessionState
import ru.schedulekemsu.app.matchesScheduleAccount

/**
 * Lifecycle events notifying dependent repositories to reset in-memory caches and request scopes
 * without introducing circular dependencies on [AuthRepository].
 */
internal enum class SessionChangeEvent {
  STUDENT_ROLE_RESOLVED,
  SESSION_REPLACED,
  LOGGED_OUT,
}

/**
 * Owns authentication workflows, 2FA confirmation, session restoration, re-authentication,
 * logout coordination, and secret-free [AccountIdentity] observation over a single
 * [EiosSessionManager].
 *
 * TODO(I.4.9a): Replace stored password handling (SEC-01) here and in EiosSessionManager/LocalData
 * once supported EIOS session renewal semantics are confirmed in section I.4.
 */
internal class AuthRepository(
  private val sessionManager: EiosSessionManager,
  private val clearAccountStorage: suspend () -> Unit = {},
  private val readStoredSession: suspend () -> Session? = { null },
) {
  private val restoreLock = Mutex()
  private val listenerLock = Any()
  private val sessionChangeListeners = mutableListOf<(SessionChangeEvent) -> Unit>()

  val authorization: StateFlow<EiosAuthState> = sessionManager.authorization
  val account: StateFlow<AccountIdentity?> = sessionManager.account
  val state: StateFlow<AuthSessionState> = sessionManager.state

  fun currentAccount(): AccountIdentity? = sessionManager.currentAccount()

  fun addSessionChangeListener(listener: (SessionChangeEvent) -> Unit) {
    synchronized(listenerLock) {
      sessionChangeListeners += listener
    }
  }

  var session: Session?
    get() = sessionManager.session
    set(value) {
      val previous = sessionManager.session
      val resolvingStudent = previous != null &&
        previous.role == null &&
        value?.role == AccountType.STUDENT &&
        previous.matchesScheduleAccount(value)
      val identityChanged = previous?.let { Triple(it.login, it.role, it.teacherName) } !=
        value?.let { Triple(it.login, it.role, it.teacherName) }
      val replacedSameIdentity = !resolvingStudent && previous != null && value !== previous
      // Clear dependent in-memory caches before publishing the new identity to avoid stale reads.
      if (identityChanged || replacedSameIdentity) {
        val event = if (resolvingStudent) {
          SessionChangeEvent.STUDENT_ROLE_RESOLVED
        } else {
          SessionChangeEvent.SESSION_REPLACED
        }
        notifySessionChanged(event)
      }
      sessionManager.session = value
    }

  suspend fun login(login: String, password: String): Session? {
    val hadSession = sessionManager.session != null
    if (!hadSession) {
      // Clear caches before publishing the new session to avoid racing with post-login sync.
      notifySessionChanged(SessionChangeEvent.SESSION_REPLACED)
    }
    return sessionManager.login(login, password).also { signedIn ->
      if (signedIn != null && hadSession) {
        notifySessionChanged(SessionChangeEvent.SESSION_REPLACED)
      }
    }
  }

  suspend fun confirm(login: String, code: String, password: String): Session {
    val hadSession = sessionManager.session != null
    if (!hadSession) {
      notifySessionChanged(SessionChangeEvent.SESSION_REPLACED)
    }
    return sessionManager.confirm(login, code, password).also {
      if (hadSession) {
        notifySessionChanged(SessionChangeEvent.SESSION_REPLACED)
      }
    }
  }

  suspend fun confirmRecovery(code: String): Session = sessionManager.confirmRecovery(code)

  suspend fun requestRecoveryCode(): Session? = sessionManager.requestRecoveryCode()

  suspend fun replacePassword(password: String): Session? = sessionManager.replacePassword(password)

  suspend fun cancelLogin() {
    sessionManager.cancelLogin()
  }

  suspend fun logout() {
    var cachesCleared = false
    try {
      sessionManager.logout(
        clearAccount = {
          try {
            clearAccountStorage()
          } finally {
            cachesCleared = true
            notifySessionChanged(SessionChangeEvent.LOGGED_OUT)
          }
        },
      )
    } finally {
      if (!cachesCleared && sessionManager.currentAccount() == null) {
        notifySessionChanged(SessionChangeEvent.LOGGED_OUT)
      }
    }
  }

  suspend fun restoreSession() {
    sessionManager.restoreSession()
  }

  suspend fun restoreStoredSession(): Session? = restoreLock.withLock {
    val existing = sessionManager.session
    if (existing != null) {
      return existing
    }
    val restored = readStoredSession() ?: return null
    currentCoroutineContext().ensureActive()
    if (sessionManager.session != null) return null
    session = restored
    sessionManager.session
  }

  private fun notifySessionChanged(event: SessionChangeEvent) {
    val snapshot = synchronized(listenerLock) { sessionChangeListeners.toList() }
    for (listener in snapshot) {
      listener(event)
    }
  }
}
