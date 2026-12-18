package ru.schedulekemsu.app

import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ProfileSettingsContent(state: ProfileUiState, model: ScheduleViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.SectionGap)) {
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
    val waitingForName = name == null && (state.profileLoading || state.profileCacheReading ||
        ProfileRequest.IDENTITY in pending || state.profileMessage == null)
    val waitingForPhoto = photo.isNullOrBlank() && state.profileMessage == null &&
        (state.profileLoading || state.profileCacheReading || ProfileRequest.USER_INFO in pending)
    val loadingStudies = canShowStudies && (state.profileStudies == null || state.profileStudiesLoading ||
        ProfileRequest.OWN_GROUPS in pending ||
        state.personalSyncActive && !state.offline && !state.authorization.phase.waitsForUser)
    val waitingForFields = state.profileMessage == null && when (role) {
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
        KemsuCard(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(KemsuDimensions.SectionGap)) {
            state.profileMessage?.let { ProfileNote(it, announce = true) }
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
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(KemsuDimensions.SmallGap)) {
                    if (waitingForName) {
                        KemsuSkeleton(Modifier.fillMaxWidth(0.9f).height(20.dp))
                    } else if (name != null || state.profileMessage == null) {
                        Box(revealName) { ProfileHeading(name ?: "Данные аккаунта") }
                    }
                    val roleLabel = when (role) {
                        AccountType.STUDENT -> "Студент"
                        AccountType.TEACHER -> "Преподаватель"
                        null -> null
                    }
                    roleLabel?.let { ProfileNote(it) }
                }
            }
            if (waitingForFields) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (role == AccountType.STUDENT) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ProfileFieldSkeleton("Институт")
                        ProfileFieldSkeleton("Учебная группа")
                    }
                } else ProfileFieldSkeleton("Подразделение")
            }
            studies.forEach { study ->
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (loadingInstitute && study.institute.isNullOrBlank()) ProfileFieldSkeleton("Институт")
                    else ProfileField("Институт", study.institute)
                    ProfileField("Курс", study.course?.takeIf { it > 0 }?.toString())
                    ProfileField("Учебная группа", study.group)
                }
            }
            if (departments.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ProfileField(if (departments.size == 1) "Подразделение" else "Подразделения", departments.joinToString("\n"))
            }
            if (!showSkeleton && name == null && photo.isNullOrBlank() && studies.isEmpty() &&
                departments.isEmpty() && !state.profileLoading && state.profileMessage == null
            ) {
                ProfileNote("Профиль ещё не загружен.")
            }
            if (state.accountType == AccountType.STUDENT) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ProfileSubgroupSettings(state, model)
            }
        }
    }
}

@Composable
private fun ProfileFieldSkeleton(label: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        KemsuSkeleton(Modifier.fillMaxWidth(0.62f).height(18.dp))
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
            KemsuLineIcon(KemsuIcon.Profile, Modifier.size(32.dp), tint = palette.onPrimaryContainer)
        }
    }
}

@Composable
internal fun ProfileHeading(title: String) {
    Text(title, Modifier.semantics { heading() }, style = KemsuText.DayHeading)
}

@Composable
internal fun ProfileNote(text: String, announce: Boolean = false) {
    Text(
        text = text,
        modifier = if (announce) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium
    )
}

@Composable
private fun ProfileField(label: String, value: String?) {
    if (value.isNullOrBlank()) return
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun ProfileSubgroupSettings(state: ProfileUiState, model: ScheduleViewModel) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
    KemsuCard(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        KemsuChoiceMenu(
            label = "Тема оформления",
            value = state.themeMode,
            options = AppThemeMode.entries,
            optionLabel = { it.label },
            onSelect = model::setTheme
        )
        state.themeMessage?.let {
            Text(
                it, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium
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
            title = { Text("Выйти из аккаунта?") },
            text = {
                Text("Для доступа к расписанию потребуется вход в ЭИОС")
            },
            confirmButton = {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    KemsuButton("Отмена", { confirmation = false }, secondary = true)
                    KemsuButton("Выйти", {
                        confirmation = false
                        logout()
                    }, enabled = enabled, destructive = true)
                }
            }
        )
    }
}
