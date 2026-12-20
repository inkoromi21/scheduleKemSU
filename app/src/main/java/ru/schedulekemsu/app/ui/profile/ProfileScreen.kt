package ru.schedulekemsu.app.ui.profile

import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.ProfileDiagnostics
import ru.schedulekemsu.app.ProfileRequest
import ru.schedulekemsu.app.ScheduleViewModel
import ru.schedulekemsu.app.decodeProfileBitmap
import ru.schedulekemsu.app.subgroupLabel
import ru.schedulekemsu.app.ui.state.ProfileUiState
import ru.schedulekemsu.app.ui.design.AppThemeMode
import ru.schedulekemsu.app.ui.design.KemsuButton
import ru.schedulekemsu.app.ui.design.KemsuCard
import ru.schedulekemsu.app.ui.design.KemsuChoiceMenu
import ru.schedulekemsu.app.ui.design.KemsuDialog
import ru.schedulekemsu.app.ui.design.KemsuDimensions
import ru.schedulekemsu.app.ui.design.KemsuIcon
import ru.schedulekemsu.app.ui.design.KemsuLineIcon
import ru.schedulekemsu.app.ui.design.KemsuShimmer
import ru.schedulekemsu.app.ui.design.KemsuSkeleton
import ru.schedulekemsu.app.ui.design.KemsuText
import ru.schedulekemsu.app.ui.design.LocalKemsuColors
import ru.schedulekemsu.app.ui.design.loadingSemantics
import ru.schedulekemsu.app.ui.design.rememberLoadingReveal

@Composable
internal fun ProfileSettingsContent(state: ProfileUiState, model: ScheduleViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.LogoutGap)) {
        ProfileThemeSettings(state, model)
        ProfileLogout(state, model::logout)
    }
}

@Composable
internal fun ProfileContent(state: ProfileUiState, model: ScheduleViewModel) {
    val profile = state.profile
    val photo = profile?.photo
    val bitmap by key(photo) {
        produceState<ImageBitmap?>(null) {
            if (photo != null) {
                value = withContext(Dispatchers.Default) {
                    try {
                        val bytes = Base64.decode(photo, Base64.NO_WRAP)
                        ProfileDiagnostics.log("photo_decode", "base64_decoded")
                        decodeProfileBitmap(bytes)?.asImageBitmap()
                    } catch (_: IllegalArgumentException) {
                        ProfileDiagnostics.log("photo_decode", "invalid_argument")
                        null
                    }
                }
            }
        }
    }
    val name = profile?.name?.takeIf(String::isNotBlank)
    val departments = if (profile?.role == AccountType.TEACHER) {
        profile.departments.filter(String::isNotBlank)
    } else emptyList()

    val pending = if (state.authorization.phase.waitsForUser || state.profileMessage != null) {
        emptySet()
    } else state.pendingProfileParts
    val role = profile?.role ?: state.accountType
    val canShowStudies = state.accountType == AccountType.STUDENT && !state.cacheClearing && !state.logoutPending
    val studies = if (canShowStudies) state.profileStudies.orEmpty() else emptyList()
    val loaded = state.profile != null || studies.isNotEmpty() || departments.isNotEmpty()
    val waitingForName = name == null && !loaded && (state.profileLoading || state.profileCacheReading ||
        ProfileRequest.IDENTITY in pending || state.profileMessage == null)
    val waitingForPhoto = photo.isNullOrBlank() && !loaded && state.profileMessage == null &&
        (state.profileLoading || state.profileCacheReading || ProfileRequest.USER_INFO in pending)
    val loadingStudies = canShowStudies && (state.profileStudies == null || state.profileStudiesLoading ||
        ProfileRequest.OWN_GROUPS in pending ||
        state.personalSyncActive && !state.offline && !state.authorization.phase.waitsForUser)
    val waitingForFields = state.profileMessage == null && !loaded && when (role) {
        AccountType.STUDENT -> studies.isEmpty() && loadingStudies
        AccountType.TEACHER -> departments.isEmpty() && (state.profileLoading || ProfileRequest.EMPLOYEE_INFO in pending)
        null -> state.profileLoading
    }
    val loadingInstitute = studies.any { it.institute.isNullOrBlank() } &&
        (loadingStudies || Catalog.GROUPS in state.directoryLoading)
    val showSkeleton = waitingForName || waitingForPhoto || waitingForFields || loadingInstitute
    val revealName = rememberLoadingReveal(waitingForName)
    val revealPhoto = rememberLoadingReveal(waitingForPhoto)

    KemsuShimmer(active = showSkeleton) {
        val density = LocalDensity.current
        KemsuCard(
            Modifier.fillMaxWidth().loadingSemantics(showSkeleton, "Загрузка профиля"),
            contentPadding = PaddingValues(KemsuDimensions.ProfileCardInset),
            verticalArrangement = Arrangement.spacedBy(KemsuDimensions.ProfileDividerGap)
        ) {
            state.profileMessage?.let {
                ProfileNote(
                    it, announce = true,
                    color = if (state.offline || state.authorization.phase.waitsForUser) LocalKemsuColors.current.warning
                        else MaterialTheme.colorScheme.error
                )
            }
            if (state.profileRetryable) {
                KemsuButton("Повторить", model::retryProfile, Modifier.fillMaxWidth(), enabled = !state.profileLoading)
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.SectionGap),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (waitingForPhoto) {
                    KemsuSkeleton(Modifier.size(KemsuDimensions.ProfileAvatar), CircleShape)
                } else {
                    ProfileAvatar(bitmap, revealPhoto)
                }
                Column(Modifier.weight(1f)) {
                    if (waitingForName) {
                        KemsuSkeleton(
                            Modifier.fillMaxWidth(0.9f).height(with(density) { KemsuText.ProfileHeading.lineHeight.toDp() })
                        )
                    } else if (name != null || state.profileMessage == null) {
                        Box(revealName) { ProfileHeading(name ?: "Данные аккаунта") }
                    }
                    val roleLabel = when (role) {
                        AccountType.STUDENT -> "Студент"
                        AccountType.TEACHER -> "Преподаватель"
                        null -> null
                    }
                    roleLabel?.let {
                        Box(Modifier.padding(vertical = KemsuDimensions.ProfileTextGap)) {
                            if (waitingForName) {
                                KemsuSkeleton(
                                    Modifier.fillMaxWidth(0.4f).height(with(density) { KemsuText.Meta.lineHeight.toDp() })
                                )
                            } else {
                                Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = KemsuText.Meta)
                            }
                        }
                    }
                }
            }
            if (state.accountType == AccountType.STUDENT) {
                ProfileDivider()
                ProfileSubgroupSettings(state, model)
            }
            if (waitingForFields) {
                ProfileDivider()
                val cards = if (role == AccountType.STUDENT) {
                    (studies.ifEmpty { listOf(null) }).map { study ->
                        buildList {
                            add("Институт" to (study?.institute?.isNotBlank() == true))
                            if (study == null || (study.course ?: 0) > 0 || showSkeleton) add("Курс" to (study?.course?.let { it > 0 } == true))
                            add("Учебная группа" to (study?.group?.isNotBlank() == true))
                        }
                    }
                } else {
                    listOf(listOf("Подразделение" to departments.isNotEmpty()))
                }
                cards.forEach { fields ->
                    Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.RowGap)) {
                        fields.forEach { (label, ready) ->
                            if (ready) ProfileFieldSkeleton(label, showValue = false)
                            else ProfileFieldSkeleton(label)
                        }
                    }
                }
            }
            studies.forEach { study ->
                ProfileDivider()
                Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.RowGap)) {
                    if (study.institute.isNullOrBlank() && (loadingInstitute || showSkeleton)) ProfileFieldSkeleton("Институт")
                    else ProfileField("Институт", study.institute)
                    if (showSkeleton && (study.course ?: 0) <= 0) ProfileFieldSkeleton("Курс")
                    else ProfileField("Курс", study.course?.takeIf { it > 0 }?.toString())
                    if (showSkeleton && study.group.isBlank()) ProfileFieldSkeleton("Учебная группа")
                    else ProfileField("Учебная группа", study.group)
                }
            }
            if (departments.isNotEmpty()) {
                ProfileDivider()
                ProfileField(if (departments.size == 1) "Подразделение" else "Подразделения", departments.joinToString("\n"))
            }
            if (!showSkeleton && name == null && photo.isNullOrBlank() && studies.isEmpty() &&
                departments.isEmpty() && !state.profileLoading && state.profileMessage == null
            ) {
                ProfileNote("Профиль ещё не загружен.")
            }
        }
    }
}

@Composable
private fun ProfileDivider() {
    HorizontalDivider(thickness = KemsuDimensions.Border, color = LocalKemsuColors.current.profileDivider)
}

@Composable
private fun ProfileFieldSkeleton(label: String, showValue: Boolean = true) {
    Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.ProfileTextGap)) {
        Text(label, style = KemsuText.ChoiceLabel, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (showValue) {
            val valueHeight = with(LocalDensity.current) { KemsuText.Body.lineHeight.toDp() }
            KemsuSkeleton(Modifier.fillMaxWidth(0.62f).height(valueHeight))
        }
    }
}

@Composable
private fun ProfileAvatar(bitmap: ImageBitmap?, modifier: Modifier) {
    val shape = modifier.size(KemsuDimensions.ProfileAvatar).clip(CircleShape)
    if (bitmap != null) {
        Image(bitmap, "Фотография профиля", shape, contentScale = ContentScale.Crop)
    } else {
        val palette = MaterialTheme.colorScheme
        Box(
            shape.background(palette.primaryContainer).semantics { contentDescription = "Стандартная аватарка" },
            contentAlignment = Alignment.Center
        ) {
            KemsuLineIcon(KemsuIcon.Profile, Modifier.size(KemsuDimensions.AvatarIcon), tint = palette.onPrimaryContainer)
        }
    }
}

@Composable
internal fun ProfileHeading(title: String) {
    Text(title, Modifier.semantics { heading() }, color = MaterialTheme.colorScheme.onSurface, style = KemsuText.ProfileHeading)
}

@Composable
internal fun ProfileNote(
    text: String,
    announce: Boolean = false,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant
) {
    Text(
        text = text,
        modifier = if (announce) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
        color = color,
        style = KemsuText.Body
    )
}

@Composable
private fun ProfileField(label: String, value: String?) {
    if (value.isNullOrBlank()) return
    Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.ProfileTextGap)) {
        Text(label, style = KemsuText.ChoiceLabel, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = KemsuText.Body)
    }
}

@Composable
private fun ProfileSubgroupSettings(state: ProfileUiState, model: ScheduleViewModel) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(KemsuDimensions.ProfileChoiceGap)) {
        ProfileHeading("Моя подгруппа")
        val groups = state.personalSchedules
        if (groups.isEmpty()) {
            ProfileNote("Данные своей группы ещё не загружены. Выбор появится после загрузки личного расписания.")
        }
        for (group in groups) {
            val groupId = group.choice.id
            val names = group.subgroupNamesById
            val selected = state.savedSubgroups[groupId]
            val saving = groupId in state.subgroupWrites
            key(groupId) {
                KemsuChoiceMenu(
                    label = group.choice.name,
                    value = selected,
                    options = listOf<Int?>(null) + names.keys.sorted(),
                    optionLabel = { id -> id?.let { subgroupLabel(it, names[it]) } ?: "Все занятия группы" },
                    enabled = !state.cacheClearing && !state.logoutPending && !saving,
                    highlighted = selected != null
                ) { id -> model.saveProfileSubgroup(groupId, id) }
                if (names.isEmpty()) ProfileNote("В загруженных данных группы нет сведений о подгруппах.")
                if (selected != null && selected !in names) {
                    ProfileNote("Сохранённая подгруппа отсутствует в текущих данных. Можно выбрать другую или показать все занятия.")
                }
            }
        }
        state.subgroupMessage?.let { ProfileNote(it, announce = true) }
    }
}

@Composable
private fun ProfileThemeSettings(state: ProfileUiState, model: ScheduleViewModel) {
    KemsuCard(
        Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(
            horizontal = KemsuDimensions.ProfileCardInset,
            vertical = KemsuDimensions.ThemeVerticalInset
        ),
        verticalArrangement = Arrangement.spacedBy(KemsuDimensions.RowGap)
    ) {
        KemsuChoiceMenu(
            label = "Тема оформления",
            value = state.themeMode,
            highlighted = true,
            options = AppThemeMode.entries,
            optionLabel = { it.label },
            onSelect = model::setTheme
        )
        state.themeMessage?.let {
            Text(
                it, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error, style = KemsuText.Body
            )
        }
    }
}

@Composable
private fun ProfileLogout(state: ProfileUiState, logout: () -> Unit) {
    var confirmation by rememberSaveable { mutableStateOf(false) }
    val enabled = !state.busy && !state.cacheClearing && !state.logoutPending
    KemsuButton(
        "Выйти из аккаунта", { confirmation = true }, Modifier.fillMaxWidth(),
        enabled = enabled, secondary = true, destructive = true
    )
    if (confirmation) {
        KemsuDialog(
            onDismissRequest = { confirmation = false },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(KemsuDimensions.RowGap)
                ) {
                    ProfileHeading("Выйти из аккаунта?")
                    Text("Для доступа к расписанию потребуется вход в ЭИОС", style = KemsuText.Body)
                }
            },
            dismissButton = {
                KemsuButton("Отмена", { confirmation = false }, secondary = true)
            },
            confirmButton = {
                KemsuButton("Выйти", {
                    confirmation = false
                    logout()
                }, enabled = enabled, secondary = true, destructive = true)
            },
            centerActions = true
        )
    }
}
