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
import kotlinx.coroutines.ensureActive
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
import ru.schedulekemsu.app.EiosAuthPhase
import ru.schedulekemsu.app.EiosAuthProblem
import ru.schedulekemsu.app.EiosError
import ru.schedulekemsu.app.EiosRecoveryCodeRequired
import ru.schedulekemsu.app.FailedOperation
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AuthSessionState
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
  private val networkStatus: NetworkStatusProvider,
  coroutineScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) : ViewModel(coroutineScope) {
  private enum class OperationKind {
    LOGIN,
    RECOVERY,
  }

  private class ActiveOperation(val kind: OperationKind, val ownerGeneration: Long?) {
    lateinit var job: Job
  }

  private val state = MutableStateFlow(
    AuthUiState(
      authorization = authRepository.state.value.authorization,
      account = authRepository.state.value.account,
      offline = !networkStatus.current().online,
    ),
  )
  val uiState: StateFlow<AuthUiState> = state.asStateFlow()

  private val operationLock = Any()
  private val authSubmissions = Mutex()
  private var activeOperation: ActiveOperation? = null

  // Held transiently in memory only for an active initial 2FA step; never persisted in UiState.
  @Volatile
  private var pendingPassword: String? = null

  private val recoveryNoticeChannel = Channel<String>(Channel.CONFLATED)
  val recoveryNotices: Flow<String> = recoveryNoticeChannel.receiveAsFlow()

  init {
    observeSessionState()
    observeNetworkStatus()
  }

  fun setLogin(login: String) {
    updateState { current -> current.copy(login = login) }
  }

  fun login(password: String) {
    val current = state.value
    val trimmedLogin = current.login.trim()
    if (authRepository.currentAccount() != null || current.pendingLogin != null ||
      trimmedLogin.isEmpty() || password.isEmpty()
    ) {
      return
    }
    launchOperation(OperationKind.LOGIN, ownerGeneration = null) { operation ->
      val session = authRepository.login(trimmedLogin, password)
      if (!isCurrentOperation(operation)) {
        return@launchOperation
      }
      if (session == null) {
        pendingPassword = password
        updateState { currentState ->
          currentState.copy(
            pendingLogin = trimmedLogin,
            message = null,
            codeError = null,
            codeExpired = false,
          )
        }
      } else {
        completeLoginUi()
      }
    }
  }

  fun confirm(code: String) {
    val pendingLogin = state.value.pendingLogin ?: return
    val password = pendingPassword ?: return
    val trimmedCode = code.trim()
    if (trimmedCode.isEmpty() || state.value.codeExpired) {
      return
    }
    launchCodeOperation(OperationKind.LOGIN, ownerGeneration = null) { operation ->
      val session = try {
        authRepository.confirm(pendingLogin, trimmedCode, password)
      } catch (error: AuthStorageUnavailable) {
        if (isCurrentOperation(operation)) {
          clearPendingLogin()
        }
        throw error
      }
      if (isCurrentOperation(operation)) {
        completeLoginUi()
      }
      checkNotNull(session)
    }
  }

  fun resendCode() {
    if (authRepository.authorization.value.resendSecondsRemaining > 0L) {
      return
    }
    val pendingLogin = state.value.pendingLogin ?: return
    val password = pendingPassword ?: return
    launchCodeOperation(OperationKind.LOGIN, ownerGeneration = null) { operation ->
      val session = authRepository.login(pendingLogin, password)
      if (!isCurrentOperation(operation)) {
        return@launchCodeOperation
      }
      if (session != null) {
        completeLoginUi()
      } else {
        updateState { currentState -> currentState.copy(codeExpired = false) }
      }
    }
  }

  fun cancelCode() {
    val hadActiveLogin = cancelOperation(OperationKind.LOGIN)
    val hadPendingLogin = state.value.pendingLogin != null || pendingPassword != null
    if (!hadActiveLogin && !hadPendingLogin) {
      return
    }
    clearPendingLogin()
    launchOperation(OperationKind.LOGIN, ownerGeneration = null) { operation ->
      authRepository.cancelLogin()
      if (isCurrentOperation(operation)) {
        clearPendingLogin()
      }
    }
  }

  fun startRecovery() {
    val account = authRepository.currentAccount() ?: return
    val phase = authRepository.authorization.value.phase
    if (!phase.waitsForUser) {
      return
    }
    val current = state.value
    if (current.recoveryDialogVisible || current.passwordDialogVisible || current.busy) {
      return
    }
    when (phase) {
      EiosAuthPhase.CODE_REQUIRED -> {
        updateState { currentState ->
          currentState.copy(
            recoveryDialogVisible = true,
            passwordDialogVisible = false,
            message = null,
          )
        }
      }

      EiosAuthPhase.PASSWORD_REQUIRED -> openPasswordDialog()

      EiosAuthPhase.RECOVERY_REQUIRED -> startAutomaticRecovery(account.sessionGeneration)

      else -> Unit
    }
  }

  fun confirmRecovery(code: String) {
    val trimmedCode = code.trim()
    val ownerGeneration = authRepository.currentAccount()?.sessionGeneration ?: return
    if (!state.value.recoveryDialogVisible ||
      state.value.codeExpired ||
      trimmedCode.isEmpty() ||
      authRepository.authorization.value.phase != EiosAuthPhase.CODE_REQUIRED
    ) {
      return
    }
    launchCodeOperation(OperationKind.RECOVERY, ownerGeneration = ownerGeneration) { operation ->
      authRepository.confirmRecovery(trimmedCode)
      if (isCurrentForSession(operation)) {
        completeRecoveryUi()
      }
    }
  }

  fun requestRecoveryCode() {
    val authorization = authRepository.authorization.value
    val ownerGeneration = authRepository.currentAccount()?.sessionGeneration ?: return
    if (!state.value.recoveryDialogVisible ||
      authorization.phase != EiosAuthPhase.CODE_REQUIRED ||
      authorization.resendSecondsRemaining > 0L
    ) {
      return
    }
    launchCodeOperation(OperationKind.RECOVERY, ownerGeneration = ownerGeneration) { operation ->
      sendRecoveryCode(operation)
    }
  }

  fun submitNewPassword(password: String) {
    val ownerGeneration = authRepository.currentAccount()?.sessionGeneration ?: return
    if (password.isEmpty() || !state.value.passwordDialogVisible ||
      authRepository.authorization.value.phase != EiosAuthPhase.PASSWORD_REQUIRED
    ) {
      return
    }
    launchOperation(OperationKind.RECOVERY, ownerGeneration = ownerGeneration) { operation ->
      val session = authRepository.replacePassword(password)
      if (!isCurrentForSession(operation)) {
        return@launchOperation
      }
      if (session == null) {
        openRecoveryCodeDialog()
      } else {
        completeRecoveryUi()
      }
    }
  }

  fun closeRecoveryDialog() {
    updateState { current ->
      if (current.busy) current else current.copy(recoveryDialogVisible = false)
    }
  }

  fun closePasswordDialog() {
    updateState { current ->
      if (current.busy) current else current.copy(passwordDialogVisible = false, message = null)
    }
  }

  override fun onCleared() {
    cancelAllOperations()
    pendingPassword = null
    super.onCleared()
  }

  private fun observeNetworkStatus() {
    viewModelScope.launch {
      networkStatus.connections.collect { connection ->
        state.update { current -> current.copy(offline = !connection.online) }
      }
    }
  }

  private fun observeSessionState() {
    viewModelScope.launch {
      var observedAccount: AccountIdentity? = authRepository.state.value.account
      authRepository.state.collect { sessionState ->
        val previousAccount = observedAccount
        val currentAccount = sessionState.account
        val phase = sessionState.authorization.phase
        val accountCleared = previousAccount != null && currentAccount == null
        val accountSwitched = previousAccount != null &&
          currentAccount != null &&
          previousAccount.sessionGeneration != currentAccount.sessionGeneration
        val externalSignIn = previousAccount == null && currentAccount != null
        observedAccount = currentAccount
        handleSessionTransition(
          sessionState = sessionState,
          accountCleared = accountCleared,
          accountSwitched = accountSwitched,
          externalSignIn = externalSignIn,
          phase = phase,
        )
      }
    }
  }

  private fun handleSessionTransition(
    sessionState: AuthSessionState,
    accountCleared: Boolean,
    accountSwitched: Boolean,
    externalSignIn: Boolean,
    phase: EiosAuthPhase,
  ) {
    val resetAccount = accountCleared || accountSwitched
    val clearExternalLogin = !resetAccount &&
      externalSignIn &&
      !hasActiveOperation(OperationKind.LOGIN)
    if (resetAccount) {
      cancelOperation(OperationKind.RECOVERY)
      pendingPassword = null
    } else if (clearExternalLogin) {
      pendingPassword = null
    }
    state.update { current ->
      val synced = current.copy(
        authorization = sessionState.authorization,
        account = sessionState.account,
      )
      when {
        resetAccount -> synced.copy(
          pendingLogin = null,
          message = null,
          codeError = null,
          codeExpired = false,
          recoveryDialogVisible = false,
          passwordDialogVisible = false,
        )

        clearExternalLogin -> synced.copy(
          login = "",
          pendingLogin = null,
          message = null,
          codeError = null,
          codeExpired = false,
          recoveryDialogVisible = synced.recoveryDialogVisible &&
            phase == EiosAuthPhase.CODE_REQUIRED,
          passwordDialogVisible = synced.passwordDialogVisible &&
            phase == EiosAuthPhase.PASSWORD_REQUIRED,
        )

        else -> synced.copy(
          recoveryDialogVisible = synced.recoveryDialogVisible &&
            phase == EiosAuthPhase.CODE_REQUIRED,
          passwordDialogVisible = synced.passwordDialogVisible &&
            phase == EiosAuthPhase.PASSWORD_REQUIRED,
        )
      }
    }
  }

  private fun startAutomaticRecovery(ownerGeneration: Long) {
    launchOperation(
      kind = OperationKind.RECOVERY,
      ownerGeneration = ownerGeneration,
      emitRecoveryNotice = true,
    ) { operation ->
      sendRecoveryCode(operation)
    }
  }

  private suspend fun sendRecoveryCode(operation: ActiveOperation) {
    val session = try {
      authRepository.requestRecoveryCode()
    } catch (error: EiosAuthFailure) {
      if (authRepository.authorization.value.phase != EiosAuthPhase.PASSWORD_REQUIRED) {
        throw error
      }
      if (isCurrentForSession(operation)) {
        openPasswordDialog()
      }
      return
    }
    if (!isCurrentForSession(operation)) {
      return
    }
    if (session == null) {
      openRecoveryCodeDialog()
    } else {
      completeRecoveryUi()
    }
  }

  private fun launchCodeOperation(
    kind: OperationKind,
    ownerGeneration: Long?,
    action: suspend (ActiveOperation) -> Unit,
  ) {
    launchOperation(kind, ownerGeneration) { operation ->
      updateState { currentState -> currentState.copy(codeError = null) }
      try {
        action(operation)
      } catch (error: EiosAuthFailure) {
        handleCodeAuthFailure(operation, error)
      } catch (error: AuthStorageUnavailable) {
        handleCodeStorageFailure(operation, error)
      } catch (error: EiosError) {
        handleCodeEiosFailure(operation, error)
      }
    }
  }

  private fun handleCodeAuthFailure(operation: ActiveOperation, error: EiosAuthFailure) {
    if (!isCurrentForSession(operation)) {
      return
    }
    val notice = error.authNotice()
    updateState { currentState ->
      currentState.copy(
        codeExpired = currentState.codeExpired || error.problem == EiosAuthProblem.CODE_EXPIRED,
        codeError = notice,
      )
    }
  }

  private fun handleCodeStorageFailure(operation: ActiveOperation, error: AuthStorageUnavailable) {
    if (!isCurrentForSession(operation)) {
      return
    }
    if (state.value.pendingLogin != null || state.value.recoveryDialogVisible) {
      updateState { currentState -> currentState.copy(codeError = error.message) }
    } else {
      throw error
    }
  }

  private fun handleCodeEiosFailure(operation: ActiveOperation, error: EiosError) {
    if (error is EiosRecoveryCodeRequired) {
      throw error
    }
    if (!isCurrentForSession(operation)) {
      return
    }
    if (state.value.pendingLogin != null || state.value.recoveryDialogVisible) {
      updateState { currentState -> currentState.copy(codeError = error.authNotice()) }
    } else {
      throw error
    }
  }

  private fun launchOperation(
    kind: OperationKind,
    ownerGeneration: Long?,
    emitRecoveryNotice: Boolean = false,
    action: suspend (ActiveOperation) -> Unit,
  ) {
    val operation = ActiveOperation(kind, ownerGeneration)
    val job = viewModelScope.launch(
      context = NetworkWork(NetworkPriority.AUTH),
      start = CoroutineStart.LAZY,
    ) {
      var errorMessage: String? = null
      try {
        authSubmissions.withLock {
          coroutineContext.ensureActive()
          if (!isCurrentForSession(operation)) {
            return@withLock
          }
          action(operation)
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: EiosRecoveryCodeRequired) {
        // Recovery code flow opens explicitly when required.
      } catch (error: EiosError) {
        errorMessage = error.authNotice()
      } catch (error: AuthStorageUnavailable) {
        errorMessage = error.message
      } catch (_: Exception) {
        errorMessage = "Не удалось прочитать или сохранить данные."
      } finally {
        finishOperation(operation, errorMessage, emitRecoveryNotice)
      }
    }
    operation.job = job
    val started = synchronized(operationLock) {
      if (activeOperation?.job?.isActive == true || state.value.busy) {
        false
      } else {
        activeOperation = operation
        updateState { currentState -> currentState.copy(busy = true, message = null) }
        true
      }
    }
    if (started) {
      job.start()
    } else {
      job.cancel()
    }
  }

  private fun finishOperation(
    operation: ActiveOperation,
    errorMessage: String?,
    emitRecoveryNotice: Boolean,
  ) {
    val released = synchronized(operationLock) {
      if (activeOperation === operation) {
        activeOperation = null
        true
      } else {
        false
      }
    }
    if (!released) {
      return
    }
    val sessionStillMatches = matchesSessionForResult(operation)
    val effectiveError = errorMessage.takeIf { sessionStillMatches }
    updateState { currentState ->
      currentState.copy(
        busy = false,
        message = effectiveError ?: currentState.message,
      )
    }
    if (emitRecoveryNotice && effectiveError != null) {
      recoveryNoticeChannel.trySend(effectiveError)
    }
  }

  private fun matchesSessionForResult(operation: ActiveOperation): Boolean {
    val currentGeneration = authRepository.currentAccount()?.sessionGeneration
    return when (operation.kind) {
      OperationKind.LOGIN -> currentGeneration == null
      OperationKind.RECOVERY -> currentGeneration == operation.ownerGeneration
    }
  }

  private fun isCurrentOperation(operation: ActiveOperation): Boolean =
    synchronized(operationLock) { activeOperation === operation }

  private fun isCurrentForSession(operation: ActiveOperation): Boolean {
    if (!isCurrentOperation(operation)) {
      return false
    }
    return when (operation.kind) {
      OperationKind.LOGIN -> true

      OperationKind.RECOVERY ->
        authRepository.currentAccount()?.sessionGeneration == operation.ownerGeneration
    }
  }

  private fun hasActiveOperation(kind: OperationKind): Boolean = synchronized(operationLock) {
    activeOperation?.let { current -> current.kind == kind && current.job.isActive } == true
  }

  private fun cancelOperation(kind: OperationKind): Boolean {
    val cancelledJob = synchronized(operationLock) {
      val current = activeOperation
      if (current != null && current.kind == kind) {
        activeOperation = null
        updateState { currentState -> currentState.copy(busy = false) }
        current.job
      } else {
        null
      }
    }
    cancelledJob?.cancel()
    return cancelledJob != null
  }

  private fun cancelAllOperations() {
    val cancelledJob = synchronized(operationLock) {
      val current = activeOperation
      activeOperation = null
      updateState { currentState -> currentState.copy(busy = false) }
      current?.job
    }
    cancelledJob?.cancel()
  }

  private fun openPasswordDialog() {
    updateState { current ->
      if (authRepository.authorization.value.phase == EiosAuthPhase.PASSWORD_REQUIRED) {
        current.copy(passwordDialogVisible = true, recoveryDialogVisible = false, message = null)
      } else {
        current
      }
    }
  }

  private fun openRecoveryCodeDialog() {
    updateState { current ->
      current.copy(
        recoveryDialogVisible = true,
        passwordDialogVisible = false,
        codeError = null,
        codeExpired = false,
      )
    }
  }

  private fun clearPendingLogin() {
    pendingPassword = null
    updateState { current ->
      current.copy(pendingLogin = null, message = null, codeError = null, codeExpired = false)
    }
  }

  private fun completeLoginUi() {
    pendingPassword = null
    updateState { current ->
      current.copy(
        login = "",
        pendingLogin = null,
        message = null,
        codeError = null,
        codeExpired = false,
        recoveryDialogVisible = false,
        passwordDialogVisible = false,
      )
    }
  }

  private fun completeRecoveryUi() {
    updateState { current ->
      current.copy(
        recoveryDialogVisible = false,
        passwordDialogVisible = false,
        message = null,
        codeError = null,
        codeExpired = false,
      )
    }
  }

  private inline fun updateState(transform: (AuthUiState) -> AuthUiState) {
    val sessionState = authRepository.state.value
    state.update { current ->
      transform(
        current.copy(
          authorization = sessionState.authorization,
          account = sessionState.account,
        ),
      )
    }
  }

  private fun Exception.authNotice(): String = failureFor(
    operation = FailedOperation.AUTH,
    cached = false,
    phase = authRepository.authorization.value.phase,
  ).record().message
}
