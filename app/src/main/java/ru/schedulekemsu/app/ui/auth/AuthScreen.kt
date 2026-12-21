package ru.schedulekemsu.app.ui.auth

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.ColorFilter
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.delay
import ru.schedulekemsu.app.R
import ru.schedulekemsu.app.ScheduleViewModel
import ru.schedulekemsu.app.EiosAuthProblem
import ru.schedulekemsu.app.ui.state.AuthUiState
import ru.schedulekemsu.app.ui.design.KemsuButton
import ru.schedulekemsu.app.ui.design.KemsuCard
import ru.schedulekemsu.app.ui.design.KemsuDimensions
import ru.schedulekemsu.app.ui.design.KemsuIcon
import ru.schedulekemsu.app.ui.design.KemsuLineIcon
import ru.schedulekemsu.app.ui.design.KemsuLoadingSkeleton
import ru.schedulekemsu.app.ui.design.KemsuShape
import ru.schedulekemsu.app.ui.design.KemsuTextField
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
                .padding(top = KemsuDimensions.AuthLogoTop, bottom = KemsuDimensions.SectionGap),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Image(
                painterResource(R.drawable.kemsu_logo),
                contentDescription = "Кемеровский государственный университет",
                modifier = Modifier.widthIn(max = KemsuDimensions.AuthLogoWidth).fillMaxWidth().aspectRatio(310f / 126f),
                colorFilter = ColorFilter.tint(LocalKemsuColors.current.logo)
            )
            Spacer(Modifier.height(KemsuDimensions.AuthLogoBottom))
            Text(
                title, Modifier.semantics { heading() },
                color = colors.onBackground,
                style = MaterialTheme.typography.headlineLarge, textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(KemsuDimensions.AuthTitleGap))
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
                val problem = state.authorizationNotice
                    ?.takeIf { !state.busy && hasLoginForm && state.message == null }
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
        Spacer(Modifier.height(KemsuDimensions.AuthFieldGap))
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
                    modifier = Modifier.size(
                        width = KemsuDimensions.TouchTarget,
                        height = KemsuDimensions.AuthFieldHeight
                    ).semantics { contentDescription = description },
                    enabled = enabled
                ) {
                    KemsuLineIcon(
                        if (passwordVisible) KemsuIcon.EyeOff else KemsuIcon.Eye,
                        Modifier.padding(
                            start = KemsuDimensions.TouchTarget - KemsuDimensions.Icon - KemsuDimensions.FieldInset * 2
                        ),
                        tint = if (enabled) colors.onSurfaceVariant
                            else colors.onSurfaceVariant.copy(alpha = LocalKemsuColors.current.disabledIconAlpha)
                    )
                }
            }
        )
        Spacer(Modifier.height(KemsuDimensions.AuthActionGap))
        KemsuButton("Войти", loginAction, Modifier.fillMaxWidth(), enabled = canSubmit, loading = !enabled)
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
    KemsuTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
        enabled = enabled,
        label = if (!showLabel) null else {
            {
                Text(
                    label, Modifier.clearAndSetSemantics {},
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        },
        placeholder = { Text(placeholder, Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.bodyMedium) },
        leadingIcon = if (icon == null) null else { { KemsuLineIcon(icon) } },
        trailingIcon = action,
        isError = hasError,
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        singleLine = true,
        minHeight = KemsuDimensions.AuthFieldHeight
    )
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
    val error = if (!state.busy) state.message ?: state.authorizationNotice else null
    RecoveryDialog(
        title = "Введите актуальный пароль ЭИОС",
        onDismissRequest = close
    ) {
        AuthField(
            label = "Пароль", placeholder = "Введите пароль", value = password, onValueChange = { password = it },
            enabled = !state.busy, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submitPassword() }), hasError = error != null,
            icon = KemsuIcon.Lock
        )
        if (error != null || state.busy) Spacer(Modifier.height(KemsuDimensions.RowGap))
        error?.let { AuthNotice(it) }
        if (state.busy) KemsuLoadingSkeleton()
        Spacer(Modifier.height(KemsuDimensions.AuthActionGap))
        KemsuButton("Войти", submitPassword, Modifier.fillMaxWidth(), enabled = canSubmit, loading = state.busy)
        Spacer(Modifier.height(KemsuDimensions.AuthButtonGap))
        KemsuButton("Позже", close, Modifier.fillMaxWidth(), enabled = !state.busy, secondary = true)
    }
}

@Composable
private fun RecoveryDialog(
    title: String,
    onDismissRequest: () -> Unit,
    closeEnabled: Boolean? = null,
    content: @Composable () -> Unit
) {
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.imePadding().windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = KemsuDimensions.ScreenInset, vertical = KemsuDimensions.SectionGap)
                .widthIn(max = KemsuDimensions.RecoveryWidth).fillMaxWidth(),
            shape = KemsuShape.Dialog,
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(
                Modifier.verticalScroll(rememberScrollState())
                    .padding(horizontal = KemsuDimensions.FormInset, vertical = KemsuDimensions.ScreenInset)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        title, Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.headlineSmall
                    )
                    if (closeEnabled != null) {
                        IconButton(
                            onClick = onDismissRequest,
                            modifier = Modifier.semantics { contentDescription = "Закрыть" },
                            enabled = closeEnabled
                        ) {
                            KemsuLineIcon(KemsuIcon.Close)
                        }
                    }
                }
                Spacer(Modifier.height(KemsuDimensions.SectionGap))
                content()
            }
        }
    }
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
    val error = if (!state.busy) state.codeError ?: state.authorizationNotice else null
    val authorization = state.authorization
    val deadline = authorization.resendAvailableAt
    var seconds by remember(deadline) { mutableLongStateOf(authorization.resendSecondsRemaining) }
    LaunchedEffect(deadline) {
        while (seconds > 0) {
            delay(250)
            seconds = authorization.resendSecondsRemaining
        }
    }
    val time = "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
    val fields: @Composable () -> Unit = {
        if (!dialog && !state.codeExpired) {
            Text(
                "Код отправлен на почту ЭИОС",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(Modifier.height(KemsuDimensions.AuthHintGap))
        }
        AuthField(
            label = "Код подтверждения", placeholder = if (dialog) "Введите код из письма" else "Введите код",
            value = code, onValueChange = { code = it },
            enabled = enabled && !state.codeExpired, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { confirm() }), hasError = error != null, showLabel = !dialog,
            icon = KemsuIcon.Mail
        )
        if (error != null) {
            Spacer(Modifier.height(KemsuDimensions.RowGap))
            AuthNotice(error)
        }
        Spacer(Modifier.height(KemsuDimensions.AuthActionGap))
        KemsuButton("Подтвердить", confirm, Modifier.fillMaxWidth(), enabled = canSubmit)
    }
    if (dialog) {
        RecoveryDialog("Подтвердите вход", onDismissRequest = cancel, closeEnabled = enabled) {
            fields()
            Spacer(Modifier.height(KemsuDimensions.AuthButtonGap))
            if (seconds > 0) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = KemsuDimensions.TouchTarget),
                    horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.RowGap),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    KemsuLineIcon(KemsuIcon.Clock, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        "Отправить код заново через $time",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            } else {
                KemsuButton("Запросить снова", requestNewCode, Modifier.fillMaxWidth(), enabled, secondary = true)
            }
            state.message?.takeIf { it != error && !state.busy }?.let { AuthNotice(it) }
            if (state.busy) KemsuLoadingSkeleton()
        }
    } else {
        Column(Modifier.fillMaxWidth()) {
            fields()
            Spacer(Modifier.height(KemsuDimensions.AuthButtonGap))
            KemsuButton(
                title = if (seconds > 0) "Запросить новый код через $time" else "Запросить новый код",
                onClick = requestNewCode,
                modifier = Modifier.fillMaxWidth(),
                enabled = enabled && seconds == 0L,
                secondary = true,
                emphasizeDisabled = seconds > 0
            )
            Spacer(Modifier.height(KemsuDimensions.AuthButtonGap))
            KemsuButton("Назад", cancel, Modifier.fillMaxWidth(), enabled, secondary = true)
        }
    }
}


private val AuthUiState.authorizationNotice: String?
    get() = authorization.problem?.takeUnless { it == EiosAuthProblem.SERVICE_UNAVAILABLE }?.message
