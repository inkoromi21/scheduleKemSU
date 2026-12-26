package ru.schedulekemsu.app.data.profile

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.CacheFreshness
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosAuthFailure
import ru.schedulekemsu.app.EiosAuthPhase
import ru.schedulekemsu.app.EiosAuthProblem
import ru.schedulekemsu.app.EiosAuthState
import ru.schedulekemsu.app.EiosError
import ru.schedulekemsu.app.EiosInvalidResponse
import ru.schedulekemsu.app.EiosSessionUnavailable
import ru.schedulekemsu.app.LocalData
import ru.schedulekemsu.app.NetworkClock
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.OwnGroup
import ru.schedulekemsu.app.ProfileCache
import ru.schedulekemsu.app.ProfileDiagnostics
import ru.schedulekemsu.app.ProfileRequest
import ru.schedulekemsu.app.ProfileStudy
import ru.schedulekemsu.app.SystemNetworkClock
import ru.schedulekemsu.app.UserProfile
import ru.schedulekemsu.app.data.auth.SessionChangeEvent
import ru.schedulekemsu.app.data.local.AndroidPhotoCodec
import ru.schedulekemsu.app.data.network.EiosAuthorizedClient
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.flag
import ru.schedulekemsu.app.number
import ru.schedulekemsu.app.numberOrNull
import ru.schedulekemsu.app.objects
import ru.schedulekemsu.app.requiredText
import ru.schedulekemsu.app.text

/**
 * Atomic, immutable in-memory snapshot of profile data bound to a single [AccountIdentity]
 * session generation, eliminating torn reads between login, profile, and own groups (CONC-06).
 */
internal data class ProfileState(
  val sessionGeneration: Long? = null,
  val login: String? = null,
  val profile: UserProfile? = null,
  val ownGroups: List<OwnGroup> = emptyList(),
)

/**
 * Owns user profile loading, student metadata ([OwnGroup], [ProfileStudy]), profile photo
 * retrieval, freshness policies, and thread-safe in-memory profile caching.
 */
internal class ProfileRepository(
  private val authorizedClient: EiosAuthorizedClient,
  private val requestGate: ScheduleRequestGate,
  private val authorization: StateFlow<EiosAuthState>,
  private val local: LocalData? = null,
  private val policy: NetworkPolicy = NetworkPolicy(),
  private val clock: NetworkClock = SystemNetworkClock,
  private val browser: Boolean = false,
  private val photoCodec: PhotoCodec = AndroidPhotoCodec,
  private val onSemesterChanged: () -> Unit = {},
  private val verboseDiagnostics: Boolean = false,
) {
  private data class ProfileLoadKey(
    val sessionGeneration: Long,
    val refreshOwnGroups: Boolean,
    val forceRefresh: Boolean,
  )

  private data class PhotoFieldInfo(val field: JsonElement?, val rawUrl: String?)

  private val freshness = CacheFreshness(policy)
  private val stateFlow = MutableStateFlow(ProfileState())
  val state: StateFlow<ProfileState> = stateFlow.asStateFlow()

  @Volatile
  private var cacheEpoch: Any = Any()
  private val inFlightLoads = ConcurrentHashMap<ProfileLoadKey, CompletableDeferred<UserProfile>>()

  val profileStudyChanges: Flow<Int> = local?.profileStudyChanges ?: emptyFlow()

  fun onSessionChanged(event: SessionChangeEvent) {
    when (event) {
      SessionChangeEvent.STUDENT_ROLE_RESOLVED -> discardCachedProfile()
      SessionChangeEvent.SESSION_REPLACED -> clearMemoryCache()
      SessionChangeEvent.LOGGED_OUT -> clearMemoryCache()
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
    return snapshot.profile?.takeIf { cached -> cached.role == account.role }
  }

  fun currentOwnGroups(): List<OwnGroup> {
    val account = authorizedClient.currentAccount() ?: return emptyList()
    val snapshot = stateFlow.value
    if (snapshot.sessionGeneration != account.sessionGeneration ||
      snapshot.login != account.login
    ) {
      return emptyList()
    }
    return snapshot.ownGroups
  }

  suspend fun restoreLocalProfile(account: AccountIdentity): UserProfile? {
    val startEpoch = cacheEpoch
    if (!authorizedClient.isSameAccount(account)) {
      return null
    }
    val restored = local?.readProfile(account.login)?.takeIf { item -> item.role == account.role }
    val groups = local?.readOwnGroups(account.login).orEmpty()
    if (!authorizedClient.isSameAccount(account) || cacheEpoch !== startEpoch) {
      return null
    }
    updateProfileState(account, startEpoch) { current ->
      current.copy(
        sessionGeneration = account.sessionGeneration,
        login = account.login,
        profile = restored,
        ownGroups = groups.ifEmpty { current.ownGroupsFor(account) },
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
    val stored = local?.readProfile(account.login)?.takeIf { item -> item.role == account.role }
    if (!isOperationCurrent(account, stillCurrent)) {
      return null
    }
    val updatedAt = if (stored != null) local?.readProfileUpdatedAt(account.login) else null
    if (!isOperationCurrent(account, stillCurrent)) {
      return null
    }
    val hasOwnGroups = account.role == AccountType.STUDENT &&
      local?.readOwnGroups(account.login).orEmpty().isNotEmpty()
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
          ownGroups = current.ownGroupsFor(account),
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
    if (profile.role != account.role ||
      !isOperationCurrent(account, stillCurrent) ||
      cacheEpoch !== startEpoch
    ) {
      throw EiosSessionUnavailable()
    }
    if (local != null && storageContext != null) {
      local.withCapturedGeneration(storageContext) {
        local.saveProfile(account.login, profile)
      }
    }
    if (!isOperationCurrent(account, stillCurrent) || cacheEpoch !== startEpoch) {
      throw EiosSessionUnavailable()
    }
    updateProfileState(account, startEpoch) { current ->
      current.copy(
        sessionGeneration = account.sessionGeneration,
        login = account.login,
        profile = profile,
        ownGroups = current.ownGroupsFor(account),
      )
    }
  }

  suspend fun readProfileStudies(login: String): List<ProfileStudy>? {
    val account = authorizedClient.currentAccount()
      ?.takeIf { current -> current.login == login && current.role == AccountType.STUDENT }
      ?: return null
    val studies = local?.readProfileStudies(login).orEmpty()
    return studies.takeIf { authorizedClient.isSameAccount(account) }
  }

  suspend fun loadOwnGroups(): List<Choice> = withContext(Dispatchers.IO) {
    val startEpoch = cacheEpoch
    val storageContext = local?.accountContext
    val requestAccount = authorizedClient.currentAccount() ?: throw EiosSessionUnavailable()
    val items = requestGate.read(Catalog.OWN.method).objects(Catalog.OWN.list)
    if (!authorizedClient.isSameAccount(requestAccount) || cacheEpoch !== startEpoch) {
      throw EiosSessionUnavailable()
    }
    val updatedGroups = items.map { item ->
      OwnGroup(
        id = item.number("groupId"),
        name = item.requiredText("groupName"),
        instituteId = item.numberOrNull("facultyId"),
        instituteName = item.text("facultyName"),
        studyYear = item.numberOrNull("studyYear"),
        semesterId = item.numberOrNull("semesterId"),
      )
    }
    ProfileDiagnostics.logStudyYears(updatedGroups)
    val previousGroups = currentOwnGroups()
    if (hasSemesterChanged(previousGroups, updatedGroups)) {
      onSemesterChanged()
    }
    if (!authorizedClient.isSameAccount(requestAccount) || cacheEpoch !== startEpoch) {
      throw EiosSessionUnavailable()
    }
    if (local != null && storageContext != null) {
      local.withCapturedGeneration(storageContext) {
        local.saveOwnGroups(requestAccount.login, updatedGroups)
      }
    }
    if (!authorizedClient.isSameAccount(requestAccount) || cacheEpoch !== startEpoch) {
      throw EiosSessionUnavailable()
    }
    updateProfileState(requestAccount, startEpoch) { current ->
      current.copy(
        sessionGeneration = requestAccount.sessionGeneration,
        login = requestAccount.login,
        profile = current.profileFor(requestAccount),
        ownGroups = updatedGroups,
      )
    }
    updatedGroups
      .map { group -> Choice(group.id, group.name, Catalog.OWN.kind) }
      .sortedBy(Choice::name)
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
    val resultFromLocal = if (previous == null) profileCache(stillCurrent) else null
    val initial = (previous ?: resultFromLocal?.profile)
      ?.takeIf { item -> item.role == account.role }
      ?: UserProfile(role = account.role)
    val tracker = ProfileLoadTracker(initial)

    runProfilePart(context, tracker, ProfileRequest.IDENTITY) {
      loadIdentityPart(context, tracker)
    }
    loadRoleMetadataPart(context, tracker)
    runProfilePart(context, tracker, ProfileRequest.USER_INFO) {
      val photoUpdated = loadPhotoPart(account, tracker.profile, tracker.area) { updated ->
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
        role = authorizedClient.currentAccount()?.role,
        name = name.ifEmpty { tracker.profile.name.orEmpty() }.ifBlank { null },
      ),
    )
  }

  private suspend fun loadRoleMetadataPart(
    context: ProfileLoadContext,
    tracker: ProfileLoadTracker,
  ) {
    when (tracker.profile.role) {
      AccountType.STUDENT -> runProfilePart(context, tracker, ProfileRequest.OWN_GROUPS) {
        loadStudentGroupsPart(
          context.account,
          context.startEpoch,
          context.refreshOwnGroups,
          context.stillCurrent,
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
        tracker.incomplete = true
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
    val seed = if (!forceRefresh) authorizedClient.consumeInitialProfile(account) else null
    if (seed != null && isSufficientIdentitySeed(seed, account.role)) {
      ProfileDiagnostics.log("identity", "reused_initial_seed=true")
      return seed
    }
    val identityPath = if (browser) EiosApi.WEB_PROFILE else ProfileRequest.IDENTITY.path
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

  private suspend fun loadStudentGroupsPart(
    account: AccountIdentity,
    startEpoch: Any,
    refreshOwnGroups: Boolean,
    stillCurrent: () -> Boolean,
  ) {
    if (refreshOwnGroups && !browser) {
      loadOwnGroups()
      return
    }
    val groups = currentOwnGroups().ifEmpty {
      val cached = local?.readOwnGroups(account.login).orEmpty()
      if (!isOperationCurrent(account, stillCurrent)) {
        throw EiosSessionUnavailable()
      }
      if (cached.isNotEmpty()) {
        updateProfileState(account, startEpoch) { current ->
          current.copy(
            sessionGeneration = account.sessionGeneration,
            login = account.login,
            profile = current.profileFor(account),
            ownGroups = cached,
          )
        }
      }
      cached
    }
    if (groups.isEmpty() && !browser) {
      loadOwnGroups()
    } else {
      ProfileDiagnostics.logStudyYears(groups)
    }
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
   * Returns true if photo metadata/download completed cleanly (including confirmed absence of a
   * student photo), or false when the part should be marked incomplete.
   */
  private suspend fun loadPhotoPart(
    account: AccountIdentity,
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
    val url = photoInfo.rawUrl?.trim()?.takeIf(String::isNotEmpty)
    if (verboseDiagnostics) {
      ProfileDiagnostics.log(
        "user_info",
        "user_info=${ProfileDiagnostics.shape(info["userInfo"])} " +
          "photo_field=${ProfileDiagnostics.shape(photoInfo.field)} " +
          "photo_url_present=${url != null}",
      )
    }
    if (url == null) {
      return handleMissingPhotoUrl(currentProfile, photoInfo, publish)
    }
    val activeAccount = authorizedClient.currentAccount()
      ?.takeIf { candidate -> candidate.matchesAccount(account) }
      ?: throw EiosSessionUnavailable()
    if (authorization.value.phase != EiosAuthPhase.READY) {
      throw EiosSessionUnavailable()
    }
    val bytes = authorizedClient.downloadPhoto(
      expected = activeAccount,
      url = url,
      sameOriginOnly = browser || currentProfile.role != AccountType.TEACHER,
    )
    val encoded = photoCodec.validateAndEncode(bytes)
    publish(currentProfile.copy(photo = encoded))
    return true
  }

  private suspend fun resolvePhotoFieldInfo(userInfo: JsonObject?): PhotoFieldInfo {
    if (!browser) {
      return PhotoFieldInfo(userInfo?.get("PHOTO_URL"), userInfo?.text("PHOTO_URL"))
    }
    val metadata = authorizedClient.read(BROWSER_PHOTO_METADATA_PATH)
    if (metadata.flag("success") != true) {
      throw EiosInvalidResponse()
    }
    val rawUrl = metadata.text("photoPath")?.let(::validatedBrowserPhotoPath)
    return PhotoFieldInfo(metadata["photoPath"], rawUrl)
  }

  private fun validatedBrowserPhotoPath(path: String): String {
    val clean = path.trim()
    if (clean.isBlank()) {
      return ""
    }
    val segment = clean.substringAfterLast('/')
    if (!BROWSER_PHOTO_PATH_REGEX.matches(clean) || segment in INVALID_PATH_SEGMENTS) {
      throw EiosInvalidResponse()
    }
    return "/api/storage/$clean"
  }

  private suspend fun handleMissingPhotoUrl(
    currentProfile: UserProfile,
    photoInfo: PhotoFieldInfo,
    publish: suspend (UserProfile) -> Unit,
  ): Boolean {
    if (currentProfile.role == AccountType.STUDENT) {
      if ((photoInfo.field == JsonNull || photoInfo.rawUrl != null) &&
        currentProfile.photo != null
      ) {
        publish(currentProfile.copy(photo = null))
      }
      return true
    }
    return currentProfile.photo == null && (photoInfo.field == JsonNull || photoInfo.rawUrl != null)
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

  private fun hasSemesterChanged(previous: List<OwnGroup>, updated: List<OwnGroup>): Boolean =
    updated.any { candidate ->
      candidate.semesterId != null && previous.any { existing ->
        existing.id == candidate.id &&
          existing.semesterId != null &&
          existing.semesterId != candidate.semesterId
      }
    }

  private fun isOperationCurrent(account: AccountIdentity, stillCurrent: () -> Boolean): Boolean =
    stillCurrent() && authorizedClient.isSameAccount(account)

  private fun updateProfileState(
    account: AccountIdentity,
    startEpoch: Any,
    transform: (ProfileState) -> ProfileState,
  ) {
    stateFlow.update { current ->
      if (!authorizedClient.isSameAccount(account) || cacheEpoch !== startEpoch) {
        current
      } else {
        transform(current)
      }
    }
  }

  private fun ProfileState.ownGroupsFor(account: AccountIdentity): List<OwnGroup> =
    if (sessionGeneration == account.sessionGeneration && login == account.login) {
      ownGroups
    } else {
      emptyList()
    }

  private fun ProfileState.profileFor(account: AccountIdentity): UserProfile? =
    if (sessionGeneration == account.sessionGeneration && login == account.login) {
      profile
    } else {
      null
    }

  private companion object {
    const val BROWSER_PHOTO_METADATA_PATH = "/api/security/users/photo"
    val BROWSER_PHOTO_PATH_REGEX = Regex("private/user-photos/[A-Za-z0-9._-]+")
    val INVALID_PATH_SEGMENTS = setOf(".", "..")
    val NAME_FIELDS = listOf(
      "lastName" to "LAST_NAME",
      "firstName" to "FIRST_NAME",
      "middleName" to "MIDDLE_NAME",
    )
  }
}
