package ru.schedulekemsu.app.data.profile

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import ru.schedulekemsu.app.CacheFreshness
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosAuthFailure
import ru.schedulekemsu.app.EiosError
import ru.schedulekemsu.app.EiosInvalidResponse
import ru.schedulekemsu.app.EiosSessionUnavailable
import ru.schedulekemsu.app.LocalData
import ru.schedulekemsu.app.NetworkClock
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.ProfileCache
import ru.schedulekemsu.app.ProfileDiagnostics
import ru.schedulekemsu.app.ProfileRequest
import ru.schedulekemsu.app.SystemNetworkClock
import ru.schedulekemsu.app.UserProfile
import ru.schedulekemsu.app.data.auth.SessionChangeEvent
import ru.schedulekemsu.app.data.network.EiosAuthorizedClient
import ru.schedulekemsu.app.data.study.StudyRepository
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.domain.model.EiosAuthPhase
import ru.schedulekemsu.app.domain.model.EiosAuthProblem
import ru.schedulekemsu.app.domain.model.EiosAuthState
import ru.schedulekemsu.app.extractPositiveUserId
import ru.schedulekemsu.app.flag
import ru.schedulekemsu.app.hasProfileStudyFields
import ru.schedulekemsu.app.isSafeBrowserPhotoPath
import ru.schedulekemsu.app.mergeProfileStudySummary
import ru.schedulekemsu.app.objects
import ru.schedulekemsu.app.text

/** Profile data bound to one session generation. */
internal data class ProfileState(
  val sessionGeneration: Long? = null,
  val login: String? = null,
  val profile: UserProfile? = null,
)

/** Owns profile identity, photo, freshness and shared in-flight profile loads. */
internal class ProfileRepository(
  private val authorizedClient: EiosAuthorizedClient,
  private val studyRepository: StudyRepository,
  private val authorization: StateFlow<EiosAuthState>,
  private val local: LocalData? = null,
  private val policy: NetworkPolicy = NetworkPolicy(),
  private val clock: NetworkClock = SystemNetworkClock,
  private val browser: Boolean = false,
  private val photoCodec: PhotoCodec,
  private val verboseDiagnostics: Boolean = false,
) {
  private data class ProfileLoadKey(
    val sessionGeneration: Long,
    val refreshOwnGroups: Boolean,
    val forceRefresh: Boolean,
  )

  private data class PhotoDownloadKey(
    val sessionGeneration: Long,
    val cacheEpoch: Any,
    val url: String,
  )

  private enum class MissingPhotoKind {
    EXPLICIT_EMPTY,
    MISSING_FIELD,
  }

  private data class PhotoFieldInfo(
    val field: JsonElement?,
    val validUrl: String?,
    val missingKind: MissingPhotoKind?,
  )

  private val freshness = CacheFreshness(policy)
  private val stateFlow = MutableStateFlow(ProfileState())
  val state: StateFlow<ProfileState> = stateFlow.asStateFlow()

  @Volatile
  private var cacheEpoch: Any = Any()
  private val inFlightLoads = ConcurrentHashMap<ProfileLoadKey, CompletableDeferred<UserProfile>>()
  private val inFlightPhotos = ConcurrentHashMap<PhotoDownloadKey, CompletableDeferred<String>>()

  fun onSessionChanged(event: SessionChangeEvent) {
    when (event) {
      SessionChangeEvent.STUDENT_ROLE_RESOLVED -> refineCachedStudentRole()
      SessionChangeEvent.SESSION_REPLACED -> clearMemoryCache()
      SessionChangeEvent.LOGGED_OUT -> clearMemoryCache()
    }
  }

  private fun refineCachedStudentRole() {
    stateFlow.update { current ->
      val profile = current.profile ?: return@update current
      if (profile.role == null) {
        current.copy(profile = profile.copy(role = AccountType.STUDENT))
      } else {
        current
      }
    }
  }

  fun clearMemoryCache() {
    cacheEpoch = Any()
    stateFlow.value = ProfileState()
  }

  fun discardCachedProfile() {
    cacheEpoch = Any()
    stateFlow.update { current -> current.copy(profile = null) }
  }

  fun cachedProfile(): UserProfile? {
    val account = authorizedClient.currentAccount() ?: return null
    val snapshot = stateFlow.value
    if (snapshot.sessionGeneration != account.sessionGeneration ||
      snapshot.login != account.login
    ) {
      return null
    }
    return snapshot.profile
      ?.takeIf { cached -> cached.matchesAccount(account.role, account.userId) }
      ?.let { cached -> alignProfileWithAccount(cached, account) }
  }

  suspend fun restoreLocalProfile(account: AccountIdentity): UserProfile? {
    val startEpoch = cacheEpoch
    if (!authorizedClient.isSameScheduleAccount(account)) {
      return null
    }
    val restored = local?.readProfile(account.login)
      ?.takeIf { item -> item.matchesAccount(account.role, account.userId) }
      ?.let { item -> alignProfileWithAccount(item, account) }
    if (!authorizedClient.isSameScheduleAccount(account) || cacheEpoch !== startEpoch) {
      return null
    }
    updateProfileState(account, startEpoch) { current ->
      current.copy(
        sessionGeneration = account.sessionGeneration,
        login = account.login,
        profile = restored,
      )
    }
    return restored
  }

  suspend fun profileCache(stillCurrent: () -> Boolean = { true }): ProfileCache? {
    val startEpoch = cacheEpoch
    val account = authorizedClient.currentAccount() ?: return null
    if (!isOperationCurrent(account, stillCurrent)) {
      return null
    }
    val stored = local?.readProfile(account.login)
      ?.takeIf { item -> item.matchesAccount(account.role, account.userId) }
      ?.let { item -> alignProfileWithAccount(item, account) }
    if (!isOperationCurrent(account, stillCurrent)) {
      return null
    }
    val updatedAt = if (stored != null) {
      local?.readProfileUpdatedAt(account.login)
    } else {
      null
    }
    if (!isOperationCurrent(account, stillCurrent)) {
      return null
    }
    val hasOwnGroups = account.role == AccountType.STUDENT &&
      studyRepository.readCachedGroups(account).isNotEmpty()
    val hasLocalData = stored != null || hasOwnGroups
    if (!isOperationCurrent(account, stillCurrent)) {
      return null
    }
    if (local != null && cacheEpoch === startEpoch) {
      updateProfileState(account, startEpoch) { current ->
        current.copy(
          sessionGeneration = account.sessionGeneration,
          login = account.login,
          profile = stored,
        )
      }
    }
    return ProfileCache(
      profile = stored,
      hasLocalData = hasLocalData,
      updatedAt = updatedAt,
      isFresh = stored != null && freshness.profile(updatedAt, clock.epochMillis()),
    )
  }

  suspend fun saveProfile(profile: UserProfile, stillCurrent: () -> Boolean = { true }) {
    saveProfileGuarded(
      profile = profile,
      startEpoch = cacheEpoch,
      storageContext = local?.accountContext,
      stillCurrent = stillCurrent,
    )
  }

  private suspend fun saveProfileGuarded(
    profile: UserProfile,
    startEpoch: Any,
    storageContext: CoroutineContext?,
    stillCurrent: () -> Boolean,
  ) {
    val account = authorizedClient.currentAccount() ?: throw EiosSessionUnavailable()
    if (!profile.matchesAccount(account.role, account.userId) ||
      !isOperationCurrent(account, stillCurrent) ||
      cacheEpoch !== startEpoch
    ) {
      throw EiosSessionUnavailable()
    }
    val aligned = alignProfileWithAccount(profile, account)
    if (local != null && storageContext != null) {
      local.withCapturedGeneration(storageContext) {
        local.saveProfile(account.login, aligned)
      }
    }
    if (!isOperationCurrent(account, stillCurrent) || cacheEpoch !== startEpoch) {
      throw EiosSessionUnavailable()
    }
    updateProfileState(account, startEpoch) { current ->
      current.copy(
        sessionGeneration = account.sessionGeneration,
        login = account.login,
        profile = aligned,
      )
    }
  }

  suspend fun profile(
    previous: UserProfile?,
    refreshOwnGroups: Boolean,
    onPartFinished: (ProfileRequest) -> Unit,
    stillCurrent: () -> Boolean = { true },
    forceRefresh: Boolean = false,
    onPart: suspend (updated: UserProfile) -> Unit,
  ): UserProfile = withContext(ProfileDiagnostics) {
    val account = authorizedClient.currentAccount() ?: throw EiosSessionUnavailable()
    if (!isOperationCurrent(account, stillCurrent)) {
      throw EiosSessionUnavailable()
    }
    val key = ProfileLoadKey(account.sessionGeneration, refreshOwnGroups, forceRefresh)
    var loaded: UserProfile? = null
    while (loaded == null) {
      if (!isOperationCurrent(account, stillCurrent)) {
        throw EiosSessionUnavailable()
      }
      val candidate = CompletableDeferred<UserProfile>()
      val active = inFlightLoads.putIfAbsent(key, candidate)
      loaded = if (active != null) {
        awaitJoinedProfile(active, account, stillCurrent, onPartFinished, onPart)
      } else {
        executeOwnedProfileLoad(
          key = key,
          account = account,
          previous = previous,
          refreshOwnGroups = refreshOwnGroups,
          forceRefresh = forceRefresh,
          onPartFinished = onPartFinished,
          stillCurrent = stillCurrent,
          onPart = onPart,
          deferred = candidate,
        )
      }
    }
    loaded
  }

  private suspend fun awaitJoinedProfile(
    active: CompletableDeferred<UserProfile>,
    account: AccountIdentity,
    stillCurrent: () -> Boolean,
    onPartFinished: (ProfileRequest) -> Unit,
    onPart: suspend (updated: UserProfile) -> Unit,
  ): UserProfile? {
    val loaded = try {
      active.await()
    } catch (_: CancellationException) {
      currentCoroutineContext().ensureActive()
      return null
    }
    if (!isOperationCurrent(account, stillCurrent)) {
      throw EiosSessionUnavailable()
    }
    onPart(loaded)
    notifyCompletedParts(loaded.role, onPartFinished)
    return loaded
  }

  private suspend fun executeOwnedProfileLoad(
    key: ProfileLoadKey,
    account: AccountIdentity,
    previous: UserProfile?,
    refreshOwnGroups: Boolean,
    forceRefresh: Boolean,
    onPartFinished: (ProfileRequest) -> Unit,
    stillCurrent: () -> Boolean,
    onPart: suspend (updated: UserProfile) -> Unit,
    deferred: CompletableDeferred<UserProfile>,
  ): UserProfile = try {
    val loaded = loadProfileParts(
      account = account,
      previous = previous,
      refreshOwnGroups = refreshOwnGroups,
      forceRefresh = forceRefresh,
      onPartFinished = onPartFinished,
      stillCurrent = stillCurrent,
      onPart = onPart,
    )
    deferred.complete(loaded)
    loaded
  } catch (error: Throwable) {
    inFlightLoads.remove(key, deferred)
    deferred.completeExceptionally(error)
    throw error
  } finally {
    inFlightLoads.remove(key, deferred)
  }

  private data class ProfileLoadContext(
    val account: AccountIdentity,
    val startEpoch: Any,
    val storageContext: CoroutineContext?,
    val refreshOwnGroups: Boolean,
    val forceRefresh: Boolean,
    val onPartFinished: (ProfileRequest) -> Unit,
    val stillCurrent: () -> Boolean,
    val onPart: suspend (updated: UserProfile) -> Unit,
  )

  private class ProfileLoadTracker(initial: UserProfile) {
    var profile: UserProfile = initial
    var incomplete: Boolean = false
    var firstFailure: Exception? = null
    var area: JsonObject? = null
  }

  private suspend fun loadProfileParts(
    account: AccountIdentity,
    previous: UserProfile?,
    refreshOwnGroups: Boolean,
    forceRefresh: Boolean,
    onPartFinished: (ProfileRequest) -> Unit,
    stillCurrent: () -> Boolean,
    onPart: suspend (updated: UserProfile) -> Unit,
  ): UserProfile {
    val context = ProfileLoadContext(
      account = account,
      startEpoch = cacheEpoch,
      storageContext = local?.accountContext,
      refreshOwnGroups = refreshOwnGroups,
      forceRefresh = forceRefresh,
      onPartFinished = onPartFinished,
      stillCurrent = stillCurrent,
      onPart = onPart,
    )
    val resultFromLocal = if (previous == null) {
      profileCache(stillCurrent)
    } else {
      null
    }
    val initial = (previous ?: resultFromLocal?.profile)
      ?.takeIf { item -> item.matchesAccount(account.role, account.userId) }
      ?.let { item -> alignProfileWithAccount(item, account) }
      ?: UserProfile(role = account.role, userId = account.userId)
    val tracker = ProfileLoadTracker(initial)

    runProfilePart(context, tracker, ProfileRequest.IDENTITY) {
      loadIdentityPart(context, tracker)
    }
    loadRoleMetadataPart(context, tracker)
    runProfilePart(context, tracker, ProfileRequest.USER_INFO) {
      val photoUpdated = loadPhotoPart(context, tracker.profile, tracker.area) { updated ->
        publishProfileUpdate(context, tracker, updated)
      }
      if (!photoUpdated) {
        tracker.incomplete = true
      }
    }

    if (tracker.incomplete) {
      ProfileDiagnostics.log("profile", "load_partial")
      throw EiosError("Не удалось полностью обновить профиль.").also { err ->
        err.initCause(tracker.firstFailure)
      }
    }
    ensureEpochAndAccount(context)
    if (local != null && context.storageContext != null) {
      local.withCapturedGeneration(context.storageContext) {
        local.markProfileUpdated(account.login, clock.epochMillis())
      }
    }
    ensureEpochAndAccount(context)
    return tracker.profile
  }

  private suspend fun loadIdentityPart(context: ProfileLoadContext, tracker: ProfileLoadTracker) {
    val response = fetchIdentityResponse(context.account, context.forceRefresh)
    if (browser) {
      tracker.area = response
    }
    val identity = response["userInfo"] as? JsonObject ?: response
    val name = extractProfileName(response)
    val parsedStudy = if (browser || hasProfileStudyFields(identity)) {
      mergeProfileStudySummary(tracker.profile.study, identity)
    } else {
      tracker.profile.study
    }
    val currentAccount = authorizedClient.currentAccount()
    val resolvedRole = currentAccount?.role ?: tracker.profile.role
    val resolvedUserId = currentAccount?.userId
      ?: extractPositiveUserId(identity)
      ?: tracker.profile.userId
    ProfileDiagnostics.log(
      "identity",
      "name_present=${name.isNotEmpty()} role_field_present=${identity.containsKey("userType")}",
    )
    if (name.isEmpty()) {
      tracker.incomplete = true
    }
    publishProfileUpdate(
      context,
      tracker,
      tracker.profile.copy(
        role = resolvedRole,
        name = name.ifEmpty { tracker.profile.name.orEmpty() }.ifBlank { null },
        userId = resolvedUserId,
        study = parsedStudy,
      ),
    )
  }

  private suspend fun loadRoleMetadataPart(
    context: ProfileLoadContext,
    tracker: ProfileLoadTracker,
  ) {
    val activeAccount = authorizedClient.currentAccount()
      ?.takeIf { candidate -> context.account.matchesScheduleAccount(candidate) }
      ?: context.account
    when (tracker.profile.role) {
      AccountType.STUDENT -> runProfilePart(context, tracker, ProfileRequest.OWN_GROUPS) {
        ensureEpochAndAccount(context)
        studyRepository.loadProfileGroups(
          account = activeAccount,
          refresh = context.refreshOwnGroups,
          browser = browser,
          stillCurrent = { cacheEpoch === context.startEpoch && context.stillCurrent() },
        )
      }

      AccountType.TEACHER -> runProfilePart(context, tracker, ProfileRequest.EMPLOYEE_INFO) {
        val departments = loadTeacherDepartmentsPart(tracker.area)
        if (departments.isEmpty() && tracker.profile.departments.isNotEmpty()) {
          tracker.incomplete = true
        } else {
          publishProfileUpdate(context, tracker, tracker.profile.copy(departments = departments))
        }
      }

      null -> {
        // UNKNOWN role is a valid state when EIOS omits userType; do not fail the profile load.
        ProfileDiagnostics.log("profile", "role_unresolved")
      }
    }
  }

  private suspend fun publishProfileUpdate(
    context: ProfileLoadContext,
    tracker: ProfileLoadTracker,
    updated: UserProfile,
  ) {
    currentCoroutineContext().ensureActive()
    ensureEpochAndAccount(context)
    saveProfileGuarded(
      profile = updated,
      startEpoch = context.startEpoch,
      storageContext = context.storageContext,
      stillCurrent = context.stillCurrent,
    )
    tracker.profile = updated
    context.onPart(updated)
  }

  private suspend fun runProfilePart(
    context: ProfileLoadContext,
    tracker: ProfileLoadTracker,
    request: ProfileRequest,
    action: suspend () -> Unit,
  ) {
    currentCoroutineContext().ensureActive()
    if (!isOperationCurrent(context.account, context.stillCurrent)) {
      throw EiosSessionUnavailable()
    }
    try {
      action()
      if (!isOperationCurrent(context.account, context.stillCurrent)) {
        throw EiosSessionUnavailable()
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (error: Exception) {
      tracker.firstFailure = recordFailure(tracker.firstFailure, error, request)
      if (!shouldMarkIncomplete(error, context.account, context.stillCurrent)) {
        throw error
      }
      tracker.incomplete = true
    } finally {
      context.onPartFinished(request)
    }
  }

  private fun ensureEpochAndAccount(context: ProfileLoadContext) {
    if (!isOperationCurrent(context.account, context.stillCurrent) ||
      cacheEpoch !== context.startEpoch
    ) {
      throw EiosSessionUnavailable()
    }
  }

  private suspend fun fetchIdentityResponse(
    account: AccountIdentity,
    forceRefresh: Boolean,
  ): JsonObject {
    val seed = if (!forceRefresh) {
      authorizedClient.consumeInitialProfile(account)
    } else {
      null
    }
    if (seed != null && isSufficientIdentitySeed(seed, account.role)) {
      ProfileDiagnostics.log("identity", "reused_initial_seed=true")
      return seed
    }
    val identityPath = if (browser) {
      EiosApi.WEB_PROFILE
    } else {
      ProfileRequest.IDENTITY.path
    }
    return authorizedClient.read(identityPath)
  }

  private fun isSufficientIdentitySeed(body: JsonObject, role: AccountType?): Boolean {
    if (extractProfileName(body).isEmpty()) {
      return false
    }
    if (browser && role == AccountType.TEACHER && "empList" !in body) {
      return false
    }
    return true
  }

  private fun extractProfileName(response: JsonObject): String {
    val identity = response["userInfo"] as? JsonObject ?: response
    return NAME_FIELDS.mapNotNull { (mobile, web) ->
      (identity.text(mobile) ?: identity.text(web))
        ?.trim()
        ?.takeIf(String::isNotEmpty)
    }.joinToString(" ")
  }

  private suspend fun loadTeacherDepartmentsPart(area: JsonObject?): List<String> {
    val response = if (browser) {
      area ?: throw EiosInvalidResponse()
    } else {
      authorizedClient.read(ProfileRequest.EMPLOYEE_INFO.path)
    }
    if (verboseDiagnostics) {
      ProfileDiagnostics.log(
        "employee_info",
        "emp_list=${ProfileDiagnostics.shape(response["empList"])}",
      )
    }
    val employees = response.objects("empList")
    if (verboseDiagnostics) {
      val depPresent = employees.any { entry -> !entry.text("DEP").isNullOrBlank() }
      val institutePresent = employees.any { entry -> "INSTITUTE" in entry || "FACULTY" in entry }
      val departmentPresent = employees.any { entry -> "DEPARTMENT" in entry || "CHAIR" in entry }
      val positionPresent = employees.any { entry -> "POSITION" in entry || "POST" in entry }
      ProfileDiagnostics.log(
        "employee_info",
        "dep_present=$depPresent institute_key_present=$institutePresent " +
          "department_key_present=$departmentPresent position_key_present=$positionPresent",
      )
    }
    return employees
      .mapNotNull { entry -> entry.text("DEP")?.trim()?.takeIf(String::isNotEmpty) }
      .distinct()
  }

  /**
   * Returns true if photo metadata/download completed cleanly (or the user has no cached photo
   * and EIOS explicitly returned null/empty), or false when the part must remain incomplete so an
   * unconfirmed response does not overwrite or falsely reconfirm an existing cached photo.
   */
  private suspend fun loadPhotoPart(
    context: ProfileLoadContext,
    currentProfile: UserProfile,
    area: JsonObject?,
    publish: suspend (UserProfile) -> Unit,
  ): Boolean {
    val info = if (browser) {
      area ?: throw EiosInvalidResponse()
    } else {
      authorizedClient.read(ProfileRequest.USER_INFO.path)
    }
    val userInfo = info["userInfo"] as? JsonObject
    val photoInfo = resolvePhotoFieldInfo(userInfo)
    val url = photoInfo.validUrl
    if (verboseDiagnostics) {
      ProfileDiagnostics.log(
        "user_info",
        "user_info=${ProfileDiagnostics.shape(info["userInfo"])} " +
          "photo_field=${ProfileDiagnostics.shape(photoInfo.field)} " +
          "photo_url_present=${url != null}",
      )
    }
    if (url == null) {
      return handleMissingPhotoUrl(currentProfile, photoInfo)
    }
    val activeAccount = authorizedClient.currentAccount()
      ?.takeIf { candidate -> context.account.matchesScheduleAccount(candidate) }
      ?: throw EiosSessionUnavailable()
    val phase = authorization.value.phase
    if (phase == EiosAuthPhase.SIGNED_OUT || phase.waitsForUser) {
      throw EiosSessionUnavailable()
    }
    val encoded = downloadAndEncodeDeduplicated(
      context = context,
      activeAccount = activeAccount,
      url = url,
      sameOriginOnly = browser || currentProfile.role != AccountType.TEACHER,
    )
    publish(currentProfile.copy(photo = encoded))
    return true
  }

  private suspend fun downloadAndEncodeDeduplicated(
    context: ProfileLoadContext,
    activeAccount: AccountIdentity,
    url: String,
    sameOriginOnly: Boolean,
  ): String {
    val key = PhotoDownloadKey(activeAccount.sessionGeneration, context.startEpoch, url)
    while (true) {
      ensureEpochAndAccount(context)
      val candidate = CompletableDeferred<String>()
      val existing = inFlightPhotos.putIfAbsent(key, candidate)
      if (existing != null) {
        val joined = try {
          existing.await()
        } catch (_: CancellationException) {
          currentCoroutineContext().ensureActive()
          continue
        }
        ensureEpochAndAccount(context)
        return joined
      }
      return try {
        val bytes = authorizedClient.downloadPhoto(
          expected = activeAccount,
          url = url,
          sameOriginOnly = sameOriginOnly,
        )
        val encoded = photoCodec.validateAndEncode(bytes)
        candidate.complete(encoded)
        encoded
      } catch (error: Throwable) {
        inFlightPhotos.remove(key, candidate)
        candidate.completeExceptionally(error)
        throw error
      } finally {
        inFlightPhotos.remove(key, candidate)
      }
    }
  }

  private suspend fun resolvePhotoFieldInfo(userInfo: JsonObject?): PhotoFieldInfo {
    val field = if (browser) {
      val metadata = authorizedClient.read(BROWSER_PHOTO_METADATA_PATH)
      if (metadata.flag("success") != true) {
        throw EiosInvalidResponse()
      }
      metadata["photoPath"]
    } else {
      userInfo?.get("PHOTO_URL")
    }
    return classifyPhotoField(field)
  }

  private fun classifyPhotoField(field: JsonElement?): PhotoFieldInfo = when (field) {
    null -> PhotoFieldInfo(null, validUrl = null, missingKind = MissingPhotoKind.MISSING_FIELD)

    JsonNull ->
      PhotoFieldInfo(JsonNull, validUrl = null, missingKind = MissingPhotoKind.EXPLICIT_EMPTY)

    is JsonPrimitive -> {
      if (!field.isString) {
        throw EiosInvalidResponse()
      }
      val clean = field.content.trim()
      if (clean.isEmpty()) {
        PhotoFieldInfo(field, validUrl = null, missingKind = MissingPhotoKind.EXPLICIT_EMPTY)
      } else {
        val resolved = if (browser) {
          validatedBrowserPhotoPath(clean)
        } else {
          clean
        }
        PhotoFieldInfo(field, validUrl = resolved, missingKind = null)
      }
    }

    else -> throw EiosInvalidResponse()
  }

  private fun validatedBrowserPhotoPath(clean: String): String {
    if (!isSafeBrowserPhotoPath(clean)) {
      throw EiosInvalidResponse()
    }
    return "/api/storage/$clean"
  }

  private fun handleMissingPhotoUrl(
    currentProfile: UserProfile,
    photoInfo: PhotoFieldInfo,
  ): Boolean {
    // Server semantics of null/empty photo metadata are unconfirmed on live EIOS.
    // Never delete an existing valid cached photo and never mark an uncertain response fresh.
    if (photoInfo.missingKind == MissingPhotoKind.MISSING_FIELD) {
      return false
    }
    return currentProfile.photo == null
  }

  private fun recordFailure(
    firstFailure: Exception?,
    error: Exception,
    request: ProfileRequest,
  ): Exception {
    val recorded = if (firstFailure == null) {
      error
    } else {
      if (firstFailure !== error) {
        firstFailure.addSuppressed(error)
      }
      firstFailure
    }
    ProfileDiagnostics.log(request.label, "part_error=${ProfileDiagnostics.failure(error)}")
    return recorded
  }

  private fun shouldMarkIncomplete(
    error: Exception,
    account: AccountIdentity,
    stillCurrent: () -> Boolean,
  ): Boolean = when (error) {
    is EiosAuthFailure -> {
      // SERVICE_UNAVAILABLE can mean either a failed resource or failed session recovery.
      error.problem == EiosAuthProblem.SERVICE_UNAVAILABLE &&
        authorization.value.phase == EiosAuthPhase.READY &&
        isOperationCurrent(account, stillCurrent)
    }

    is EiosSessionUnavailable -> false

    is EiosError, is IOException, is IllegalArgumentException -> true

    else -> false
  }

  private fun notifyCompletedParts(role: AccountType?, onPartFinished: (ProfileRequest) -> Unit) {
    onPartFinished(ProfileRequest.IDENTITY)
    when (role) {
      AccountType.STUDENT -> onPartFinished(ProfileRequest.OWN_GROUPS)
      AccountType.TEACHER -> onPartFinished(ProfileRequest.EMPLOYEE_INFO)
      null -> Unit
    }
    onPartFinished(ProfileRequest.USER_INFO)
  }

  private fun isOperationCurrent(account: AccountIdentity, stillCurrent: () -> Boolean): Boolean =
    stillCurrent() && authorizedClient.isSameScheduleAccount(account)

  private fun alignProfileWithAccount(profile: UserProfile, account: AccountIdentity): UserProfile {
    val resolvedRole = if (profile.role == null && account.role == AccountType.STUDENT) {
      AccountType.STUDENT
    } else {
      profile.role
    }
    val resolvedUserId = profile.userId ?: account.userId
    return if (resolvedRole == profile.role && resolvedUserId == profile.userId) {
      profile
    } else {
      profile.copy(role = resolvedRole, userId = resolvedUserId)
    }
  }

  private fun updateProfileState(
    account: AccountIdentity,
    startEpoch: Any,
    transform: (ProfileState) -> ProfileState,
  ) {
    stateFlow.update { current ->
      if (!authorizedClient.isSameScheduleAccount(account) || cacheEpoch !== startEpoch) {
        current
      } else {
        transform(current)
      }
    }
  }

  private companion object {
    const val BROWSER_PHOTO_METADATA_PATH = "/api/security/users/photo"
    val NAME_FIELDS = listOf(
      "lastName" to "LAST_NAME",
      "firstName" to "FIRST_NAME",
      "middleName" to "MIDDLE_NAME",
    )
  }
}
