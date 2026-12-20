package ru.schedulekemsu.app.ui.auth

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.delay
import ru.schedulekemsu.app.R
import ru.schedulekemsu.app.ScheduleViewModel
import ru.schedulekemsu.app.ui.state.AuthUiState
import ru.schedulekemsu.app.ui.design.KemsuButton
import ru.schedulekemsu.app.ui.design.KemsuCard
import ru.schedulekemsu.app.ui.design.KemsuDarkColors
import ru.schedulekemsu.app.ui.design.KemsuDialog
import ru.schedulekemsu.app.ui.design.KemsuDimensions
import ru.schedulekemsu.app.ui.design.KemsuIcon
import ru.schedulekemsu.app.ui.design.KemsuLineIcon
import ru.schedulekemsu.app.ui.design.KemsuLoadingSkeleton
import ru.schedulekemsu.app.ui.design.KemsuShape
import ru.schedulekemsu.app.ui.design.LocalKemsuColors

@Composable
internal fun LoginScreen(state: AuthUiState, model: ScheduleViewModel) {
    val colors = MaterialTheme.colorScheme
    val hasLoginForm = state.ready && !state.logoutPending &&
        !state.authStorageUnavailable && state.pendingLogin == null
    val hasCodeForm = state.ready && !state.logoutPending &&
        !state.authStorageUnavailable && state.pendingLogin != null
    val title = when {
        state.logoutPending -> "Выход из аккаунта"
        state.authStorageUnavailable -> "Восстановление входа"
        hasCodeForm -> "Подтвердите вход"
        else -> "Вход"
    }
    Box(
        Modifier.fillMaxSize().background(colors.background).imePadding()
            .windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            Modifier.widthIn(max = KemsuDimensions.AuthContentWidth).fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = KemsuDimensions.FormInset)
                .padding(top = 54.dp, bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Image(
                painterResource(R.drawable.kemsu_logo),
                contentDescription = "Кемеровский государственный университет",
                modifier = Modifier.widthIn(max = 200.dp).fillMaxWidth().aspectRatio(310f / 126f),
                colorFilter = ColorFilter.tint(colors.onBackground)
            )
            Spacer(Modifier.height(32.dp))
            Text(
                title, Modifier.semantics { heading() },
                color = if (LocalKemsuColors.current == KemsuDarkColors) Color.White else Color.Black,
                style = MaterialTheme.typography.headlineLarge, textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(24.dp))
            Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.SectionGap)) {
                when {
                    !state.ready -> KemsuLoadingSkeleton()
                    state.logoutPending -> {
                        KemsuButton("Повторить выход", model::logout, Modifier.fillMaxWidth(), enabled = !state.busy)
                    }
                    state.authStorageUnavailable -> {
                        KemsuButton("Повторить", model::retrySessionRestore, Modifier.fillMaxWidth(), enabled = !state.busy)
                    }
                    hasLoginForm -> LoginForm(state.login, !state.busy, model::setLogin, model::login)
                    else -> LoginCodeForm(state, model::confirm, model::resendCode, model::cancelCode)
                }
                val problem = state.authorization.problem?.message
                    ?.takeIf { !state.busy && hasLoginForm }
                listOfNotNull(problem, state.message).distinct().forEach { AuthNotice(it) }
                if (state.busy && state.ready) {
                    KemsuLoadingSkeleton()
                }
            }
        }
    }
}

@Composable
private fun LoginForm(login: String, enabled: Boolean, setLogin: (String) -> Unit, submit: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var password by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val canSubmit = enabled && login.isNotBlank() && password.isNotEmpty()
    val loginAction = {
        if (canSubmit) {
            focus.clearFocus()
            val submitted = password
            password = ""
            passwordVisible = false
            submit(submitted)
        }
    }
    Column {
        AuthField(
            label = "Логин", placeholder = "Введите логин", value = login, onValueChange = setLogin, enabled = enabled,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
            icon = KemsuIcon.Profile
        )
        Spacer(Modifier.height(11.dp))
        AuthField(
            label = "Пароль", placeholder = "Введите пароль", value = password, onValueChange = { password = it },
            enabled = enabled,
            visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { loginAction() }),
            icon = KemsuIcon.Lock,
            action = {
                val description = if (passwordVisible) "Скрыть пароль" else "Показать пароль"
                IconButton(
                    onClick = { passwordVisible = !passwordVisible },
                    modifier = Modifier.semantics { contentDescription = description },
                    enabled = enabled
                ) {
                    KemsuLineIcon(if (passwordVisible) KemsuIcon.EyeOff else KemsuIcon.Eye, tint = colors.onSurfaceVariant)
                }
            }
        )
        Spacer(Modifier.height(15.dp))
        Button(
            onClick = loginAction,
            modifier = Modifier.fillMaxWidth().heightIn(min = KemsuDimensions.TouchTarget),
            enabled = canSubmit,
            shape = KemsuShape.Card,
            colors = ButtonDefaults.buttonColors(
                containerColor = colors.secondaryContainer,
                contentColor = colors.onSecondaryContainer,
                disabledContainerColor = colors.secondaryContainer.copy(alpha = 0.65f),
                disabledContentColor = colors.onSecondaryContainer.copy(alpha = 0.75f)
            )
        ) { Text("Войти", style = MaterialTheme.typography.labelLarge) }
    }
}

@Composable
private fun AuthField(
    label: String,
    placeholder: String,
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
    keyboardOptions: KeyboardOptions,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    hasError: Boolean = false,
    icon: KemsuIcon? = null,
    action: (@Composable () -> Unit)? = null,
    showLabel: Boolean = true
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val borderColor = when {
        hasError -> colors.error
        focused -> colors.primary
        else -> colors.outlineVariant
    }
    val inputStyle = MaterialTheme.typography.bodyMedium
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        if (showLabel) {
            Text(label, Modifier.clearAndSetSemantics {}, color = colors.onSurface, style = MaterialTheme.typography.labelMedium)
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
            enabled = enabled,
            singleLine = true,
            textStyle = inputStyle.copy(color = if (enabled) colors.onSurface else colors.onSurfaceVariant),
            visualTransformation = visualTransformation,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            interactionSource = interaction,
            cursorBrush = SolidColor(if (hasError) colors.error else colors.primary),
            decorationBox = { input ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = if (icon == null) KemsuDimensions.AuthFieldHeight
                        else KemsuDimensions.TouchTarget)
                        .clip(KemsuShape.Field).background(colors.surfaceContainerLow)
                        .border(KemsuDimensions.Border, borderColor, KemsuShape.Field)
                        .padding(start = 13.dp, end = if (action == null) 13.dp else 0.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    icon?.let { KemsuLineIcon(it, tint = colors.onSurfaceVariant) }
                    Box(Modifier.weight(1f).padding(vertical = 9.dp), contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty()) {
                            Text(
                                placeholder, Modifier.clearAndSetSemantics {},
                                color = colors.onSurfaceVariant, style = inputStyle, maxLines = 1
                            )
                        }
                        input()
                    }
                    action?.invoke()
                }
            }
        )
    }
}

@Composable
private fun AuthNotice(message: String) {
    val colors = MaterialTheme.colorScheme
    KemsuCard(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        containerColor = colors.errorContainer
    ) {
        Text(message, color = colors.onErrorContainer, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun LoginPasswordDialog(state: AuthUiState, submit: (String) -> Unit, close: () -> Unit) {
    var password by remember { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val canSubmit = !state.busy && password.isNotEmpty()
    val submitPassword = {
        if (canSubmit) {
            focus.clearFocus()
            val entered = password
            password = ""
            submit(entered)
        }
    }
    val error = if (!state.busy) state.authorization.problem?.message ?: state.message else null
    KemsuDialog(
        onDismissRequest = close,
        title = { Text("Введите актуальный пароль ЭИОС") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap)
            ) {
                AuthField(
                    label = "Пароль", placeholder = "Введите пароль", value = password, onValueChange = { password = it },
                    enabled = !state.busy, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submitPassword() }), hasError = error != null
                )
                error?.let { AuthNotice(it) }
                if (state.busy) KemsuLoadingSkeleton()
            }
        },
        confirmButton = { KemsuButton("Войти", submitPassword, enabled = canSubmit) },
        dismissButton = { KemsuButton("Позже", close, enabled = !state.busy, secondary = true) },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
    )
}

@Composable
internal fun LoginCodeForm(
    state: AuthUiState,
    submit: (String) -> Unit,
    resend: () -> Unit,
    cancel: () -> Unit,
    dialog: Boolean = false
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
    val requestNewCode = {
        code = ""
        resend()
    }
    val error = if (!state.busy) state.codeError ?: state.authorization.problem?.message else null
    val fields: @Composable () -> Unit = {
        AuthField(
            label = "Код подтверждения", placeholder = if (dialog) "Введите код из письма" else "Введите код",
            value = code, onValueChange = { code = it },
            enabled = enabled && !state.codeExpired, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { confirm() }), hasError = error != null, showLabel = !dialog
        )
        error?.let { AuthNotice(it) }
    }
    if (dialog) {
        val authorization = state.authorization
        val deadline = authorization.resendAvailableAt
        var seconds by remember(deadline) { mutableLongStateOf(authorization.resendSecondsRemaining) }
        LaunchedEffect(deadline) {
            while (seconds > 0) {
                delay(250)
                seconds = authorization.resendSecondsRemaining
            }
        }
        Dialog(
            onDismissRequest = cancel,
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, usePlatformDefaultWidth = false)
        ) {
            Surface(
                modifier = Modifier.padding(horizontal = 24.dp).widthIn(max = 360.dp).fillMaxWidth(),
                shape = KemsuShape.Dialog,
                color = MaterialTheme.colorScheme.surface
            ) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    IconButton(
                        onClick = cancel,
                        modifier = Modifier.align(Alignment.End).semantics { contentDescription = "Закрыть" },
                        enabled = enabled
                    ) {
                        KemsuLineIcon(KemsuIcon.Close)
                    }
                    Text(
                        "Подтвердите вход", Modifier.fillMaxWidth().semantics { heading() },
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(16.dp))
                    fields()
                    Spacer(Modifier.height(KemsuDimensions.SectionGap))
                    KemsuButton(
                        title = "Подтвердить",
                        onClick = confirm,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = canSubmit,
                        secondary = true,
                        emphasizeDisabled = true
                    )
                    if (seconds > 0) {
                        val time = "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
                        Row(
                            Modifier.heightIn(min = KemsuDimensions.TouchTarget),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            KemsuLineIcon(KemsuIcon.Clock)
                            Text("Отправить код заново через $time", style = MaterialTheme.typography.bodyMedium)
                        }
                    } else {
                        Spacer(Modifier.height(KemsuDimensions.Gap))
                        val colors = MaterialTheme.colorScheme
                        Button(
                            onClick = requestNewCode,
                            enabled = enabled,
                            modifier = Modifier.fillMaxWidth().heightIn(min = KemsuDimensions.TouchTarget),
                            shape = KemsuShape.Card,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.onSurface.copy(alpha = 0.12f),
                                contentColor = colors.onSurface,
                                disabledContainerColor = colors.onSurface.copy(alpha = 0.08f),
                                disabledContentColor = colors.onSurfaceVariant
                            )
                        ) {
                            Text("Запросить снова", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                    state.message?.takeIf { it != error && !state.busy }?.let { AuthNotice(it) }
                    if (state.busy) KemsuLoadingSkeleton()
                }
            }
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.SectionGap)) {
            fields()
            KemsuButton("Подтвердить", confirm, Modifier.fillMaxWidth(), enabled = canSubmit)
            KemsuButton("Запросить новый код", requestNewCode, Modifier.fillMaxWidth(), enabled, secondary = true)
            KemsuButton("Назад", cancel, Modifier.fillMaxWidth(), enabled, secondary = true)
        }
    }
}
