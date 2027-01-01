package ru.schedulekemsu.app

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.schedulekemsu.app.domain.model.EiosAuthPhase
import ru.schedulekemsu.app.presentation.auth.AuthViewModel
import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
import ru.schedulekemsu.app.presentation.profile.SubgroupViewModel
import ru.schedulekemsu.app.presentation.schedule.own.OwnScheduleViewModel
import ru.schedulekemsu.app.presentation.search.SearchViewModel
import ru.schedulekemsu.app.presentation.session.AppSessionViewModel
import ru.schedulekemsu.app.presentation.session.AppUiState
import ru.schedulekemsu.app.presentation.settings.SettingsViewModel
import ru.schedulekemsu.app.ui.auth.LoginCodeForm
import ru.schedulekemsu.app.ui.auth.LoginPasswordDialog
import ru.schedulekemsu.app.ui.auth.LoginScreen
import ru.schedulekemsu.app.ui.design.ScheduleAppTheme

class MainActivity : ComponentActivity() {
  private val appContainer by lazy { (application as KemsuApplication).appContainer }
  private val sessionModel by lazy {
    ViewModelProvider(
      this,
      appContainer.appSessionViewModelFactory
    )[AppSessionViewModel::class.java]
  }
  private val authModel by lazy {
    ViewModelProvider(this, appContainer.authViewModelFactory)[AuthViewModel::class.java]
  }
  private val subgroupModel by lazy {
    ViewModelProvider(this, appContainer.subgroupViewModelFactory)[SubgroupViewModel::class.java]
  }

  private val profileModel by lazy {
    ViewModelProvider(this, appContainer.profileViewModelFactory)[ProfileViewModel::class.java]
  }
  private val searchModel by lazy {
    ViewModelProvider(this, appContainer.searchViewModelFactory)[SearchViewModel::class.java]
  }
  private val settingsModel by lazy {
    ViewModelProvider(this, appContainer.settingsViewModelFactory)[SettingsViewModel::class.java]
  }
  private val ownScheduleModel by lazy {
    ViewModelProvider(
      this,
      appContainer.ownScheduleViewModelFactory
    )[OwnScheduleViewModel::class.java]
  }
  private var resumed by mutableStateOf(false)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    enableEdgeToEdge()
    val shell = sessionModel
    setContent {
      val theme by settingsModel.theme.collectAsStateWithLifecycle()
      val app by shell.appState.collectAsStateWithLifecycle()
      val session by appContainer.authRepository.state.collectAsStateWithLifecycle()
      val account = session.account?.takeIf {
        app.hasSession && app.account?.matchesScheduleAccount(it) == true
      }
      val showSchedule = account != null
      LaunchedEffect(showSchedule) {
        if (!showSchedule) {
          profileModel.onProfileScreenVisible(false)
        }
      }
      LaunchedEffect(shell, authModel) {
        shell.recoveryRequests.collect { authModel.startRecovery() }
      }
      ScheduleAppTheme(theme, hasHeader = showSchedule) {
        SideEffect {
          if (showSchedule && !app.preparingSchedule) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
          } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
          }
        }
        if (app.ready) {
          key(rememberAccountScope(account)) {
            val controller = rememberScheduleNavController(showSchedule)
            if (controller != null && account != null) {
              ScheduleAppNavigation(
                ownScheduleModel,
                profileModel,
                searchModel,
                settingsModel,
                controller,
                account,
                subgroups = { subgroupModel },
                externalFactory = appContainer::externalScheduleViewModelFactory,
                notices = authModel.recoveryNotices,
                onNotice = shell::showRecoveryNotice,
                onLogout = shell::logout,
              )
            }
          }
        }
        AuthRoute(
          authModel = authModel,
          app = app,
          showLogin = !showSchedule,
          showRecovery = resumed && showSchedule,
          onRetryLogout = shell::logout,
          onRetrySessionRestore = shell::retrySessionRestore,
          onCancelRecovery = shell::cancelPendingRefresh,
        )
      }
    }
  }

  override fun onStart() {
    super.onStart()
    ownScheduleModel.onScreenStarted()
    profileModel.onScreenStarted()
  }

  override fun onResume() {
    super.onResume()
    resumed = true
  }

  override fun onPause() {
    resumed = false
    super.onPause()
  }

  override fun onStop() {
    super.onStop()
    if (!isChangingConfigurations) {
      ownScheduleModel.onScreenStopped()
      profileModel.onScreenStopped()
    }
  }
}

@Composable
private fun AuthRoute(
  authModel: AuthViewModel,
  app: AppUiState,
  showLogin: Boolean,
  showRecovery: Boolean,
  onRetryLogout: () -> Unit,
  onRetrySessionRestore: () -> Unit,
  onCancelRecovery: () -> Unit,
) {
  if (!showLogin && !showRecovery) {
    return
  }
  val auth by authModel.uiState.collectAsStateWithLifecycle()
  if (showLogin) {
    LoginScreen(
      state = auth,
      onLoginChange = authModel::setLogin,
      onLogin = authModel::login,
      onConfirmCode = authModel::confirm,
      onResendCode = authModel::resendCode,
      onCancelCode = authModel::cancelCode,
      ready = app.ready,
      logoutPending = app.logoutPending,
      authStorageUnavailable = app.authStorageUnavailable,
      sessionBusy = app.sessionBusy,
      sessionMessage = app.sessionMessage,
      onRetryLogout = onRetryLogout,
      onRetrySessionRestore = onRetrySessionRestore,
    )
  }
  if (showRecovery) {
    when (auth.authorization.phase) {
      EiosAuthPhase.CODE_REQUIRED -> if (auth.recoveryDialogVisible) {
        LoginCodeForm(
          state = auth,
          submit = authModel::confirmRecovery,
          resend = authModel::requestRecoveryCode,
          cancel = {
            onCancelRecovery()
            authModel.closeRecoveryDialog()
          },
          dialog = true,
        )
      }

      EiosAuthPhase.PASSWORD_REQUIRED -> if (auth.passwordDialogVisible) {
        LoginPasswordDialog(
          state = auth,
          submit = authModel::submitRecoveryPassword,
          close = {
            onCancelRecovery()
            authModel.closePasswordDialog()
          },
        )
      }

      else -> Unit
    }
  }
}
