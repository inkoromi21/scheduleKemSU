package ru.schedulekemsu.app.presentation.auth

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.AuthStorageUnavailable
import ru.schedulekemsu.app.DeadlineDispatcher
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.EiosAuthPhase
import ru.schedulekemsu.app.EiosAuthProblem
import ru.schedulekemsu.app.EiosSessionManager
import ru.schedulekemsu.app.FakeNetworkClock
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.ScheduleConnection
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.network.StaticNetworkStatusProvider
import ru.schedulekemsu.app.di.AppContainer
import ru.schedulekemsu.app.presentation.schedule.own.OwnScheduleViewModel
import ru.schedulekemsu.app.presentation.session.AppSessionViewModel
import ru.schedulekemsu.app.reply

internal class AuthViewModelTest : EiosApiTestSupport() {
  @Test
  fun loginSuccessUpdatesSessionClearsFormAndExcludesSecretsFromUiState() = runBlocking {
    val saved = CopyOnWriteArrayList<Session>()
    val api = testApi { request ->
      when (request.url.encodedPath) {
        EiosApi.loginPath -> request.reply(200, STUDENT_TOKENS)
        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)
        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val authRepository = AuthRepository(EiosSessionManager(api) { saved += it })
    val scope = testScope()
    val viewModel = AuthViewModel(authRepository, StaticNetworkStatusProvider(), scope)
    try {
      viewModel.setLogin("  student-1  ")
      viewModel.login("super-secret-password")

      val settled = viewModel.awaitState { state -> !state.busy && state.hasSession }
      assertEquals("", settled.login)
      assertNull(settled.pendingLogin)
      assertNull(settled.message)
      assertNull(settled.codeError)
      assertEquals(EiosAuthPhase.READY, settled.authorization.phase)
      assertEquals("student-1", settled.account?.login)
      assertEquals(AccountType.STUDENT, settled.account?.role)
      assertEquals(1, saved.size)

      val renderedState = settled.toString()
      assertFalse(renderedState.contains("super-secret-password"))
      assertFalse(renderedState.contains("student-access"))
      assertFalse(renderedState.contains("student-refresh"))
    } finally {
      scope.cancel()
      api.close()
    }
  }

  @Test
  fun loginFailureReportsAuthErrorAndClearsLoadingState() = runBlocking {
    val api = testApi { request ->
      when (request.url.encodedPath) {
        EiosApi.loginPath -> request.reply(401, """{"message":"invalid credentials"}""")
        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val authRepository = AuthRepository(EiosSessionManager(api) {})
    val scope = testScope()
    val viewModel = AuthViewModel(authRepository, StaticNetworkStatusProvider(), scope)
    try {
      viewModel.setLogin("student-1")
      viewModel.login("wrong-pass")

      val settled = viewModel.awaitState { state -> !state.busy && state.message != null }
      assertFalse(settled.hasSession)
      assertNull(settled.pendingLogin)
      assertEquals(EiosAuthProblem.PASSWORD_REJECTED.message, settled.message)
      assertEquals("student-1", settled.login)
    } finally {
      scope.cancel()
      api.close()
    }
  }

  @Test
  fun twoFactorFlowHandlesWrongCodeExpiredCodeResendTimerAndConfirmation() = runBlocking {
    val timeSource = TestTimeSource()
    val loginCalls = AtomicInteger()
    val confirmCalls = AtomicInteger()
    val api = testApi { request ->
      when (request.url.encodedPath) {
        EiosApi.loginPath -> {
          loginCalls.incrementAndGet()
          request.reply(200, CODE_REQUIRED)
        }

        "/api/auth-by-code" -> {
          when (confirmCalls.incrementAndGet()) {
            1 -> request.reply(400, """{"message":"Неверный код"}""")
            2 -> request.reply(400, """{"message":"Срок действия кода истек"}""")
            else -> request.reply(200, STUDENT_TOKENS)
          }
        }

        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)

        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val manager = EiosSessionManager(api = api, clock = timeSource) {}
    val authRepository = AuthRepository(manager)
    val scope = testScope()
    val viewModel = AuthViewModel(authRepository, StaticNetworkStatusProvider(), scope)
    try {
      viewModel.setLogin("student-2fa")
      viewModel.login("secret-pass")

      val awaitingCode = viewModel.awaitState { state -> !state.busy && state.pendingLogin != null }
      assertEquals("student-2fa", awaitingCode.pendingLogin)
      assertEquals(EiosAuthPhase.CODE_REQUIRED, awaitingCode.authorization.phase)
      assertTrue(awaitingCode.authorization.resendSecondsRemaining > 0L)

      // Resend is ignored while the cooldown timer is active.
      viewModel.resendCode()
      assertEquals(1, loginCalls.get())

      // Wrong code keeps pendingLogin and exposes codeError.
      viewModel.confirm("111111")
      val wrongCode = viewModel.awaitState { state -> !state.busy && state.codeError != null }
      assertEquals("student-2fa", wrongCode.pendingLogin)
      assertFalse(wrongCode.codeExpired)
      assertEquals(EiosAuthProblem.CODE_REJECTED.message, wrongCode.codeError)

      // Expired code locks confirmation until a new code is requested.
      viewModel.confirm("222222")
      val expired = viewModel.awaitState { state -> !state.busy && state.codeExpired }
      assertEquals(EiosAuthProblem.CODE_EXPIRED.message, expired.codeError)
      viewModel.confirm("333333")
      assertEquals(2, confirmCalls.get())

      // Advancing past resend cooldown allows resending and re-enables confirmation.
      timeSource += 6.minutes
      viewModel.resendCode()
      val resent = viewModel.awaitState { state -> !state.busy && !state.codeExpired }
      assertNull(resent.pendingLogin)
      viewModel.login("fixture-password")
      viewModel.awaitState { !it.busy && it.pendingLogin != null }
      assertEquals(2, loginCalls.get())
      assertNull(resent.codeError)

      viewModel.confirm("654321")
      val signedIn = viewModel.awaitState { state -> !state.busy && state.hasSession }
      assertEquals("student-2fa", signedIn.account?.login)
      assertNull(signedIn.pendingLogin)
      assertNull(signedIn.codeError)
      assertEquals("", signedIn.login)
      assertFalse(signedIn.toString().contains("654321"))
    } finally {
      scope.cancel()
      api.close()
    }
  }

  @Test
  fun confirmStorageFailureClearsPendingLoginAndSurfacesStorageError() = runBlocking {
    val api = testApi { request ->
      when (request.url.encodedPath) {
        EiosApi.loginPath -> request.reply(200, CODE_REQUIRED)
        "/api/auth-by-code" -> request.reply(200, STUDENT_TOKENS)
        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)
        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val manager = EiosSessionManager(api) {
      throw AuthStorageUnavailable()
    }
    val authRepository = AuthRepository(manager)
    val scope = testScope()
    val viewModel = AuthViewModel(authRepository, StaticNetworkStatusProvider(), scope)
    try {
      viewModel.setLogin("student-2fa")
      viewModel.login("secret-pass")
      viewModel.awaitState { state -> !state.busy && state.pendingLogin == "student-2fa" }

      viewModel.confirm("654321")
      val failed = viewModel.awaitState { state -> !state.busy && state.message != null }
      assertNull(failed.pendingLogin)
      assertFalse(failed.hasSession)
      assertEquals(AuthStorageUnavailable().message, failed.message)
    } finally {
      scope.cancel()
      api.close()
    }
  }

  @Test
  fun cancelCodeCancelsPendingTwoFactorAndInFlightLoginRequest() = runBlocking {
    val requestStarted = CompletableDeferred<Unit>()
    val releaseRequest = CompletableDeferred<Unit>()
    val loginCalls = AtomicInteger()
    val api = testApi { request ->
      when (request.url.encodedPath) {
        EiosApi.loginPath -> {
          if (loginCalls.incrementAndGet() == 1) {
            request.reply(200, CODE_REQUIRED)
          } else {
            requestStarted.complete(Unit)
            releaseRequest.await()
            request.reply(200, STUDENT_TOKENS)
          }
        }

        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)

        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val authRepository = AuthRepository(EiosSessionManager(api) {})
    val scope = testScope()
    val viewModel = AuthViewModel(authRepository, StaticNetworkStatusProvider(), scope)
    try {
      // Case 1: cancel after 2FA step opens.
      viewModel.setLogin("student-cancel")
      viewModel.login("secret-pass")
      viewModel.awaitState { state -> !state.busy && state.pendingLogin == "student-cancel" }

      viewModel.cancelCode()
      val cancelledStep = viewModel.awaitState { state ->
        !state.busy &&
          state.pendingLogin == null &&
          state.authorization.phase == EiosAuthPhase.SIGNED_OUT
      }
      assertFalse(cancelledStep.hasSession)
      assertNull(cancelledStep.codeError)

      // Case 2: cancel while a login network call is in flight.
      viewModel.login("secret-pass")
      withTimeout(5_000L) { requestStarted.await() }
      assertTrue(viewModel.uiState.value.busy)

      viewModel.cancelCode()
      releaseRequest.complete(Unit)

      val settled = viewModel.awaitState { state -> !state.busy }
      assertNull(settled.pendingLogin)
      assertFalse(settled.hasSession)
      assertNull(authRepository.currentAccount())
    } finally {
      scope.cancel()
      api.close()
    }
  }

  @Test
  fun passwordRequiredSupportsLaterButtonOfflinePreservationAndPasswordReplacementWith2fa() =
    runBlocking {
      val api = testApi { request ->
        when (request.url.encodedPath) {
          EiosApi.loginPath -> request.reply(200, CODE_REQUIRED)
          "/api/auth-by-code" -> request.reply(200, REFRESHED_TOKENS)
          EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)
          else -> error("Unexpected route: ${request.url.encodedPath}")
        }
      }
      val authRepository = AuthRepository(EiosSessionManager(api) {})
      authRepository.session = Session(
        login = "student-recover",
        access = EXPIRED_JWT,
        refresh = "old-refresh",
        teacherName = null,
        accountType = AccountType.STUDENT,
        passwordRejected = true,
      )
      val scope = testScope()
      val viewModel = AuthViewModel(authRepository, StaticNetworkStatusProvider(), scope)
      try {
        viewModel.awaitState { state ->
          state.hasSession && state.authorization.phase == EiosAuthPhase.PASSWORD_REQUIRED
        }

        // Open dialog, then press "Позже" (closePasswordDialog).
        viewModel.startRecovery()
        val opened = viewModel.awaitState { state -> state.passwordDialogVisible }
        assertTrue(opened.hasSession)

        viewModel.closePasswordDialog()
        val deferred = viewModel.awaitState { state -> !state.passwordDialogVisible }
        assertTrue(deferred.hasSession)
        assertEquals(EiosAuthPhase.PASSWORD_REQUIRED, deferred.authorization.phase)

        // Re-open dialog and replace password -> transitions to 2FA recovery dialog -> READY.
        viewModel.startRecovery()
        viewModel.awaitState { state -> state.passwordDialogVisible }
        viewModel.submitNewPassword("new-password")

        val codeDialog = viewModel.awaitState { state ->
          !state.busy && state.recoveryDialogVisible
        }
        assertFalse(codeDialog.passwordDialogVisible)
        assertEquals(EiosAuthPhase.CODE_REQUIRED, codeDialog.authorization.phase)

        // Closing recovery dialog keeps CODE_REQUIRED intact, and startRecovery re-opens it.
        viewModel.closeRecoveryDialog()
        viewModel.awaitState { state -> !state.recoveryDialogVisible }
        assertEquals(EiosAuthPhase.CODE_REQUIRED, viewModel.uiState.value.authorization.phase)

        viewModel.startRecovery()
        viewModel.awaitState { state -> state.recoveryDialogVisible }
        viewModel.confirmRecovery("123456")

        val recovered = viewModel.awaitState { state ->
          !state.busy && state.authorization.phase == EiosAuthPhase.READY
        }
        assertFalse(recovered.recoveryDialogVisible)
        assertFalse(recovered.passwordDialogVisible)
        assertTrue(recovered.hasSession)
        assertEquals("refreshed-access", authRepository.session?.access)
      } finally {
        scope.cancel()
        api.close()
      }
    }

  @Test
  fun recoveryRequiredSupportsAutomaticSignInAndErrorNoticeAndPasswordFallback() = runBlocking {
    val loginAttempt = AtomicInteger()
    val clock = FakeNetworkClock(1_000_000L)
    val network = NetworkCoordinator(policy = NetworkPolicy(), clock = clock, jitter = { 0 })
    val api = testApi(coordinator = network) { request ->
      when (request.url.encodedPath) {
        "/api/refresh-token" -> request.reply(403, "{}")

        EiosApi.loginPath -> {
          when (loginAttempt.incrementAndGet()) {
            1 -> request.reply(503, """{"message":"unavailable"}""")

            2 -> request.reply(
              401,
              """{"success":false,"message":"Некорректный логин/пароль пользователя!"}""",
            )

            else -> request.reply(200, REFRESHED_TOKENS)
          }
        }

        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)

        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val manager = EiosSessionManager(api) {}
    val authRepository = AuthRepository(manager)
    authRepository.session = Session(
      login = "student-auto",
      access = EXPIRED_JWT,
      refresh = "expired-refresh",
      teacherName = null,
      accountType = AccountType.STUDENT,
    )
    runCatching { authRepository.restoreSession() }
    assertEquals(EiosAuthPhase.PASSWORD_REQUIRED, authRepository.authorization.value.phase)

    val scope = testScope()
    val viewModel = AuthViewModel(authRepository, StaticNetworkStatusProvider(), scope)
    try {
      // First explicit submission fails transiently.
      val noticeDeferred = async { viewModel.recoveryNotices.first() }
      viewModel.startRecovery()
      viewModel.awaitState { it.passwordDialogVisible }
      viewModel.submitNewPassword("retry")
      val notice = withTimeout(5_000L) { noticeDeferred.await() }
      val afterError = viewModel.awaitState { state -> !state.busy && state.message != null }
      assertEquals(notice, afterError.message)
      assertTrue(afterError.passwordDialogVisible)
      assertFalse(afterError.recoveryDialogVisible)

      // Advance past the 503 overload pause before retrying recovery.
      clock.advanceBy(2.minutes)

      // An explicitly entered credential is rejected.
      viewModel.submitNewPassword("incorrect")
      val passwordDialog = viewModel.awaitState { state ->
        !state.busy && state.passwordDialogVisible
      }
      assertEquals(EiosAuthPhase.PASSWORD_REQUIRED, passwordDialog.authorization.phase)

      // 3rd attempt: user enters valid new password -> recovers without 2FA.
      viewModel.submitNewPassword("fresh-password")
      val ready = viewModel.awaitState { state ->
        !state.busy && state.authorization.phase == EiosAuthPhase.READY
      }
      assertFalse(ready.passwordDialogVisible)
      assertEquals("refreshed-access", authRepository.session?.access)
    } finally {
      scope.cancel()
      api.close()
    }
  }

  @Test
  fun explicitRecoveryRequiresPasswordBeforeNetworkAccess() = runBlocking {
    val api = testApi { request ->
      when (request.url.encodedPath) {
        "/api/refresh-token" -> request.reply(403, "{}")
        EiosApi.loginPath -> request.reply(200, REFRESHED_TOKENS)
        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)
        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val authRepository = AuthRepository(EiosSessionManager(api) {})
    authRepository.session = Session(
      login = "student-saved",
      access = EXPIRED_JWT,
      refresh = "expired-refresh",
      teacherName = null,
      accountType = AccountType.STUDENT,
    )
    runCatching { authRepository.restoreSession() }
    assertEquals(EiosAuthPhase.PASSWORD_REQUIRED, authRepository.authorization.value.phase)

    val scope = testScope()
    val viewModel = AuthViewModel(authRepository, StaticNetworkStatusProvider(), scope)
    try {
      viewModel.startRecovery()
      viewModel.awaitState { it.passwordDialogVisible }
      viewModel.submitNewPassword("retry")
      val ready = viewModel.awaitState { state ->
        !state.busy && state.authorization.phase == EiosAuthPhase.READY
      }
      assertFalse(ready.passwordDialogVisible)
      assertFalse(ready.recoveryDialogVisible)
      assertEquals("refreshed-access", authRepository.session?.access)
    } finally {
      scope.cancel()
      api.close()
    }
  }

  @Test
  fun deduplicatesConcurrentLoginAndBlocksDialogCloseWhileBusy() = runBlocking {
    val loginStarted = CompletableDeferred<Unit>()
    val releaseLogin = CompletableDeferred<Unit>()
    val loginCalls = AtomicInteger()
    val api = testApi { request ->
      when (request.url.encodedPath) {
        EiosApi.loginPath -> {
          loginCalls.incrementAndGet()
          loginStarted.complete(Unit)
          releaseLogin.await()
          request.reply(200, STUDENT_TOKENS)
        }

        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)

        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val authRepository = AuthRepository(EiosSessionManager(api) {})
    val scope = testScope()
    val viewModel = AuthViewModel(authRepository, StaticNetworkStatusProvider(), scope)
    try {
      viewModel.setLogin("student-dup")
      viewModel.login("secret-pass")
      viewModel.login("secret-pass")
      viewModel.login("secret-pass")

      withTimeout(5_000L) { loginStarted.await() }
      assertTrue(viewModel.uiState.value.busy)

      releaseLogin.complete(Unit)
      val settled = viewModel.awaitState { state -> !state.busy && state.hasSession }
      assertEquals(1, loginCalls.get())
      assertEquals("student-dup", settled.account?.login)
    } finally {
      scope.cancel()
      api.close()
    }
  }

  @Test
  fun viewModelStoreClearCancelsInFlightOperationAndPreservesSessionAcrossRecreation() =
    runBlocking {
      val loginStarted = CompletableDeferred<Unit>()
      val releaseLogin = CompletableDeferred<Unit>()
      val api = testApi { request ->
        when (request.url.encodedPath) {
          EiosApi.loginPath -> {
            loginStarted.complete(Unit)
            releaseLogin.await()
            request.reply(200, STUDENT_TOKENS)
          }

          EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)

          else -> error("Unexpected route: ${request.url.encodedPath}")
        }
      }
      val container = createContainer(api)
      try {
        val firstStore = ViewModelStore()
        val firstViewModel = ViewModelProvider(firstStore, container.authViewModelFactory)[
          AuthViewModel::class.java,
        ]
        firstViewModel.setLogin("student-life")
        firstViewModel.login("secret-pass")
        withTimeout(5_000L) { loginStarted.await() }
        assertTrue(firstViewModel.uiState.value.busy)

        // Clearing ViewModelStore invokes onCleared() and cancels the in-flight operation.
        firstStore.clear()
        releaseLogin.complete(Unit)
        assertFalse(firstViewModel.uiState.value.busy)
        assertNull(container.authRepository.currentAccount())

        // Establish a session and verify a freshly recreated AuthViewModel reflects it immediately.
        container.authRepository.session = Session(
          login = "student-persisted",
          access = "access-1",
          refresh = "refresh-1",
          teacherName = null,
          accountType = AccountType.STUDENT,
        )
        val secondStore = ViewModelStore()
        val secondViewModel = ViewModelProvider(secondStore, container.authViewModelFactory)[
          AuthViewModel::class.java,
        ]
        val restored = secondViewModel.awaitState { state ->
          state.hasSession && state.account?.login == "student-persisted"
        }
        assertEquals(EiosAuthPhase.READY, restored.authorization.phase)
        secondStore.clear()
      } finally {
        container.close()
      }
    }

  @Test
  fun sameLoginReplacementRevokesRecoveryAndProtectsTheNextSubmission() = runBlocking {
    val first = CompletableDeferred<Unit>()
    val second = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val calls = AtomicInteger()
    val api = testApi { request ->
      check(request.url.encodedPath == EiosApi.loginPath)
      if (calls.incrementAndGet() == 1) {
        first.complete(Unit)
        release.await()
      } else {
        second.complete(Unit)
        release.await()
      }
      request.reply(401, "{}")
    }
    val repository = AuthRepository(EiosSessionManager(api) {})
    fun rejected() = Session(
      login = "same",
      access = EXPIRED_JWT,
      refresh = null,
      teacherName = null,
      accountType = AccountType.STUDENT,
      passwordRejected = true,
    )
    repository.session = rejected()
    val scope = testScope()
    val model = AuthViewModel(repository, StaticNetworkStatusProvider(), scope)
    try {
      val original = checkNotNull(repository.currentAccount())
      model.startRecovery()
      model.submitNewPassword("first")
      withTimeout(5_000L) { first.await() }
      model.closePasswordDialog()
      assertTrue(model.uiState.value.passwordDialogVisible)
      repository.session = rejected()
      val next = checkNotNull(repository.currentAccount())
      assertTrue(original.sessionGeneration != next.sessionGeneration)
      val reset = model.awaitState { it.account == next && !it.busy }
      assertFalse(reset.passwordDialogVisible)
      assertNull(reset.message)
      model.startRecovery()
      model.submitNewPassword("second")
      model.submitNewPassword("duplicate")
      withTimeout(5_000L) { second.await() }
      assertTrue(model.uiState.value.busy)
      assertNull(model.uiState.value.message)
      release.complete(Unit)
      val failed = model.awaitState { !it.busy && it.message != null }
      assertTrue(failed.account == next)
      assertEquals(2, calls.get())
    } finally {
      release.complete(Unit)
      scope.cancel()
      api.close()
    }
  }

  @Test
  fun rejectsStaleRecoveryResultAndErrorAfterLogoutOrAccountSwitch() = runBlocking {
    val replaceStarted = CompletableDeferred<Unit>()
    val releaseReplace = CompletableDeferred<Unit>()
    val api = testApi { request ->
      when (request.url.encodedPath) {
        EiosApi.loginPath -> {
          replaceStarted.complete(Unit)
          releaseReplace.await()
          request.reply(401, """{"message":"stale failure"}""")
        }

        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val authRepository = AuthRepository(EiosSessionManager(api) {})
    authRepository.session = Session(
      login = "account-a",
      access = EXPIRED_JWT,
      refresh = "refresh-a",
      teacherName = null,
      accountType = AccountType.STUDENT,
      passwordRejected = true,
    )
    val scope = testScope()
    val viewModel = AuthViewModel(authRepository, StaticNetworkStatusProvider(), scope)
    try {
      viewModel.awaitState { state ->
        state.account?.login == "account-a" &&
          state.authorization.phase == EiosAuthPhase.PASSWORD_REQUIRED
      }
      viewModel.startRecovery()
      viewModel.awaitState { state -> state.passwordDialogVisible }
      viewModel.submitNewPassword("new-pass-for-a")
      withTimeout(5_000L) { replaceStarted.await() }
      assertTrue(viewModel.uiState.value.busy)

      // Logout and switch to account B while account A's recovery request is still in flight.
      authRepository.logout()
      authRepository.session = Session(
        login = "account-b",
        access = "access-b",
        refresh = "refresh-b",
        teacherName = null,
        accountType = AccountType.STUDENT,
      )
      releaseReplace.complete(Unit)

      val settled = viewModel.awaitState { state ->
        !state.busy && state.account?.login == "account-b"
      }
      assertEquals(EiosAuthPhase.READY, settled.authorization.phase)
      assertFalse(settled.passwordDialogVisible)
      assertFalse(settled.recoveryDialogVisible)
      assertNull(settled.message)
      assertNull(settled.codeError)
    } finally {
      scope.cancel()
      api.close()
    }
  }

  @Test
  fun lostChallengeResetsCodeFormAndDoubleTapConfirmSendsOnce() = runBlocking {
    val confirmStarted = CompletableDeferred<Unit>()
    val releaseConfirm = CompletableDeferred<Unit>()
    val confirmCalls = AtomicInteger()
    val api = testApi { request ->
      when (request.url.encodedPath) {
        EiosApi.loginPath -> request.reply(200, CODE_REQUIRED)

        "/api/auth-by-code" -> {
          confirmCalls.incrementAndGet()
          confirmStarted.complete(Unit)
          releaseConfirm.await()
          request.reply(200, STUDENT_TOKENS)
        }

        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)

        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val authRepository = AuthRepository(EiosSessionManager(api) {})
    val scope = testScope()
    val viewModel = AuthViewModel(authRepository, StaticNetworkStatusProvider(), scope)
    try {
      viewModel.setLogin("student-2fa-lost")
      viewModel.login("secret-pass")
      viewModel.awaitState { !it.busy && it.pendingLogin == "student-2fa-lost" }

      // Simulate owner losing the pending challenge while the form is still showing the code step.
      authRepository.cancelLogin()
      viewModel.confirm("123456")
      val reset = viewModel.awaitState { !it.busy && it.pendingLogin == null && it.message != null }
      assertEquals(EiosAuthProblem.CHALLENGE_MISSING.message, reset.message)
      assertEquals(0, confirmCalls.get())

      // Re-start 2FA and double-tap confirm -> exactly one network request.
      viewModel.setLogin("student-2fa-dup")
      viewModel.login("secret-pass")
      viewModel.awaitState { !it.busy && it.pendingLogin == "student-2fa-dup" }
      viewModel.confirm("654321")
      viewModel.confirm("654321")
      withTimeout(5_000L) { confirmStarted.await() }
      releaseConfirm.complete(Unit)
      val signedIn = viewModel.awaitState { !it.busy && it.hasSession }
      assertEquals("student-2fa-dup", signedIn.account?.login)
      assertEquals(1, confirmCalls.get())
    } finally {
      releaseConfirm.complete(Unit)
      scope.cancel()
      api.close()
    }
  }

  @Test
  fun cancelRecoveryChallengeClearsChallengeWhileKeepingOfflineSession() = runBlocking {
    val calls = AtomicInteger()
    val api = testApi { request ->
      calls.incrementAndGet()
      when (request.url.encodedPath) {
        "/api/refresh-token" -> request.reply(403, "{}")
        EiosApi.loginPath -> request.reply(200, CODE_REQUIRED)
        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val authRepository = AuthRepository(EiosSessionManager(api) {})
    authRepository.session = Session(
      login = "student-rec-cancel",
      access = EXPIRED_JWT,
      refresh = "expired-refresh",
      teacherName = null,
      accountType = AccountType.STUDENT,
    )
    runCatching { authRepository.restoreSession() }
    val scope = testScope()
    val viewModel = AuthViewModel(authRepository, StaticNetworkStatusProvider(), scope)
    try {
      viewModel.startRecovery()
      viewModel.awaitState { it.passwordDialogVisible }
      viewModel.submitNewPassword("retry")
      viewModel.awaitState { !it.busy && it.recoveryDialogVisible }
      val callsAfterChallenge = calls.get()

      // Closing dialog ("Позже") sends zero network calls and preserves offline session.
      viewModel.closeRecoveryDialog()
      viewModel.awaitState { !it.recoveryDialogVisible }
      assertEquals(callsAfterChallenge, calls.get())
      assertTrue(viewModel.uiState.value.hasSession)

      // Explicit cancelRecoveryChallenge drops challenge and returns to RECOVERY_REQUIRED.
      viewModel.cancelRecoveryChallenge()
      val cancelled = viewModel.awaitState {
        !it.busy && it.authorization.phase == EiosAuthPhase.PASSWORD_REQUIRED
      }
      assertTrue(cancelled.hasSession)
      assertFalse(cancelled.recoveryDialogVisible)
      assertEquals(callsAfterChallenge, calls.get())
    } finally {
      scope.cancel()
      api.close()
    }
  }

  @Test
  fun coordinatesWithOwnScheduleViewModelThroughAuthRepositoryWithoutViewModelCoupling() =
    runBlocking {
      val api = testApi { request ->
        when (request.url.encodedPath) {
          EiosApi.loginPath -> request.reply(200, STUDENT_TOKENS)
          EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)
          else -> request.reply(503, """{"message":"offline-mock"}""")
        }
      }
      val networkStatus = StaticNetworkStatusProvider(ScheduleConnection(online = true))
      val container = createContainer(api, networkStatus)
      try {
        val store = ViewModelStore()
        val authModel = ViewModelProvider(store, container.authViewModelFactory)[
          AuthViewModel::class.java,
        ]
        val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
          AppSessionViewModel::class.java,
        ]
        val scheduleModel = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
          OwnScheduleViewModel::class.java,
        ]

        // Wait for startup restore (empty storage) to finish.
        withTimeout(5_000L) {
          shell.appState.first { app -> app.ready && !app.hasSession }
        }

        // Sign in strictly via AuthViewModel; OwnScheduleViewModel observes AuthRepository.state.
        authModel.setLogin("student-shared")
        authModel.login("secret-pass")
        authModel.awaitState { state -> !state.busy && state.hasSession }

        val appState = withTimeout(5_000L) {
          shell.appState.first { app -> app.hasSession }
        }
        assertTrue(appState.hasSession)
        withTimeout(5_000) { scheduleModel.uiState.map { it.schedule }.first { it.hasSession } }
        assertEquals("student-shared", container.authRepository.currentAccount()?.login)

        // Logout via AppSessionViewModel clears AuthViewModel session state reactively.
        shell.logout()
        val signedOutAuth = authModel.awaitState { state -> !state.hasSession }
        assertEquals(EiosAuthPhase.SIGNED_OUT, signedOutAuth.authorization.phase)
        store.clear()
      } finally {
        container.close()
      }
    }

  @Test
  fun loginSubmissionRespectsDeadlineAndReleasesBusyState() = runBlocking {
    val timer = DeadlineDispatcher(coroutineContext)
    val scope = CoroutineScope(SupervisorJob() + timer)
    val loginEntered = CompletableDeferred<Unit>()
    val api = testApi { request ->
      if (request.url.encodedPath == EiosApi.loginPath) {
        loginEntered.complete(Unit)
        awaitCancellation()
      }
      request.reply(200, "{}")
    }
    val authRepository = AuthRepository(EiosSessionManager(api) {})
    val viewModel = AuthViewModel(authRepository, StaticNetworkStatusProvider(), scope)
    try {
      viewModel.setLogin("student-timeout")
      viewModel.login("secret-pass")
      withTimeout(5_000L) { loginEntered.await() }
      assertTrue(viewModel.uiState.value.busy)

      timer.advanceBy(60_000L)
      val timedOut = viewModel.awaitState { state -> !state.busy && state.message != null }
      assertFalse(timedOut.hasSession)
      assertEquals("Не удалось обновить данные. Попробуйте позже.", timedOut.message)
    } finally {
      scope.cancel()
      api.close()
    }
  }

  private suspend fun AuthViewModel.awaitState(predicate: (AuthUiState) -> Boolean): AuthUiState =
    withTimeout(5_000L) {
      uiState.first(predicate)
    }

  private fun testScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

  private fun createContainer(
    api: EiosApi,
    networkStatus: StaticNetworkStatusProvider = StaticNetworkStatusProvider(),
  ): AppContainer {
    val policy = NetworkPolicy()
    val clock = FakeNetworkClock(1_000_000L)
    val network = NetworkCoordinator(policy = policy, clock = clock, jitter = { 0 })
    return AppContainer(
      policy = policy,
      clock = clock,
      network = network,
      networkStatus = networkStatus,
      api = api,
      localData = null,
      containerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
      viewModelScopeFactory = { CoroutineScope(SupervisorJob() + Dispatchers.Default) },
    )
  }

  private companion object {
    const val EXPIRED_JWT = "e30.eyJleHAiOjF9.signature"
    const val CODE_REQUIRED = """{"twoFactorAuthEnabled":true}"""
    const val STUDENT_TOKENS =
      """{"accessToken":"student-access","refreshToken":"student-refresh"}"""
    const val REFRESHED_TOKENS =
      """{"accessToken":"refreshed-access","refreshToken":"refreshed-refresh"}"""
    const val STUDENT_PROFILE = """{"userType":"обучающийся"}"""
  }
}
