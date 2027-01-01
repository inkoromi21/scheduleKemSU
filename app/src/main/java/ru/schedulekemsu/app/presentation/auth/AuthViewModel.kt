package ru.schedulekemsu.app.presentation.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.schedulekemsu.app.AuthStorageUnavailable
import ru.schedulekemsu.app.EiosAuthFailure
import ru.schedulekemsu.app.EiosError
import ru.schedulekemsu.app.EiosRecoveryCodeRequired
import ru.schedulekemsu.app.FailedOperation
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.awaitScheduleResult
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.EiosAuthPhase
import ru.schedulekemsu.app.domain.model.EiosAuthProblem
import ru.schedulekemsu.app.failureFor

/**
 * Owns UI state and interactive workflows for initial login, 2FA confirmation, login cancellation,
 * and interactive session recovery (code verification and password replacement).
 *
 * Delegates all session transitions directly to [AuthRepository] without duplicating tokens,
 * cookies, or session ownership.
 */
internal class AuthViewModel(
  private val authRepository: AuthRepository,
  coroutineScope: CoroutineScope? = null,
) : ViewModel(coroutineScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)) {
  // A null owner denotes a signed-out login, including its initial challenge.
  private class ActiveOperation(val owner: AccountIdentity?) {
    lateinit var job: Job

    fun matches(account: AccountIdentity?): Boolean =
      owner == account || owner?.matchesScheduleAccount(account) == true
  }

  private val state = MutableStateFlow(
    authRepository.state.value.let { session ->
      AuthUiState(
        authorization = session.authorization,
        account = session.account,
      )
    },
  )
  val uiState: StateFlow<AuthUiState> = state.asStateFlow()

  private val operationLock = Any()
  private val authSubmissions = Mutex()
  private var activeOperation: ActiveOperation? = null

  private val recoveryNoticeChannel = Channel<String>(Channel.CONFLATED)
  val recoveryNotices: Flow<String> = recoveryNoticeChannel.receiveAsFlow()

  init {
    viewModelScope.launch {
      authRepository.state.collect { handleSessionTransition() }
    }
  }

  fun setLogin(login: String) {
    state.update { it.copy(login = login) }
  }

  fun login(password: String) {
    val current = state.value
    val login = current.login.trim()
    if (current.pendingLogin != null || login.isEmpty() || password.isEmpty()) {
      return
    }
    submit {
      if (authRepository.login(login, password) == null) {
        publish {
          it.copy(pendingLogin = login, codeError = null, codeExpired = false)
        }
      }
    }
  }

  fun confirm(code: String) {
    val current = state.value
    val login = current.pendingLogin ?: return
    val trimmed = code.trim()
    if (trimmed.isEmpty() || current.codeExpired) {
      return
    }
    submit(codeStep = true) {
      try {
        authRepository.confirm(login, trimmed)
      } catch (error: AuthStorageUnavailable) {
        resetChallengeUi()
        throw error
      } catch (error: EiosAuthFailure) {
        if (error.problem == EiosAuthProblem.CHALLENGE_MISSING) {
          resetChallengeUi()
        }
        throw error
      }
    }
  }

  fun resendCode() {
    if (authRepository.authorization.value.resendSecondsRemaining > 0L) {
      return
    }
    // A new email requires explicit password entry. Keep the entered login.
    cancelCode()
  }

  fun cancelCode() {
    submit(cancelLogin = true) { authRepository.cancelLogin() }
  }

  fun startRecovery() {
    handleSessionTransition()
    val current = state.value
    val owner = current.account ?: return
    if (current.recoveryDialogVisible || current.passwordDialogVisible || current.busy) {
      return
    }
    when (current.authorization.phase) {
      EiosAuthPhase.CODE_REQUIRED, EiosAuthPhase.PASSWORD_REQUIRED -> state.update { form ->
        val phase = form.authorization.phase
        if (form.account != owner || form.busy) {
          form
        } else {
          form.copy(
            recoveryDialogVisible = phase == EiosAuthPhase.CODE_REQUIRED,
            passwordDialogVisible = phase == EiosAuthPhase.PASSWORD_REQUIRED,
            message = null,
          )
        }
      }

      EiosAuthPhase.RECOVERY_REQUIRED -> return

      else -> Unit
    }
  }

  fun confirmRecovery(code: String) {
    val trimmed = code.trim()
    if (trimmed.isEmpty() || state.value.codeExpired) {
      return
    }
    val owner = recoveryCodeOwner() ?: return
    submit(owner, codeStep = true) {
      try {
        authRepository.confirmRecovery(trimmed)
        showRecoveryResult(needsCode = false)
      } catch (error: EiosAuthFailure) {
        if (error.problem == EiosAuthProblem.CHALLENGE_MISSING) {
          publish { it.withoutChallenge() }
        }
        throw error
      }
    }
  }

  fun requestRecoveryCode() {
    val owner = recoveryCodeOwner() ?: return
    if (authRepository.authorization.value.resendSecondsRemaining > 0L) {
      return
    }
    submit(owner, codeStep = true) {
      authRepository.cancelRecoveryChallenge()
      publish { it.withoutChallenge().copy(passwordDialogVisible = true) }
    }
  }

  private fun recoveryCodeOwner(): AccountIdentity? {
    val current = state.value
    return current.account?.takeIf {
      current.recoveryDialogVisible &&
        authRepository.authorization.value.phase == EiosAuthPhase.CODE_REQUIRED
    }
  }

  fun submitRecoveryPassword(password: String) {
    val current = state.value
    val owner = current.account ?: return
    if (password.isEmpty() || !current.passwordDialogVisible ||
      authRepository.authorization.value.phase != EiosAuthPhase.PASSWORD_REQUIRED
    ) {
      return
    }
    submit(owner, notifyRecovery = true) {
      showRecoveryResult(needsCode = authRepository.reauthenticateWithPassword(password) == null)
    }
  }

  fun closeRecoveryDialog() {
    state.update {
      if (it.busy) {
        it
      } else {
        it.copy(recoveryDialogVisible = false)
      }
    }
  }

  /** Explicitly cancels an active recovery 2FA challenge rather than merely hiding the dialog. */
  fun cancelRecoveryChallenge() {
    val owner = state.value.account ?: return
    submit(owner) {
      authRepository.cancelRecoveryChallenge()
      publish { it.withoutChallenge() }
    }
  }

  fun closePasswordDialog() {
    state.update {
      if (it.busy) {
        it
      } else {
        it.copy(passwordDialogVisible = false, message = null)
      }
    }
  }

  override fun onCleared() {
    val job = synchronized(operationLock) {
      state.update { it.withoutChallenge().copy(busy = false) }
      detachOperation()
    }
    job?.cancel()
    super.onCleared()
  }

  private fun AuthUiState.withoutChallenge() = copy(
    pendingLogin = null,
    message = null,
    codeError = null,
    codeExpired = false,
    recoveryDialogVisible = false,
    passwordDialogVisible = false,
  )

  /** Read the latest atomic snapshot even when a collector resumes after another submission. */
  private fun handleSessionTransition() {
    val cancelled = synchronized(operationLock) {
      val session = authRepository.state.value
      val previous = state.value.account
      val changed = previous != session.account &&
        previous?.matchesScheduleAccount(session.account) != true
      val job = if (changed && previous != null) {
        detachOperation()
      } else {
        null
      }
      state.update { current ->
        val synced = current.copy(account = session.account, authorization = session.authorization)
        val phase = session.authorization.phase
        if (changed) {
          synced.withoutChallenge().copy(login = "", busy = activeOperation != null)
        } else {
          synced.copy(
            recoveryDialogVisible =
              current.recoveryDialogVisible && phase == EiosAuthPhase.CODE_REQUIRED,
            passwordDialogVisible =
              current.passwordDialogVisible && phase == EiosAuthPhase.PASSWORD_REQUIRED,
          )
        }
      }
      job
    }
    cancelled?.cancel()
  }

  private fun ActiveOperation.showRecoveryResult(needsCode: Boolean) {
    publish { it.withoutChallenge().copy(recoveryDialogVisible = needsCode) }
  }

  private fun ActiveOperation.current(): Boolean =
    activeOperation === this && job.isActive && matches(authRepository.currentAccount())

  private inline fun ActiveOperation.publish(change: (AuthUiState) -> AuthUiState) {
    synchronized(operationLock) {
      if (current()) {
        state.update(change)
      }
    }
  }

  private fun submit(
    owner: AccountIdentity? = null,
    codeStep: Boolean = false,
    notifyRecovery: Boolean = false,
    cancelLogin: Boolean = false,
    action: suspend ActiveOperation.() -> Unit,
  ) {
    val operation = ActiveOperation(owner)
    var previous: Job? = null
    val job = synchronized(operationLock) {
      if (owner == null && !cancelLogin && codeStep != (state.value.pendingLogin != null)) {
        return
      }
      if (!operation.matches(authRepository.currentAccount())) {
        return
      }
      if (cancelLogin) {
        if (activeOperation?.owner != null) {
          return
        }
        if (activeOperation == null && state.value.pendingLogin == null) {
          return
        }
        previous = activeOperation?.job
      } else if (activeOperation != null) {
        return
      }
      val submission = viewModelScope.launch(
        context = NetworkWork(NetworkPriority.AUTH),
        start = CoroutineStart.LAZY,
      ) {
        operation.execute(codeStep, notifyRecovery, action)
      }
      operation.job = submission
      activeOperation = operation
      state.update { current ->
        val form = if (cancelLogin) {
          current.withoutChallenge()
        } else {
          current
        }
        form.copy(busy = true, message = null, codeError = form.codeError.takeUnless { codeStep })
      }
      submission
    }
    previous?.cancel()
    job.invokeOnCompletion { cause ->
      if (cause != null) {
        finish(operation, null, false)
      }
    }
    job.start()
  }

  private suspend fun ActiveOperation.execute(
    codeStep: Boolean,
    notifyRecovery: Boolean,
    action: suspend ActiveOperation.() -> Unit,
  ) {
    var message: String? = null
    try {
      awaitScheduleResult(AUTH_TIMEOUT_MS) {
        authSubmissions.withLock {
          if (synchronized(operationLock) { current() }) {
            action()
          }
        }
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: EiosRecoveryCodeRequired) {
      // Only a user action can open recovery.
    } catch (error: Exception) {
      val notice = when (error) {
        is EiosError -> error.authNotice()
        is AuthStorageUnavailable -> error.message
        else -> "Не удалось прочитать или сохранить данные."
      }
      if (!codeStep || !publishCodeError(error, notice)) {
        message = notice
      }
    } finally {
      handleSessionTransition()
      finish(this, message, notifyRecovery)
    }
  }

  private fun ActiveOperation.resetChallengeUi() {
    publish {
      it.withoutChallenge()
    }
  }

  private fun ActiveOperation.publishCodeError(error: Exception, notice: String?): Boolean {
    if (error !is EiosError && error !is AuthStorageUnavailable) {
      return false
    }
    if (error is EiosAuthFailure && error.problem == EiosAuthProblem.CHALLENGE_MISSING) {
      return false
    }
    val form = state.value
    if (form.pendingLogin == null && !form.recoveryDialogVisible && error !is EiosAuthFailure) {
      return false
    }
    val expired = error is EiosAuthFailure && error.problem == EiosAuthProblem.CODE_EXPIRED
    publish { it.copy(codeError = notice, codeExpired = it.codeExpired || expired) }
    return true
  }

  private fun finish(operation: ActiveOperation, message: String?, notifyRecovery: Boolean) {
    synchronized(operationLock) {
      if (activeOperation !== operation) {
        return
      }
      val error = message?.takeIf { operation.current() }
      activeOperation = null
      state.update { current -> current.copy(busy = false, message = error ?: current.message) }
      if (notifyRecovery && error != null) {
        recoveryNoticeChannel.trySend(error)
      }
    }
  }

  private fun detachOperation(): Job? {
    val job = activeOperation?.job
    activeOperation = null
    return job
  }

  private fun Exception.authNotice(): String = failureFor(
    operation = FailedOperation.AUTH,
    cached = false,
    phase = authRepository.authorization.value.phase,
  ).record().message

  private companion object {
    const val AUTH_TIMEOUT_MS = 60_000L
  }
}
