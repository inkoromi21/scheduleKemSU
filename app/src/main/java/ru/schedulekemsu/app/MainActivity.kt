package ru.schedulekemsu.app

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[ScheduleViewModel::class.java] }
    private var resumed by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        setContent {
            val theme by model.theme.collectAsStateWithLifecycle()
            val state by model.state.collectAsStateWithLifecycle()
            val showSchedule = state.hasSession && !state.logoutPending
            ScheduleAppTheme(theme, lightHeader = showSchedule) {
                SideEffect {
                    if (state.hasSession && !state.preparingSchedule) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    else window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
                when {
                    showSchedule -> ScheduleScreen(state, model)
                    else -> LoginScreen(state, model)
                }
                if (resumed && state.hasSession) {
                    when (state.authorization.phase) {
                        EiosAuthPhase.CODE_REQUIRED -> if (state.recoveryDialogVisible) {
                            LoginCodeForm(
                                state, model::confirmRecovery, model::requestRecoveryCode, model::closeRecoveryDialog,
                                dialog = true
                            )
                        }
                        EiosAuthPhase.PASSWORD_REQUIRED -> if (state.passwordDialogVisible) {
                            LoginPasswordDialog(state, model::submitNewPassword, model::closePasswordDialog)
                        }
                        else -> Unit
                    }
                }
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
