package ru.schedulekemsu.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

@Composable
internal fun LoginScreen(state: ScreenState, model: ScheduleViewModel) {
    val colors = MaterialTheme.colorScheme
    val hasLoginForm = state.ready && !state.logoutPending && !state.preparingSchedule &&
        !state.authStorageUnavailable && state.pendingLogin == null
    val hasCodeForm = state.ready && !state.logoutPending && !state.preparingSchedule &&
        !state.authStorageUnavailable && state.pendingLogin != null
    val title = when {
        !state.ready -> "Восстанавливаем вход"
        state.logoutPending -> "Выход из аккаунта"
        state.preparingSchedule -> "Личное расписание"
        state.authStorageUnavailable -> "Восстановление входа"
        hasCodeForm -> "Подтвердите вход"
        else -> "Вход"
    }
    Column(
        Modifier.fillMaxSize().background(colors.background).imePadding()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
    ) {
        Box(
            Modifier.fillMaxWidth().background(LocalKemsuColors.current.header)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
        )
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            LoginBrand()
            Column(
                Modifier.fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Column(
                    Modifier.widthIn(max = KemsuDimensions.AuthContentWidth).fillMaxWidth()
                        .padding(horizontal = KemsuDimensions.FormInset)
                        .padding(top = 22.dp, bottom = 24.dp)
                ) {
                    Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineLarge)
                    if (hasLoginForm) {
                        Spacer(Modifier.height(5.dp))
                        Text(
                            "Используйте университетский аккаунт",
                            color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    Spacer(Modifier.height(if (hasLoginForm) 15.dp else KemsuDimensions.SectionGap))
                    Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.SectionGap)) {
                        when {
                            !state.ready -> AuthProgress("Восстанавливаем сессию ЭИОС")
                            state.logoutPending -> {
                                KemsuButton("Повторить выход", model::logout, Modifier.fillMaxWidth(), enabled = !state.busy)
                            }
                            state.preparingSchedule -> LoginScheduleActions(state, model)
                            state.authStorageUnavailable -> {
                                KemsuButton("Повторить", model::retrySessionRestore, Modifier.fillMaxWidth(), enabled = !state.busy)
                            }
                            hasLoginForm -> LoginForm(state.login, !state.busy, model::setLogin, model::login)
                            else -> LoginCodeForm(state, model::confirm, model::resendCode, model::cancelCode)
                        }
                        val problem = state.authorization.problem?.message
                            ?.takeIf { !state.busy && (hasLoginForm || state.preparingSchedule) }
                        listOfNotNull(problem, state.message).distinct().forEach { AuthNotice(it) }
                        if (state.busy && state.ready && !(state.preparingSchedule && state.personalSyncActive)) {
                            AuthProgress(if (hasLoginForm) "Выполняем вход в ЭИОС" else "Выполняем запрос")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LoginBrand() {
    val colors = LocalKemsuColors.current
    Box(
        Modifier.fillMaxWidth().background(colors.header)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
        contentAlignment = Alignment.TopCenter
    ) {
        BoxWithConstraints(Modifier.widthIn(max = KemsuDimensions.AuthContentWidth).fillMaxWidth()) {
            val showMotif = maxWidth >= 260.dp * LocalDensity.current.fontScale + 50.dp
            if (showMotif) {
                Row(
                    Modifier.align(Alignment.TopEnd).padding(top = 21.dp, end = 3.dp)
                        .clearAndSetSemantics {},
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    val columns = listOf(
                        listOf(colors.headerControl, colors.brandLime, colors.headerControl),
                        listOf(colors.brandMuted, colors.headerControl, colors.brandCyan)
                    )
                    for (column in columns) {
                        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                            for (color in column) {
                                Box(Modifier.size(43.dp).background(color, KemsuShape.Field))
                            }
                        }
                    }
                }
            }
            Column(
                Modifier.fillMaxWidth().heightIn(min = KemsuDimensions.AuthHeaderHeight)
                    .padding(start = KemsuDimensions.FormInset, end = if (showMotif) 105.dp else KemsuDimensions.FormInset)
                    .padding(top = 19.dp, bottom = 14.dp)
            ) {
                Text(
                    "КЕМГУ",
                    Modifier.background(colors.brandLime, KemsuShape.Compact)
                        .padding(horizontal = 9.dp, vertical = 4.dp)
                        .clearAndSetSemantics {},
                    style = KemsuText.Badge,
                    color = colors.onBrandLime
                )
                Spacer(Modifier.height(13.dp))
                Text("Студент\nКемГУ", style = KemsuText.Brand, color = colors.headerContent)
                Spacer(Modifier.height(13.dp))
                Text("Расписание занятий", style = KemsuText.BrandSubtitle, color = colors.headerSubtitle)
            }
        }
    }
}

@Composable
private fun LoginScheduleActions(state: ScreenState, model: ScheduleViewModel) {
    if (state.personalSyncActive) {
        AuthProgress("Загружаем личное расписание")
    } else {
        when (state.authorization.phase) {
            EiosAuthPhase.CODE_REQUIRED -> KemsuButton("Ввести код", model::openRecoveryDialog, Modifier.fillMaxWidth())
            EiosAuthPhase.PASSWORD_REQUIRED -> KemsuButton("Ввести пароль", model::openPasswordDialog, Modifier.fillMaxWidth())
            else -> KemsuButton("Повторить загрузку", model::retryInitialSchedule, Modifier.fillMaxWidth())
        }
        if (state.hasSession && state.hasLocalDirectory) {
            KemsuButton(
                "Открыть сохранённые расписания", model::openLocalDirectory,
                Modifier.fillMaxWidth(), enabled = !state.busy, secondary = true
            )
        }
    }
    KemsuButton("Выйти", model::logout, Modifier.fillMaxWidth(), enabled = !state.busy, secondary = true)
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
    Column {
        AuthField(
            label = "Логин", placeholder = "Введите логин", value = login, onValueChange = setLogin, enabled = enabled,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next)
        )
        Spacer(Modifier.height(11.dp))
        AuthField(
            label = "Пароль", placeholder = "Введите пароль", value = password, onValueChange = { password = it },
            enabled = enabled, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { loginAction() })
        )
        Spacer(Modifier.height(15.dp))
        KemsuButton("Войти", loginAction, Modifier.fillMaxWidth(), enabled = canSubmit, emphasizeDisabled = enabled)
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
    hasError: Boolean = false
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
        Text(label, Modifier.clearAndSetSemantics {}, color = colors.onSurface, style = MaterialTheme.typography.labelMedium)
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
                Box(
                    Modifier.fillMaxWidth().heightIn(min = KemsuDimensions.AuthFieldHeight)
                        .clip(KemsuShape.Field).background(colors.surfaceContainerLow)
                        .border(KemsuDimensions.Border, borderColor, KemsuShape.Field)
                        .padding(horizontal = 13.dp, vertical = 9.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (value.isEmpty()) {
                        Text(
                            placeholder, Modifier.clearAndSetSemantics {},
                            color = colors.onSurfaceVariant, style = inputStyle, maxLines = 1
                        )
                    }
                    input()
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
private fun AuthProgress(label: String) {
    Column(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap)
    ) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
internal fun LoginPasswordDialog(state: ScreenState, submit: (String) -> Unit, close: () -> Unit) {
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
                if (state.busy) AuthProgress("Восстанавливаем вход")
            }
        },
        confirmButton = { KemsuButton("Войти", submitPassword, enabled = canSubmit) },
        dismissButton = { KemsuButton("Позже", close, enabled = !state.busy, secondary = true) },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
    )
}

@Composable
internal fun LoginCodeForm(
    state: ScreenState,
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
            label = "Код подтверждения", placeholder = "Введите код", value = code, onValueChange = { code = it },
            enabled = enabled && !state.codeExpired, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { confirm() }), hasError = error != null
        )
        error?.let { AuthNotice(it) }
    }
    if (dialog) {
        KemsuDialog(
            onDismissRequest = cancel,
            title = { Text("Подтвердите вход в ЭИОС") },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap)
                ) {
                    fields()
                    KemsuButton("Запросить новый код", requestNewCode, Modifier.fillMaxWidth(), enabled, secondary = true)
                    state.message?.takeIf { it != error }?.let { AuthNotice(it) }
                    if (state.busy) AuthProgress("Выполняем запрос")
                }
            },
            confirmButton = { KemsuButton("Подтвердить", confirm, enabled = canSubmit) },
            dismissButton = { KemsuButton("Позже", cancel, enabled = enabled, secondary = true) },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
        )
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.SectionGap)) {
            fields()
            KemsuButton("Подтвердить", confirm, Modifier.fillMaxWidth(), enabled = canSubmit)
            KemsuButton("Запросить новый код", requestNewCode, Modifier.fillMaxWidth(), enabled, secondary = true)
            KemsuButton("Назад", cancel, Modifier.fillMaxWidth(), enabled, secondary = true)
        }
    }
}
