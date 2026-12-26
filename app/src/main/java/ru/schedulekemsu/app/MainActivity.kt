package ru.schedulekemsu.app

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.schedulekemsu.app.ui.auth.LoginCodeForm
import ru.schedulekemsu.app.ui.auth.LoginPasswordDialog
import ru.schedulekemsu.app.ui.auth.LoginScreen
import ru.schedulekemsu.app.ui.design.ScheduleAppTheme
import ru.schedulekemsu.app.ui.schedule.ScheduleScreen

class MainActivity : ComponentActivity() {
  private val model by lazy {
    val factory = (application as KemsuApplication).appContainer.scheduleViewModelFactory
    ViewModelProvider(this, factory)[ScheduleViewModel::class.java]
  }
    private var resumed by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        setContent {
            val theme by model.theme.collectAsStateWithLifecycle()
            val app by model.appState.collectAsStateWithLifecycle()
            val showSchedule = app.hasSession && !app.logoutPending
            val navController = rememberScheduleNavController(showSchedule)
            ScheduleAppTheme(theme, hasHeader = showSchedule) {
                SideEffect {
                    if (app.hasSession && !app.preparingSchedule) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    else window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
                if (showSchedule && navController != null) ScheduleRoute(model, navController)
                AuthRoute(model, showLogin = !showSchedule, showRecovery = resumed && app.hasSession)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        model.onScreenStarted()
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
        if (!isChangingConfigurations) model.onScreenStopped()
    }
}

@Composable
private fun AuthRoute(model: ScheduleViewModel, showLogin: Boolean, showRecovery: Boolean) {
    if (!showLogin && !showRecovery) return
    val auth by model.authState.collectAsStateWithLifecycle()
    if (showLogin) LoginScreen(auth, model)
    if (showRecovery) {
        when (auth.authorization.phase) {
            EiosAuthPhase.CODE_REQUIRED -> if (auth.recoveryDialogVisible) {
                LoginCodeForm(
                    auth, model::confirmRecovery, model::requestRecoveryCode, model::closeRecoveryDialog,
                    dialog = true
                )
            }
            EiosAuthPhase.PASSWORD_REQUIRED -> if (auth.passwordDialogVisible) {
                LoginPasswordDialog(auth, model::submitNewPassword, model::closePasswordDialog)
            }
            else -> Unit
        }
    }
}

@Composable
private fun ScheduleRoute(model: ScheduleViewModel, navController: androidx.navigation.NavHostController) {
    val schedule by model.scheduleState.collectAsStateWithLifecycle()
    ScheduleScreen(schedule, model, navController)
}
