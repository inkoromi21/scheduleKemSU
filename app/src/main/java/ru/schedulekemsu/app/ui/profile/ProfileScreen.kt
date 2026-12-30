package ru.schedulekemsu.app.ui.profile

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.GroupListState
import ru.schedulekemsu.app.MAX_PROFILE_PHOTO_BYTES
import ru.schedulekemsu.app.MAX_PROFILE_PHOTO_PX
import ru.schedulekemsu.app.ProfileDiagnostics
import ru.schedulekemsu.app.ProfileRequest
import ru.schedulekemsu.app.ProfileStudy
import ru.schedulekemsu.app.ProfileStudySummary
import ru.schedulekemsu.app.calculateBoundedDimensions
import ru.schedulekemsu.app.calculatePhotoSampleSize
import ru.schedulekemsu.app.detectPhotoImageFormat
import ru.schedulekemsu.app.domain.model.AppThemeMode
import ru.schedulekemsu.app.presentation.profile.ProfileUiState
import ru.schedulekemsu.app.presentation.profile.SubgroupUiState
import ru.schedulekemsu.app.presentation.settings.SettingsUiState
import ru.schedulekemsu.app.subgroupLabel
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
internal fun ProfileSettingsContent(
  state: SettingsUiState,
  onSelectTheme: (AppThemeMode) -> Unit,
  onLogout: () -> Unit,
  sessionBusy: Boolean = false,
  logoutPending: Boolean = false,
) {
  Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.LogoutGap)) {
    ProfileThemeSettings(state, onSelectTheme)
    ProfileLogout(
      cacheClearing = state.cacheClearing,
      sessionBusy = sessionBusy,
      logoutPending = logoutPending,
      logout = onLogout,
    )
  }
}

private data class ProfileDisplayModel(
  val name: String?,
  val photo: String?,
  val role: AccountType?,
  val studies: List<ProfileStudy>,
  val departments: List<String>,
  val waitingForName: Boolean,
  val waitingForPhoto: Boolean,
  val waitingForFields: Boolean,
  val loadingInstitute: Boolean,
) {
  val showSkeleton: Boolean
    get() = waitingForName || waitingForPhoto || waitingForFields || loadingInstitute

  val isEmpty: Boolean
    get() = name == null && photo.isNullOrBlank() && studies.isEmpty() && departments.isEmpty()
}

private fun isWaitingForName(
  state: ProfileUiState,
  pending: Set<ProfileRequest>,
  name: String?,
  loaded: Boolean,
): Boolean {
  if (name != null || loaded) {
    return false
  }
  return state.profileLoading ||
    state.profileCacheReading ||
    ProfileRequest.IDENTITY in pending
}

private fun isWaitingForPhoto(
  state: ProfileUiState,
  pending: Set<ProfileRequest>,
  photo: String?,
  loaded: Boolean,
): Boolean {
  if (!photo.isNullOrBlank() || loaded || state.profileMessage != null) {
    return false
  }
  return state.profileLoading ||
    state.profileCacheReading ||
    ProfileRequest.USER_INFO in pending
}

private fun isLoadingStudentStudies(
  state: ProfileUiState,
  pending: Set<ProfileRequest>,
  canShowStudies: Boolean,
  personalSyncActive: Boolean,
): Boolean {
  if (!canShowStudies) {
    return false
  }
  val syncActive = personalSyncActive &&
    !state.offline &&
    !state.authorization.phase.waitsForUser
  return state.profileStudies == null ||
    state.profileStudiesLoading ||
    ProfileRequest.OWN_GROUPS in pending ||
    syncActive
}

private fun isWaitingForProfileFields(
  state: ProfileUiState,
  pending: Set<ProfileRequest>,
  role: AccountType?,
  studies: List<ProfileStudy>,
  departments: List<String>,
  loaded: Boolean,
  loadingStudies: Boolean,
): Boolean {
  if (state.profileMessage != null || loaded) {
    return false
  }
  return when (role) {
    AccountType.STUDENT -> studies.isEmpty() && loadingStudies

    AccountType.TEACHER -> departments.isEmpty() &&
      (state.profileLoading || ProfileRequest.EMPLOYEE_INFO in pending)

    null -> state.profileLoading
  }
}

private fun buildProfileDisplayModel(
  state: ProfileUiState,
  cacheClearing: Boolean,
  logoutPending: Boolean,
  personalSyncActive: Boolean,
  groupsDirectoryLoading: Boolean,
): ProfileDisplayModel {
  val profile = state.profile
  val photo = profile?.photo
  val name = profile?.name?.takeIf(String::isNotBlank)
  val departments = if (profile?.role == AccountType.TEACHER) {
    profile.departments.filter(String::isNotBlank)
  } else {
    emptyList()
  }
  val pending = if (state.authorization.phase.waitsForUser || state.profileMessage != null) {
    emptySet()
  } else {
    state.pendingProfileParts
  }
  val role = profile?.role ?: state.accountType
  val canShowStudies = state.accountType == AccountType.STUDENT &&
    !cacheClearing &&
    !logoutPending
  val studies = resolveDisplayStudies(
    ownStudies = if (canShowStudies) state.profileStudies.orEmpty() else emptyList(),
    profileStudy = profile?.study.takeUnless { cacheClearing || logoutPending },
  )
  val loaded = profile != null || studies.isNotEmpty() || departments.isNotEmpty()
  val waitingForName = isWaitingForName(state, pending, name, loaded)
  val waitingForPhoto = isWaitingForPhoto(state, pending, photo, loaded)
  val loadingStudies = isLoadingStudentStudies(state, pending, canShowStudies, personalSyncActive)
  val waitingForFields = isWaitingForProfileFields(
    state = state,
    pending = pending,
    role = role,
    studies = studies,
    departments = departments,
    loaded = loaded,
    loadingStudies = loadingStudies,
  )
  val loadingInstitute = studies.any { study ->
    study.serverGroupId != null && study.institute.isNullOrBlank()
  } && (loadingStudies || groupsDirectoryLoading)
  return ProfileDisplayModel(
    name = name,
    photo = photo,
    role = role,
    studies = studies,
    departments = departments,
    waitingForName = waitingForName,
    waitingForPhoto = waitingForPhoto,
    waitingForFields = waitingForFields,
    loadingInstitute = loadingInstitute,
  )
}

private fun resolveDisplayStudies(
  ownStudies: List<ProfileStudy>,
  profileStudy: ProfileStudySummary?,
): List<ProfileStudy> {
  if (ownStudies.isNotEmpty()) {
    val specialtyCode = profileStudy?.specialtyCode
    if (specialtyCode.isNullOrBlank()) {
      return ownStudies
    }
    val confirmedGroup = profileStudy.displayableGroupName
    return ownStudies.map { study ->
      val matches = confirmedGroup == null || study.group == confirmedGroup
      if (matches && study.specialtyCode.isNullOrBlank()) {
        study.copy(specialtyCode = specialtyCode)
      } else {
        study
      }
    }
  }
  if (profileStudy == null || !profileStudy.hasDisplayableData) {
    return emptyList()
  }
  return listOf(
    ProfileStudy(
      group = profileStudy.displayableGroupName.orEmpty(),
      institute = null,
      course = null,
      specialtyCode = profileStudy.specialtyCode,
      groupListAmbiguous = profileStudy.groupListState == GroupListState.AMBIGUOUS,
    ),
  )
}

private fun decodeProfileImageBitmap(bytes: ByteArray): Bitmap? {
  if (bytes.isEmpty() ||
    bytes.size > MAX_PROFILE_PHOTO_BYTES ||
    detectPhotoImageFormat(bytes) == null
  ) {
    ProfileDiagnostics.log("photo_decode", "invalid_image_format")
    return null
  }
  val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
  BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
  val sampleSize = calculatePhotoSampleSize(bounds.outWidth, bounds.outHeight) ?: run {
    ProfileDiagnostics.log("photo_decode", "invalid_image_bounds")
    return null
  }
  val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
  val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
  if (decoded == null) {
    ProfileDiagnostics.log("photo_decode", "bitmap_decode_failed")
    return null
  }
  val target = calculateBoundedDimensions(decoded.width, decoded.height) ?: run {
    decoded.recycle()
    return null
  }
  val bounded = if (target.first == decoded.width && target.second == decoded.height) {
    decoded
  } else {
    try {
      Bitmap.createScaledBitmap(decoded, target.first, target.second, true)
    } finally {
      decoded.recycle()
    }
  }
  val valid = bounded.width in 1..MAX_PROFILE_PHOTO_PX &&
    bounded.height in 1..MAX_PROFILE_PHOTO_PX
  if (!valid) {
    bounded.recycle()
    ProfileDiagnostics.log("photo_decode", "bitmap_decode_failed")
    return null
  }
  ProfileDiagnostics.log("photo_decode", "bitmap_decoded")
  return bounded
}

@Composable
private fun rememberProfilePhoto(photo: String?): ImageBitmap? {
  val bitmap by key(photo) {
    produceState<ImageBitmap?>(null) {
      if (photo != null) {
        value = withContext(Dispatchers.Default) {
          try {
            val bytes = Base64.decode(photo, Base64.NO_WRAP)
            ProfileDiagnostics.log("photo_decode", "base64_decoded")
            decodeProfileImageBitmap(bytes)?.asImageBitmap()
          } catch (_: IllegalArgumentException) {
            ProfileDiagnostics.log("photo_decode", "invalid_argument")
            null
          }
        }
      }
    }
  }
  return bitmap
}

@Composable
internal fun ProfileContent(
  state: ProfileUiState,
  onRetry: () -> Unit,
  subgroups: @Composable () -> Unit,
  cacheClearing: Boolean = false,
  logoutPending: Boolean = false,
  personalSyncActive: Boolean = false,
  groupsDirectoryLoading: Boolean = false,
) {
  val display = buildProfileDisplayModel(
    state = state,
    cacheClearing = cacheClearing,
    logoutPending = logoutPending,
    personalSyncActive = personalSyncActive,
    groupsDirectoryLoading = groupsDirectoryLoading,
  )
  val bitmap = rememberProfilePhoto(display.photo)

  KemsuShimmer(active = display.showSkeleton) {
    KemsuCard(
      Modifier.fillMaxWidth().loadingSemantics(display.showSkeleton, "Загрузка профиля"),
      contentPadding = PaddingValues(KemsuDimensions.ProfileCardInset),
      verticalArrangement = Arrangement.spacedBy(KemsuDimensions.ProfileDividerGap),
    ) {
      state.profileMessage?.let { message ->
        val noteColor = if (state.offline || state.authorization.phase.waitsForUser) {
          LocalKemsuColors.current.warning
        } else {
          MaterialTheme.colorScheme.error
        }
        ProfileNote(message, announce = true, color = noteColor)
      }
      if (state.profileRetryable) {
        KemsuButton(
          "Повторить",
          onRetry,
          Modifier.fillMaxWidth(),
          enabled = !state.profileLoading,
        )
      }
      ProfileHeaderSection(
        display = display,
        bitmap = bitmap,
        hasMessage = state.profileMessage != null,
      )
      if (state.accountType == AccountType.STUDENT) {
        ProfileDivider()
        subgroups()
      }
      if (display.waitingForFields) {
        ProfileFieldsSkeletonSection(display)
      }
      ProfileStudiesSection(display)
      if (display.departments.isNotEmpty()) {
        ProfileDivider()
        val label = if (display.departments.size == 1) "Подразделение" else "Подразделения"
        ProfileField(label, display.departments.joinToString("\n"))
      }
      if (!display.showSkeleton &&
        display.isEmpty &&
        !state.profileLoading &&
        state.profileMessage == null
      ) {
        ProfileNote("Профиль ещё не загружен.")
      }
    }
  }
}

@Composable
private fun ProfileHeaderSection(
  display: ProfileDisplayModel,
  bitmap: ImageBitmap?,
  hasMessage: Boolean,
) {
  val density = LocalDensity.current
  val revealName = rememberLoadingReveal(display.waitingForName)
  val revealPhoto = rememberLoadingReveal(display.waitingForPhoto)
  Row(
    Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.SectionGap),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (display.waitingForPhoto) {
      KemsuSkeleton(Modifier.size(KemsuDimensions.ProfileAvatar), CircleShape)
    } else {
      ProfileAvatar(bitmap, revealPhoto)
    }
    Column(Modifier.weight(1f)) {
      if (display.waitingForName) {
        val headingHeight = with(density) { KemsuText.ProfileHeading.lineHeight.toDp() }
        KemsuSkeleton(Modifier.fillMaxWidth(0.9f).height(headingHeight))
      } else if (display.name != null || !hasMessage) {
        Box(revealName) { ProfileHeading(display.name ?: "Данные аккаунта") }
      }
      val roleLabel = when (display.role) {
        AccountType.STUDENT -> "Студент"
        AccountType.TEACHER -> "Преподаватель"
        null -> null
      }
      roleLabel?.let { label ->
        Box(Modifier.padding(vertical = KemsuDimensions.ProfileTextGap)) {
          if (display.waitingForName) {
            val metaHeight = with(density) { KemsuText.Meta.lineHeight.toDp() }
            KemsuSkeleton(Modifier.fillMaxWidth(0.4f).height(metaHeight))
          } else {
            Text(
              label,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              style = KemsuText.Meta,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun ProfileFieldsSkeletonSection(display: ProfileDisplayModel) {
  ProfileDivider()
  val cards = if (display.role == AccountType.STUDENT) {
    display.studies.ifEmpty { listOf(null) }.map { study ->
      buildList {
        add("Институт" to (study?.institute?.isNotBlank() == true))
        if (study == null || (study.course ?: 0) > 0 || display.showSkeleton) {
          add("Курс" to (study?.course?.let { course -> course > 0 } == true))
        }
        add("Учебная группа" to (study?.group?.isNotBlank() == true))
      }
    }
  } else {
    listOf(listOf("Подразделение" to display.departments.isNotEmpty()))
  }
  cards.forEach { fields ->
    Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.RowGap)) {
      fields.forEach { (label, ready) ->
        ProfileFieldSkeleton(label, showValue = !ready)
      }
    }
  }
}

@Composable
private fun ProfileStudiesSection(display: ProfileDisplayModel) {
  display.studies.forEach { study ->
    ProfileDivider()
    Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.RowGap)) {
      val canExpectCatalogMetadata = study.serverGroupId != null
      if (canExpectCatalogMetadata &&
        study.institute.isNullOrBlank() &&
        (display.loadingInstitute || display.showSkeleton)
      ) {
        ProfileFieldSkeleton("Институт")
      } else {
        ProfileField("Институт", study.institute)
      }
      if (canExpectCatalogMetadata && display.showSkeleton && (study.course ?: 0) <= 0) {
        ProfileFieldSkeleton("Курс")
      } else {
        ProfileField("Курс", study.course?.takeIf { course -> course > 0 }?.toString())
      }
      if (display.showSkeleton && study.group.isBlank() && !study.groupListAmbiguous) {
        ProfileFieldSkeleton("Учебная группа")
      } else {
        ProfileField("Учебная группа", study.group)
      }
      if (study.groupListAmbiguous && study.group.isBlank()) {
        ProfileNote("Учебная группа не определена однозначно.")
      }
      ProfileField("Код специальности", study.specialtyCode)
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
internal fun ProfileSubgroupSettings(
  state: SubgroupUiState,
  cacheClearing: Boolean,
  logoutPending: Boolean,
  onSelectSubgroup: (Int, Int?) -> Unit,
) {
  Column(
    Modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(KemsuDimensions.ProfileChoiceGap),
  ) {
    ProfileHeading("Моя подгруппа")
    if (state.groups.isEmpty()) {
      ProfileNote(
        "Данные своей группы ещё не загружены. Выбор появится после загрузки личного расписания.",
      )
    }
    for (group in state.groups) {
      val selected = state.savedSubgroups[group.id]
      val saving = group.id in state.subgroupWrites
      key(group.id) {
        KemsuChoiceMenu(
          label = group.name,
          value = selected,
          options = group.options,
          optionLabel = { id ->
            id?.let { subgroupLabel(it, group.names[it]) } ?: "Все занятия группы"
          },
          enabled = !cacheClearing && !logoutPending && !saving,
          highlighted = selected != null,
        ) { id -> onSelectSubgroup(group.id, id) }
        if (group.names.isEmpty()) {
          ProfileNote("В загруженных данных группы нет сведений о подгруппах.")
        }
        if (selected != null && selected !in group.names) {
          ProfileNote(
            "Сохранённая подгруппа отсутствует в текущих данных. Можно выбрать другую или показать все занятия.",
          )
        }
      }
    }
    state.subgroupMessage?.let { ProfileNote(it, announce = true) }
  }
}

@Composable
private fun ProfileThemeSettings(state: SettingsUiState, onSelectTheme: (AppThemeMode) -> Unit) {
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
      onSelect = onSelectTheme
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
private fun ProfileLogout(
  cacheClearing: Boolean,
  sessionBusy: Boolean,
  logoutPending: Boolean,
  logout: () -> Unit,
) {
  var confirmation by rememberSaveable { mutableStateOf(false) }
  val enabled = !sessionBusy && !cacheClearing && !logoutPending
  KemsuButton(
    "Выйти из аккаунта",
    { confirmation = true },
    Modifier.fillMaxWidth(),
    enabled = enabled,
    secondary = true,
    destructive = true,
  )
  if (confirmation) {
    KemsuDialog(
      onDismissRequest = { confirmation = false },
      text = {
        Column(
          Modifier.verticalScroll(rememberScrollState()),
          verticalArrangement = Arrangement.spacedBy(KemsuDimensions.RowGap),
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
      centerActions = true,
    )
  }
}
