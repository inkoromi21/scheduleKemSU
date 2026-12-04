package ru.schedulekemsu.app

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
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
            MaterialTheme(colorScheme = lightColorScheme(
                primary = Color.Black,
                onPrimary = Color.White,
                background = Color.White,
                onBackground = Color.Black,
                surface = Color.White,
                onSurface = Color.Black,
                onSurfaceVariant = Color.Black,
                outline = Color(0xFF777777),
                outlineVariant = Color(0xFFB8B8B8)
            )) {
                val state by model.state.collectAsStateWithLifecycle()
                SideEffect {
                    if (state.hasSession && !state.preparingSchedule) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    else window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
                when {
                    state.hasSession && !state.preparingSchedule -> ScheduleScreen(state, model)
                    state.ready -> LoginScreen(state, model)
                    else -> Scaffold { }
                }
                if (resumed && state.hasSession) {
                    when (state.authorization.phase) {
                        EiosAuthPhase.CODE_REQUIRED -> if (state.recoveryDialogVisible) {
                            CodeForm(state, model::confirmRecovery, model::resendCode, model::closeRecoveryDialog, dialog = true)
                        }
                        EiosAuthPhase.PASSWORD_REQUIRED -> if (state.passwordDialogVisible) {
                            PasswordDialog(state, model::submitNewPassword, model::closePasswordDialog)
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

@Composable
internal fun ScreenTitle(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
}

@Composable
private fun LoginScreen(state: ScreenState, model: ScheduleViewModel) {
    Scaffold(Modifier.imePadding()) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            ScreenTitle("Вход в ЭИОС")
            Text("КемГУ")
            Spacer(Modifier.height(12.dp))
            if (state.logoutPending) {
                TextButton(model::logout, enabled = !state.busy) { Text("Повторить выход") }
            } else if (state.preparingSchedule) {
                if (state.personalSyncActive) {
                    Text("Загружаем личное расписание")
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    when (state.authorization.phase) {
                        EiosAuthPhase.CODE_REQUIRED -> TextButton(model::openRecoveryDialog) { Text("Ввести код") }
                        EiosAuthPhase.PASSWORD_REQUIRED -> TextButton(model::openPasswordDialog) { Text("Ввести пароль") }
                        else -> TextButton(model::retryInitialSchedule) { Text("Повторить загрузку") }
                    }
                    if (state.hasLocalDirectory) {
                        TextButton(model::openLocalDirectory) { Text("Открыть сохранённые расписания") }
                    }
                }
                TextButton(model::logout, enabled = !state.busy) { Text("Выйти") }
            } else if (state.authStorageUnavailable) {
                TextButton(model::retrySessionRestore, enabled = !state.busy) { Text("Повторить") }
            } else if (state.pendingLogin == null) {
                LoginForm(state.login, !state.busy, model::setLogin, model::login)
                if (!state.busy) state.authorization.problem?.let { Text(it.message) }
            } else {
                CodeForm(state, model::confirm, model::resendCode, model::cancelCode)
            }
            state.message?.let { Text(it) }
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun PasswordDialog(state: ScreenState, submit: (String) -> Unit, close: () -> Unit) {
    var password by remember { mutableStateOf("") }
    val canSubmit = !state.busy && password.isNotEmpty()
    val submitPassword = {
        if (canSubmit) {
            val entered = password
            password = ""
            submit(entered)
        }
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Введите актуальный пароль ЭИОС") },
        text = {
            val error = if (!state.busy) state.authorization.problem?.message ?: state.message else null
            OutlinedTextField(
                password, { password = it }, Modifier.fillMaxWidth(), enabled = !state.busy,
                label = { Text("Пароль") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                isError = error != null,
                supportingText = if (error != null) ({ Text(error) }) else null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submitPassword() })
            )
        },
        confirmButton = { TextButton(submitPassword, enabled = canSubmit) { Text("Войти") } },
        dismissButton = { TextButton(close, enabled = !state.busy) { Text("Закрыть") } },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
    )
}

@Composable
private fun LoginForm(login: String, enabled: Boolean, setLogin: (String) -> Unit, submit: (String) -> Unit) {
    var password by remember { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val canSubmit = enabled && login.isNotBlank() && password.isNotEmpty()
    val loginAction = {
        if (canSubmit) {
            focus.clearFocus()
            val submitted = password
            password = ""
            submit(submitted)
        }
    }
    OutlinedTextField(
        login, setLogin, Modifier.fillMaxWidth(), enabled = enabled,
        label = { Text("Логин") }, singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next)
    )
    OutlinedTextField(
        password, { password = it }, Modifier.fillMaxWidth(), enabled = enabled,
        label = { Text("Пароль") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { loginAction() })
    )
    PrimaryButton("Войти", canSubmit, loginAction)
}

@Composable
private fun CodeForm(
    state: ScreenState, submit: (String) -> Unit, resend: () -> Unit, cancel: () -> Unit, dialog: Boolean = false
) {
    var code by remember { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val enabled = !state.busy
    val canSubmit = enabled && !state.codeExpired && code.isNotBlank()
    val confirm = {
        if (canSubmit) {
            focus.clearFocus()
            val submitted = code
            code = ""
            submit(submitted)
        }
    }
    val fields: @Composable () -> Unit = {
        val error = if (!state.busy) state.codeError ?: state.authorization.problem?.message else null
        OutlinedTextField(
            code, { code = it }, Modifier.fillMaxWidth(), enabled = enabled && !state.codeExpired,
            label = { Text("Код подтверждения") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            isError = error != null,
            supportingText = if (error != null) ({ Text(error) }) else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { confirm() })
        )
        TextButton(
            onClick = { code = ""; resend() },
            enabled = enabled
        ) { Text("Запросить новый код") }
    }
    if (dialog) {
        AlertDialog(
            onDismissRequest = cancel,
            title = { Text("Подтвердите вход в ЭИОС") },
            text = { Column { fields() } },
            confirmButton = { TextButton(confirm, enabled = canSubmit) { Text("Подтвердить") } },
            dismissButton = { TextButton(cancel, enabled = enabled) { Text("Закрыть") } },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
        )
    } else {
        fields()
        PrimaryButton("Подтвердить", canSubmit, confirm)
        TextButton(cancel, enabled = enabled) { Text("Назад") }
    }
}

@Composable
private fun PrimaryButton(title: String, enabled: Boolean, action: () -> Unit) {
    Button(
        action, Modifier.fillMaxWidth().height(48.dp), enabled = enabled,
        shape = RoundedCornerShape(4.dp),
        colors = ButtonDefaults.buttonColors(disabledContainerColor = Color.Black, disabledContentColor = Color(0xFFCCCCCC))
    ) {
        Text(title, fontWeight = FontWeight.Bold)
    }
}
