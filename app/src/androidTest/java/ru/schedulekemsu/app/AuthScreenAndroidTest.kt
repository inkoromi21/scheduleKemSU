package ru.schedulekemsu.app

import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.schedulekemsu.app.data.network.StaticNetworkStatusProvider
import ru.schedulekemsu.app.di.AppContainer
import ru.schedulekemsu.app.domain.model.AppThemeMode
import ru.schedulekemsu.app.presentation.auth.AuthViewModel
import ru.schedulekemsu.app.ui.auth.LoginCodeForm
import ru.schedulekemsu.app.ui.auth.LoginPasswordDialog
import ru.schedulekemsu.app.ui.auth.LoginScreen
import ru.schedulekemsu.app.ui.design.ScheduleAppTheme

@RunWith(AndroidJUnit4::class)
internal class AuthScreenAndroidTest {
  @get:Rule
  val compose = createComposeRule()

  @Test
  fun loginScreenDrivesTwoFactorLoginThroughAuthViewModel() {
    val container = createMockContainer { path ->
      when (path) {
        EiosApi.loginPath -> 200 to CODE_REQUIRED
        "/api/auth-by-code" -> 200 to STUDENT_TOKENS
        EiosSessionManager.PROFILE -> 200 to STUDENT_PROFILE
        else -> 404 to """{"message":"unexpected:$path"}"""
      }
    }
    val store = ViewModelStore()
    val viewModel = ViewModelProvider(store, container.authViewModelFactory)[
      AuthViewModel::class.java,
    ]
    try {
      compose.setContent {
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        ScheduleAppTheme(AppThemeMode.LIGHT, hasHeader = false) {
          LoginScreen(
            state = state,
            onLoginChange = viewModel::setLogin,
            onLogin = viewModel::login,
            onConfirmCode = viewModel::confirm,
            onResendCode = viewModel::resendCode,
            onCancelCode = viewModel::cancelCode,
          )
        }
      }

      compose.onNodeWithText("Вход").assertIsDisplayed()
      compose.onNodeWithContentDescription("Логин").performTextInput("student-ui")
      compose.onNodeWithContentDescription("Пароль").performTextInput("secret-pass")
      compose.onNodeWithContentDescription("Показать пароль").performClick()
      compose.onNodeWithContentDescription("Скрыть пароль").assertIsDisplayed()
      compose.onNodeWithText("Войти").performClick()

      compose.waitUntil(timeoutMillis = 5_000L) {
        viewModel.uiState.value.pendingLogin == "student-ui" && !viewModel.uiState.value.busy
      }
      compose.onNodeWithText("Подтвердите вход").assertIsDisplayed()
      compose.onNodeWithContentDescription("Код подтверждения").performTextInput("654321")
      compose.onNodeWithText("Подтвердить").performClick()

      compose.waitUntil(timeoutMillis = 5_000L) {
        viewModel.uiState.value.hasSession && !viewModel.uiState.value.busy
      }
      assertEquals("student-ui", container.authRepository.currentAccount()?.login)
      assertEquals(EiosAuthPhase.READY, viewModel.uiState.value.authorization.phase)
    } finally {
      store.clear()
      runBlocking { container.close() }
    }
  }

  @Test
  fun loginScreenCancelButtonReturnsFromTwoFactorToLoginForm() {
    val container = createMockContainer { path ->
      when (path) {
        EiosApi.loginPath -> 200 to CODE_REQUIRED
        else -> 404 to """{"message":"unexpected:$path"}"""
      }
    }
    val store = ViewModelStore()
    val viewModel = ViewModelProvider(store, container.authViewModelFactory)[
      AuthViewModel::class.java,
    ]
    try {
      compose.setContent {
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        ScheduleAppTheme(AppThemeMode.LIGHT, hasHeader = false) {
          LoginScreen(
            state = state,
            onLoginChange = viewModel::setLogin,
            onLogin = viewModel::login,
            onConfirmCode = viewModel::confirm,
            onResendCode = viewModel::resendCode,
            onCancelCode = viewModel::cancelCode,
          )
        }
      }

      compose.onNodeWithContentDescription("Логин").performTextInput("student-cancel")
      compose.onNodeWithContentDescription("Пароль").performTextInput("secret-pass")
      compose.onNodeWithText("Войти").performClick()

      compose.waitUntil(timeoutMillis = 5_000L) {
        viewModel.uiState.value.pendingLogin == "student-cancel" && !viewModel.uiState.value.busy
      }
      compose.onNodeWithText("Назад").performClick()

      compose.waitUntil(timeoutMillis = 5_000L) {
        viewModel.uiState.value.pendingLogin == null && !viewModel.uiState.value.busy
      }
      compose.onNodeWithText("Вход").assertIsDisplayed()
      assertNull(container.authRepository.currentAccount())
    } finally {
      store.clear()
      runBlocking { container.close() }
    }
  }

  @Test
  fun passwordDialogLaterButtonPreservesOfflineSessionAndAllowsReauthentication() {
    val container = createMockContainer { path ->
      when (path) {
        EiosApi.loginPath -> 200 to REFRESHED_TOKENS
        EiosSessionManager.PROFILE -> 200 to STUDENT_PROFILE
        else -> 404 to """{"message":"unexpected:$path"}"""
      }
    }
    container.authRepository.session = Session(
      login = "student-recovery",
      access = EXPIRED_JWT,
      refresh = "old-refresh",
      teacherName = null,
      accountType = AccountType.STUDENT,
      passwordRejected = true,
    )
    val store = ViewModelStore()
    val viewModel = ViewModelProvider(store, container.authViewModelFactory)[
      AuthViewModel::class.java,
    ]
    try {
      compose.setContent {
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        ScheduleAppTheme(AppThemeMode.LIGHT, hasHeader = false) {
          if (state.authorization.phase == EiosAuthPhase.PASSWORD_REQUIRED &&
            state.passwordDialogVisible
          ) {
            LoginPasswordDialog(
              state = state,
              submit = viewModel::submitNewPassword,
              close = viewModel::closePasswordDialog,
            )
          }
          if (state.authorization.phase == EiosAuthPhase.CODE_REQUIRED &&
            state.recoveryDialogVisible
          ) {
            LoginCodeForm(
              state = state,
              submit = viewModel::confirmRecovery,
              resend = viewModel::requestRecoveryCode,
              cancel = viewModel::closeRecoveryDialog,
              dialog = true,
            )
          }
        }
      }

      compose.runOnIdle { viewModel.startRecovery() }
      compose.onNodeWithText("Введите актуальный пароль ЭИОС").assertIsDisplayed()
      compose.onNodeWithText("Позже").performClick()

      compose.waitUntil(timeoutMillis = 5_000L) { !viewModel.uiState.value.passwordDialogVisible }
      assertTrue(viewModel.uiState.value.hasSession)
      assertEquals(EiosAuthPhase.PASSWORD_REQUIRED, viewModel.uiState.value.authorization.phase)

      compose.runOnIdle { viewModel.startRecovery() }
      compose.onNodeWithContentDescription("Пароль").performTextInput("new-password")
      compose.onNodeWithText("Войти").performClick()

      compose.waitUntil(timeoutMillis = 5_000L) {
        viewModel.uiState.value.authorization.phase == EiosAuthPhase.READY &&
          !viewModel.uiState.value.busy
      }
      assertFalse(viewModel.uiState.value.passwordDialogVisible)
      assertEquals("refreshed-access", container.authRepository.session?.access)
    } finally {
      store.clear()
      runBlocking { container.close() }
    }
  }

  @Test
  fun authViewModelLifecycleRecreationPreservesGlobalSessionInAppContainer() = runBlocking {
    val container = createMockContainer { path ->
      when (path) {
        EiosApi.loginPath -> 200 to STUDENT_TOKENS
        EiosSessionManager.PROFILE -> 200 to STUDENT_PROFILE
        else -> 404 to """{"message":"unexpected:$path"}"""
      }
    }
    try {
      val firstStore = ViewModelStore()
      val firstVm = ViewModelProvider(firstStore, container.authViewModelFactory)[
        AuthViewModel::class.java,
      ]
      firstVm.setLogin("student-recreate")
      firstVm.login("secret-pass")

      compose.waitUntil(timeoutMillis = 5_000L) {
        firstVm.uiState.value.hasSession && !firstVm.uiState.value.busy
      }
      val originalGeneration = firstVm.uiState.value.account?.sessionGeneration
      firstStore.clear()

      val secondStore = ViewModelStore()
      val secondVm = ViewModelProvider(secondStore, container.authViewModelFactory)[
        AuthViewModel::class.java,
      ]
      compose.waitUntil(timeoutMillis = 5_000L) {
        secondVm.uiState.value.hasSession &&
          secondVm.uiState.value.account?.login == "student-recreate"
      }
      assertEquals(originalGeneration, secondVm.uiState.value.account?.sessionGeneration)
      assertEquals(EiosAuthPhase.READY, secondVm.uiState.value.authorization.phase)
      secondStore.clear()
    } finally {
      container.close()
    }
  }

  @Test
  fun laterButtonInOfflineRecoveryPreservesSavedScheduleWithoutNetworkCallsOrSecretLeak() {
    var networkCalls = 0
    val container = createMockContainer { path ->
      networkCalls++
      404 to """{"message":"unexpected:$path"}"""
    }
    val savedSession = Session(
      login = "student-offline-later",
      access = EXPIRED_JWT,
      refresh = "old-refresh",
      teacherName = null,
      accountType = AccountType.STUDENT,
      passwordRejected = true,
    )
    container.authRepository.session = savedSession
    val cachedTable = TimeTable(
      choice = Choice(77, "ПИ-251", ScheduleKind.GROUP),
      body = Json.parseToJsonElement(SAMPLE_GROUP_SCHEDULE).jsonObject,
      week = null,
      personal = true,
    )
    assertTrue(
      container.cacheStore.seedLocalCache(
        listOf(cachedTable),
        LocalAcademicCalendar(null, emptyMap()),
      ),
    )
    val store = ViewModelStore()
    val viewModel = ViewModelProvider(store, container.authViewModelFactory)[
      AuthViewModel::class.java,
    ]
    try {
      compose.setContent {
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        ScheduleAppTheme(AppThemeMode.LIGHT, hasHeader = false) {
          if (state.authorization.phase == EiosAuthPhase.PASSWORD_REQUIRED &&
            state.passwordDialogVisible
          ) {
            LoginPasswordDialog(
              state = state,
              submit = viewModel::submitNewPassword,
              close = viewModel::closePasswordDialog,
            )
          }
        }
      }

      compose.runOnIdle { viewModel.startRecovery() }
      compose.onNodeWithText("Введите актуальный пароль ЭИОС").assertIsDisplayed()
      compose.onNodeWithContentDescription("Пароль").performTextInput("top-secret-password")
      assertFalse(viewModel.uiState.value.toString().contains("top-secret-password"))
      compose.onNodeWithText("Позже").performClick()

      compose.waitUntil(timeoutMillis = 5_000L) { !viewModel.uiState.value.passwordDialogVisible }
      assertEquals(0, networkCalls)
      assertTrue(viewModel.uiState.value.hasSession)
      assertEquals(
        "Офлайн-занятие",
        container.cacheStore.localCache.value.schedules
          .single()
          .days
          .single()
          .lessons
          .single()
          .subject,
      )
      assertFalse(viewModel.uiState.value.toString().contains("top-secret-password"))

      // Re-opening after "Позже" still works without triggering background network calls.
      compose.runOnIdle { viewModel.startRecovery() }
      compose.onNodeWithText("Введите актуальный пароль ЭИОС").assertIsDisplayed()
      assertEquals(0, networkCalls)
    } finally {
      store.clear()
      runBlocking { container.close() }
    }
  }

  private fun createMockContainer(responder: (path: String) -> Pair<Int, String>): AppContainer {
    val policy = NetworkPolicy()
    val clock = SystemNetworkClock
    val network = NetworkCoordinator(policy = policy, clock = clock, jitter = { 0 })
    val engine = MockEngine { request ->
      val (status, body) = responder(request.url.encodedPath)
      respond(
        content = body,
        status = HttpStatusCode.fromValue(status),
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
      )
    }
    val api = EiosApi(
      androidVersion = "15",
      version = "test",
      baseUrl = "https://api-next.kemsu.ru/",
      client = HttpClient(engine),
      coordinator = network,
      browser = false,
    )
    return AppContainer(
      policy = policy,
      clock = clock,
      network = network,
      networkStatus = StaticNetworkStatusProvider(ScheduleConnection(online = true)),
      api = api,
      localData = null,
      containerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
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
    const val SAMPLE_GROUP_SCHEDULE =
      """{"success":true,"result":{""" +
        """"WeekList":[{"DayNum":1,"DayName":"Понедельник"}],""" +
        """"CoupleList":[{"Num":1,"Description":"08:30–10:00"}],""" +
        """"Table":{"weekDay1":{"coupleAll1":""" +
        """[{"DiscName":"Офлайн-занятие","AuditoryName":"101"}],""" +
        """"coupleOdd1":[],"coupleEven1":[]}}}}"""
  }
}
