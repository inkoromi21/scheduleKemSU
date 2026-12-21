package ru.schedulekemsu.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeSource
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

private class ScheduleReadBatch : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ScheduleReadBatch>
    val startedAt = System.nanoTime()
    val calendar = mutableMapOf<String, JsonObject>()
}

internal class ScheduleRepository(
    api: EiosApi,
    private val local: LocalData? = null,
    saveSession: suspend (Session) -> Unit = {},
    authClock: TimeSource = TimeSource.Monotonic,
    private val restoreStoredSession: suspend () -> Session? = { null },
    private val policy: NetworkPolicy = NetworkPolicy(),
    private val clock: NetworkClock = SystemNetworkClock
) {
    private val freshness = CacheFreshness(policy)
    private val browser = api.browser
    val isBrowser: Boolean get() = browser
    private val auth = EiosSessionManager(api, authClock, saveSession)
    val authorization = auth.authorization
    @Volatile private var semesterCalendar: ScheduleCalendarData? = null
    @Volatile private var requestEpoch = Any()
    @Volatile private var accountScheduleKeys = emptySet<Pair<ScheduleKind, Int>>()
    private var ownGroups: List<OwnGroup> = emptyList()
    private var profileCacheLogin: String? = null
    private var profileCache: UserProfile? = null
    val profileStudyChanges: Flow<Int> = local?.profileStudyChanges ?: emptyFlow()
    private val directoryPause = api::paused
    private val memoryUpdatedAt = ConcurrentHashMap<Catalog, Long>()
    private data class FacultyPart(val entries: List<ScheduleDirectoryEntry>, val savedAt: Long)
    private val pendingGroups = ConcurrentHashMap<Int, FacultyPart>()
    private val directoryLocks = mapOf(Catalog.GROUPS to Mutex(), Catalog.TEACHERS to Mutex())
    private val directoryCache = ConcurrentHashMap<ScheduleKind, List<ScheduleDirectoryEntry>>()
    private data class RequestKey(val epoch: Any, val method: String, val query: Map<String, Int>)
    private data class ScheduleResponse(val body: JsonObject, val receivedAt: Long)
    private data class RecentResponse(val at: Long, val response: ScheduleResponse)
    private val requests = ConcurrentHashMap<RequestKey, CompletableDeferred<ScheduleResponse>>()
    private val recentResponses = linkedMapOf<RequestKey, RecentResponse>()

    var session: Session?
        get() = auth.session
        set(value) {
            val previous = auth.session
            val resolvingStudent = previous != null && previous.role == null && value?.role == AccountType.STUDENT &&
                previous.matchesScheduleAccount(value)
            if (previous?.let { Triple(it.login, it.role, it.teacherName) } !=
                value?.let { Triple(it.login, it.role, it.teacherName) }
            ) {
                profileCache = null
                profileCacheLogin = null
                if (!resolvingStudent) {
                    ownGroups = emptyList()
                    resetRequestScope()
                }
            }
            auth.session = value
        }

    suspend fun login(login: String, password: String) = auth.login(login, password).also {
        if (it != null) resetRequestScope()
    }

    suspend fun confirm(login: String, code: String, password: String) =
        auth.confirm(login, code, password).also { resetRequestScope() }

    suspend fun confirmRecovery(code: String) = auth.confirmRecovery(code)

    suspend fun requestRecoveryCode() = auth.requestRecoveryCode()

    suspend fun replacePassword(password: String) = auth.replacePassword(password)

    suspend fun cancelLogin() = auth.cancelLogin()

    suspend fun logout() {
        try {
            auth.logout(clearAccount = { local?.clearAccount() ?: Unit })
        } finally {
            clearRepositoryCaches()
        }
    }

    suspend fun cacheUsage(login: String): CacheUsage? {
        val account = session?.takeIf { it.login == login } ?: return null
        val usage = local?.cacheUsage(login) ?: return null
        return usage.takeIf { isSameProfile(account) }
    }

    suspend fun clearCachedData(login: String) {
        val account = session?.takeIf { it.login == login } ?: throw EiosSessionUnavailable()
        try {
            local?.clearCachedData(login)
            if (!isSameProfile(account)) throw EiosSessionUnavailable()
        } finally {
            clearRepositoryCaches()
        }
    }

    private fun resetRequestScope() {
        accountScheduleKeys = emptySet()
        synchronized(recentResponses) {
            requestEpoch = Any()
            recentResponses.clear()
        }
    }

    suspend fun profileCache(stillCurrent: () -> Boolean = { true }): ProfileCache? {
        val account = session ?: return null
        if (!stillCurrent() || !isSameProfile(account)) return null
        val stored = local?.readProfile(account.login)?.takeIf { it.role == account.role }
        if (!stillCurrent() || !isSameProfile(account)) return null
        val updatedAt = if (stored != null) local?.readProfileUpdatedAt(account.login) else null
        if (!stillCurrent() || !isSameProfile(account)) return null
        val hasLocalData = stored != null ||
            (account.role == AccountType.STUDENT && local?.readOwnGroups(account.login).orEmpty().isNotEmpty())
        if (!stillCurrent() || !isSameProfile(account)) return null
        profileCache = stored
        profileCacheLogin = account.login
        return ProfileCache(
            stored,
            hasLocalData,
            updatedAt = updatedAt,
            isFresh = stored != null && freshness.profile(updatedAt, clock.epochMillis())
        )
    }

    fun isPersonalScheduleFresh(cached: List<TimeTable>): Boolean {
        val personal = cached.filter { it.snapshot.personal }
        if (personal.isEmpty()) return false
        val now = clock.epochMillis()
        return personal.all { freshness.personalSchedule(it.snapshot.receivedAt, now) }
    }

    fun shouldRefreshPersonalSchedule(cached: List<TimeTable>, force: Boolean = false): Boolean {
        if (force) return true
        val personal = cached.filter { it.snapshot.personal }
        return personal.isEmpty() || !isPersonalScheduleFresh(personal)
    }

    fun shouldRefreshRelatedSchedule(table: TimeTable, force: Boolean = false): Boolean =
        freshness.shouldRefresh(
            force = force,
            hasRequiredData = table.snapshot.receivedAt != null,
            lastSuccess = table.snapshot.receivedAt,
            now = clock.epochMillis(),
            ttl = policy.relatedScheduleSyncInterval
        )

    // Missing days belong to the DAY slot. A silent TTL refresh has no manual
    // indicator, so starting it too would let the screen request the same day.
    fun shouldRefreshOnOpen(table: TimeTable, day: Int, calendar: LocalAcademicCalendar): Boolean =
        !table.snapshot.personal && table.dayDataOn(day, calendar) != null &&
            shouldRefreshRelatedSchedule(table)

    suspend fun saveProfile(profile: UserProfile, stillCurrent: () -> Boolean = { true }) {
        val account = session ?: throw EiosSessionUnavailable()
        if (profile.role != account.role || !stillCurrent() || !isSameProfile(account)) throw EiosSessionUnavailable()
        local?.saveProfile(account.login, profile)
        if (!stillCurrent() || !isSameProfile(account)) throw EiosSessionUnavailable()
        profileCache = profile
        profileCacheLogin = account.login
    }

    fun cachedProfile(): UserProfile? {
        val account = session ?: return null
        return profileCache?.takeIf { profileCacheLogin == account.login && it.role == account.role }
    }

    fun discardCachedProfile() {
        profileCache = null
        profileCacheLogin = null
    }

    suspend fun readProfileStudies(login: String): List<ProfileStudy>? {
        val account = session?.takeIf { it.login == login && it.role == AccountType.STUDENT } ?: return null
        val studies = local?.readProfileStudies(login).orEmpty()
        return studies.takeIf { isSameProfile(account) }
    }

    suspend fun profile(
        previous: UserProfile?,
        refreshOwnGroups: Boolean,
        onPartFinished: (ProfileRequest) -> Unit,
        stillCurrent: () -> Boolean = { true },
        onPart: suspend (updated: UserProfile) -> Unit
    ): UserProfile = withContext(ProfileDiagnostics) {
        val account = session ?: throw EiosSessionUnavailable()
        val resultFromLocal = if (previous == null) profileCache(stillCurrent) else null
        var result = (previous ?: resultFromLocal?.profile)?.takeIf { it.role == account.role }
            ?: UserProfile(role = account.role)
        suspend fun publish(updated: UserProfile) {
            currentCoroutineContext().ensureActive()
            if (!stillCurrent() || session?.login != account.login || session?.role != account.role || session?.teacherName != account.teacherName)
                throw EiosSessionUnavailable()
            saveProfile(updated, stillCurrent)
            result = updated
            onPart(result)
        }
        var incomplete = false
        var firstFailure: Exception? = null
        suspend fun part(request: ProfileRequest, action: suspend () -> Unit) {
            currentCoroutineContext().ensureActive()
            if (!stillCurrent() || !isSameProfile(account)) throw EiosSessionUnavailable()
            try {
                action()
                if (!stillCurrent() || !isSameProfile(account)) throw EiosSessionUnavailable()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (firstFailure == null) firstFailure = error
                else if (firstFailure !== error) firstFailure?.addSuppressed(error)
                ProfileDiagnostics.log(request.label, "part_error=${ProfileDiagnostics.failure(error)}")
                when (error) {
                    is EiosAuthFailure -> {
                        // SERVICE_UNAVAILABLE can mean either a failed resource or failed session recovery.
                        if (error.problem != EiosAuthProblem.SERVICE_UNAVAILABLE ||
                            authorization.value.phase != EiosAuthPhase.READY || !stillCurrent() || !isSameProfile(account)
                        ) throw error
                        incomplete = true
                    }
                    is EiosSessionUnavailable -> throw error
                    is EiosError, is java.io.IOException, is IllegalArgumentException -> incomplete = true
                    else -> throw error
                }
            } finally {
                onPartFinished(request)
            }
        }
        var area: JsonObject? = null
        part(ProfileRequest.IDENTITY) {
            val response = auth.read(if (browser) EiosApi.WEB_PROFILE else ProfileRequest.IDENTITY.path, emptyMap())
            if (browser) area = response
            val identity = response["userInfo"] as? JsonObject ?: response
            val name = listOf(
                "lastName" to "LAST_NAME",
                "firstName" to "FIRST_NAME",
                "middleName" to "MIDDLE_NAME"
            ).mapNotNull { (mobile, web) ->
                (identity.text(mobile) ?: identity.text(web))
                    ?.trim()?.takeIf(String::isNotEmpty)
            }.joinToString(" ")
            ProfileDiagnostics.log("identity", "name_present=${name.isNotEmpty()} role_field_present=${identity.containsKey("userType")}")
            if (name.isEmpty()) incomplete = true
            publish(result.copy(role = session?.role, name = name.ifEmpty { result.name.orEmpty() }.ifBlank { null }))
        }
        when (result.role) {
            AccountType.STUDENT -> part(ProfileRequest.OWN_GROUPS) {
                if (refreshOwnGroups && !browser) {
                    catalog(Catalog.OWN)
                } else {
                    val groups = ownGroups.ifEmpty {
                        val cached = local?.readOwnGroups(account.login).orEmpty()
                        if (!stillCurrent() || !isSameProfile(account)) throw EiosSessionUnavailable()
                        cached
                    }
                    if (groups.isEmpty() && !browser) catalog(Catalog.OWN)
                    else ProfileDiagnostics.logStudyYears(groups)
                }
            }
            AccountType.TEACHER -> part(ProfileRequest.EMPLOYEE_INFO) {
                val response = if (browser) area ?: throw EiosInvalidResponse()
                    else auth.read(ProfileRequest.EMPLOYEE_INFO.path, emptyMap())
                if (BuildConfig.DEBUG) {
                    ProfileDiagnostics.log("employee_info", "emp_list=${ProfileDiagnostics.shape(response["empList"])}")
                }
                val employees = response.objects("empList")
                if (BuildConfig.DEBUG) {
                    ProfileDiagnostics.log("employee_info",
                        "dep_present=${employees.any { !it.text("DEP").isNullOrBlank() }} " +
                            "institute_key_present=${employees.any { "INSTITUTE" in it || "FACULTY" in it }} " +
                            "department_key_present=${employees.any { "DEPARTMENT" in it || "CHAIR" in it }} " +
                            "position_key_present=${employees.any { "POSITION" in it || "POST" in it }}")
                }
                val departments = employees.mapNotNull { it.text("DEP")?.trim()?.takeIf(String::isNotEmpty) }.distinct()
                if (departments.isEmpty() && result.departments.isNotEmpty()) incomplete = true
                else publish(result.copy(departments = departments))
            }
            null -> {
                incomplete = true
                ProfileDiagnostics.log("profile", "role_unresolved")
            }
        }
        part(ProfileRequest.USER_INFO) {
            val info = if (browser) area ?: throw EiosInvalidResponse()
                else auth.read(ProfileRequest.USER_INFO.path, emptyMap())
            val userInfo = info["userInfo"] as? JsonObject
            val photoMetadata = if (browser) {
                auth.read("/api/security/users/photo", emptyMap())
            } else null

            if (photoMetadata != null &&
                photoMetadata.flag("success") != true) {
                throw EiosInvalidResponse()
            }

            val photoField = if (browser) {
                photoMetadata?.get("photoPath")
            } else userInfo?.get("PHOTO_URL")

            val rawUrl = if (browser) {
                photoMetadata?.text("photoPath")?.let { path ->
                    val clean = path.trim()
                    if (clean.isBlank()) "" else {
                        if (!clean.matches(
                            Regex("private/user-photos/[A-Za-z0-9._-]+")
                        ) || clean.substringAfterLast('/') in setOf(".", "..")) {
                            throw EiosInvalidResponse()
                        }
                        "/api/storage/$clean"
                    }
                }
            } else userInfo?.text("PHOTO_URL")
            val url = rawUrl?.trim()?.takeIf(String::isNotEmpty)
            if (BuildConfig.DEBUG) {
                ProfileDiagnostics.log("user_info", "user_info=${ProfileDiagnostics.shape(info["userInfo"])} " +
                    "photo_field=${ProfileDiagnostics.shape(photoField)} photo_url_present=${url != null}")
            }
            if (url == null) {
                if (result.role == AccountType.STUDENT) {
                    if ((photoField == JsonNull || rawUrl != null) && result.photo != null) {
                        publish(result.copy(photo = null))
                    }
                } else if (result.photo != null || (photoField != JsonNull && rawUrl == null)) {
                    incomplete = true
                }
            } else {
                val current = session?.takeIf { it.login == account.login }
                if (authorization.value.phase != EiosAuthPhase.READY) throw EiosSessionUnavailable()
                val bytes = auth.photo(current ?: throw EiosSessionUnavailable(), url,
                    sameOriginOnly = browser || result.role != AccountType.TEACHER)
                withContext(Dispatchers.Default) {
                    val bitmap = decodeProfileBitmap(bytes) ?: throw java.io.IOException()
                    bitmap.recycle()
                }
                val encoded = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                ProfileDiagnostics.log("photo_download", "base64_encoded")
                publish(result.copy(photo = encoded))
            }
        }
        if (incomplete) {
            ProfileDiagnostics.log("profile", "load_partial")
            throw EiosError("Не удалось полностью обновить профиль.").also { it.initCause(firstFailure) }
        }
        if (!stillCurrent() || !isSameProfile(account)) throw EiosSessionUnavailable()
        local?.markProfileUpdated(account.login, clock.epochMillis())
        if (!stillCurrent() || !isSameProfile(account)) throw EiosSessionUnavailable()
        result
    }

    private fun clearRepositoryCaches() {
        directoryCache.clear()
        memoryUpdatedAt.clear()
        pendingGroups.clear()
        semesterCalendar = null
        ownGroups = emptyList()
        profileCache = null
        profileCacheLogin = null
        resetRequestScope()
    }

    suspend fun restoreSession() = auth.restoreSession()

    suspend fun restoreLocalData(): RestoredLocalData? {
        val account = session ?: restoreStoredSession()?.also { session = it } ?: return null
        if (!isSameProfile(account)) return null
        val restoredProfile = local?.readProfile(account.login)?.takeIf { it.role == account.role }
        val calendar = local?.cachedCalendar()
        val restored = RestoredLocalData(
            session = account,
            selectedSubgroups = local?.selectedSubgroups(account.login).orEmpty(),
            schedules = local?.readSchedules(account.login).orEmpty(),
            academicPeriod = calendar?.period,
            observedWeeks = calendar?.observedWeeks.orEmpty(),
            profile = restoredProfile
        )
        if (!isSameProfile(account)) return null
        profileCache = restoredProfile
        profileCacheLogin = account.login
        return restored
    }

    suspend fun selectedSubgroups(): Map<Int, Int> {
        val account = session ?: return emptyMap()
        val selected = local?.selectedSubgroups(account.login).orEmpty()
        return selected.takeIf { isSameProfile(account) }.orEmpty()
    }

    suspend fun saveSelectedSubgroup(groupId: Int, subgroupId: Int?): Map<Int, Int> {
        val account = session ?: throw EiosSessionUnavailable()
        if (!isSameProfile(account)) throw EiosSessionUnavailable()
        val selected = local?.setSelectedSubgroup(account.login, groupId, subgroupId).orEmpty()
        if (!isSameProfile(account)) throw EiosSessionUnavailable()
        return selected
    }

    suspend fun scheduleDirectory(kind: ScheduleKind): List<ScheduleDirectoryEntry> {
        val account = session ?: return emptyList()
        val entries = local?.scheduleDirectory(kind) ?: directoryCache[kind].orEmpty()
        return entries.takeIf { isSameProfile(account) }.orEmpty()
    }

    suspend fun relatedSchedules(name: String, kind: ScheduleKind, known: List<TimeTable>): List<Choice> {
        val account = session ?: return emptyList()
        val matches = local?.relatedSchedules(name, kind, known).orEmpty()
        return matches.takeIf { isSameProfile(account) }.orEmpty()
    }

    suspend fun mergeLocalSchedules(
        existing: List<TimeTable>,
        choices: suspend () -> List<Choice>
    ): List<TimeTable> {
        val account = session ?: return existing
        val personal = local?.readSchedules(account.login).orEmpty()
        if (!isSameProfile(account)) return existing
        val currentChoices = choices()
        val personalKeys = personal.map { it.choice.key }.toSet()
        val shared = currentChoices.filter { it.key !in personalKeys }.mapNotNull { local?.universitySchedule(it) }
        if (!isSameProfile(account)) return existing
        return (personal + shared + existing).distinctBy { it.choice.key }
    }

    suspend fun refreshLocalSchedules(login: String, existing: List<TimeTable>): List<TimeTable> {
        val account = session?.takeIf { it.login == login } ?: return existing
        val tables = local?.readSchedules(login).orEmpty()
        if (!isSameProfile(account)) return existing
        return (tables.filter { it.snapshot.personal } + existing + tables).distinctBy { it.choice.key }
    }

    suspend fun readOpenedSchedule(choice: Choice, existing: List<TimeTable>): TimeTable? {
        if (existing.any { it.choice.key == choice.key && it.snapshot.personal }) return null
        val account = session ?: return null
        val shared = local?.universitySchedule(choice) ?: return null
        return shared.takeIf { isSameProfile(account) }
    }

    suspend fun saveSchedules(
        fresh: List<TimeTable>,
        stillCurrent: () -> Boolean = { true },
        canWrite: () -> Boolean = { true }
    ): List<TimeTable> {
        if (fresh.isEmpty() || !stillCurrent() || !canWrite()) return emptyList()
        val account = session ?: return emptyList()
        if (!stillCurrent() || !canWrite() || !isSameProfile(account)) return emptyList()
        local?.saveSchedules(account.login, fresh)
        if (!stillCurrent() || !canWrite() || !isSameProfile(account)) return emptyList()
        val savedPersonal = if (fresh.any { it.snapshot.personal }) local?.readSchedules(account.login).orEmpty()
            else emptyList()
        if (!stillCurrent() || !canWrite() || !isSameProfile(account)) return emptyList()
        val updated = fresh.distinctBy { it.choice.key }.map { table ->
            val stored = if (table.snapshot.personal) savedPersonal.firstOrNull { it.choice.key == table.choice.key }
                else local?.universitySchedule(table.choice)
            stored ?: table
        }
        if (!stillCurrent() || !canWrite() || !isSameProfile(account)) return emptyList()
        return updated
    }

    suspend fun readLocalAcademicCalendar(): LocalAcademicCalendar {
        val account = session
        val calendar = local?.cachedCalendar() ?: LocalAcademicCalendar(null, emptyMap())
        return if (account == null || isSameProfile(account)) calendar else LocalAcademicCalendar(null, emptyMap())
    }

    suspend fun refreshSchedules(
        selected: Choice?,
        onUnavailable: (Choice, Exception) -> Unit = { _, _ -> },
        onTable: suspend (TimeTable) -> Unit = {},
        shouldContinue: () -> Boolean = { true }
    ): List<TimeTable> = withContext(ScheduleReadBatch()) {
        restoreSession()
        val previous = session ?: return@withContext emptyList()
        if (browser) {
            if (!shouldContinue()) return@withContext emptyList()
            if (previous.role == AccountType.TEACHER) throw unconfirmedSchedule()
            val table = browserSchedule(previous)
            if (!shouldContinue() || !isSameProfile(previous)) return@withContext emptyList()
            if (previous.role == null) auth.recognizeStudent(previous)
            accountScheduleKeys = setOf(table.choice.key)
            onTable(table)
            return@withContext listOf(table)
        }
        val groups = if (previous.role != AccountType.TEACHER) catalog(Catalog.OWN)
            else emptyList()
        val current = session ?: return@withContext emptyList()
        // Legacy sessions may have valid tokens but no saved profile or password.
        val account = if (groups.isNotEmpty()) auth.recognizeStudent(current) else current
        val own = when (account.role) {
            AccountType.STUDENT -> groups
            AccountType.TEACHER -> account.teacherName?.let { name ->
                listOfNotNull(catalog(Catalog.TEACHERS).findTeacher(name))
            }.orEmpty()
            null -> emptyList()
        }
        // A catalog request may have renewed the session and received a different profile.
        val browsed = selected?.takeIf {
            account.role == AccountType.STUDENT && (it.kind == ScheduleKind.GROUP || it.kind == ScheduleKind.TEACHER)
        }
        val ownKeys = own.map(Choice::key).toSet()
        if (ownKeys.isNotEmpty() && isSameProfile(account)) accountScheduleKeys = ownKeys
        buildList {
            for (choice in (own + listOfNotNull(browsed)).distinctBy(Choice::key)) {
                if (!shouldContinue() || !isSameProfile(account)) break
                val table = try {
                    scheduleOrNull {
                        load(choice, allowWeekFallback = false, personal = choice.key in accountScheduleKeys)
                    }
                } catch (error: EiosRefreshFailure) {
                    throw error
                } catch (error: EiosTransientFailure) {
                    if (isSameProfile(account)) onUnavailable(choice, error)
                    continue
                }
                if (!isSameProfile(account)) break
                if (table != null) {
                    onTable(table)
                    add(table)
                } else onUnavailable(choice, unconfirmedSchedule())
            }
        }
    }

    suspend fun synchronizeSchedules(
        cached: List<TimeTable>,
        stillCurrent: () -> Boolean,
        persist: suspend (List<TimeTable>, () -> Boolean) -> List<TimeTable>,
        onUnavailable: (Choice, Exception) -> Unit = { _, _ -> },
        onTable: suspend (TimeTable) -> Unit = {},
        onSemester: suspend (Choice) -> Unit = {}
    ): ScheduleSynchronization {
        val received = mutableSetOf<Pair<ScheduleKind, Int>>()
        val unavailable = mutableSetOf<Pair<ScheduleKind, Int>>()
        var known = cached
        var completed = false
        refreshSchedules(
            selected = null,
            shouldContinue = stillCurrent,
            onUnavailable = { choice, error ->
                if (stillCurrent()) {
                    unavailable += choice.key
                    onUnavailable(choice, error)
                }
            },
            onTable = { table ->
                if (!stillCurrent()) return@refreshSchedules
                val saved = persist(listOf(table), stillCurrent)
                val stored = saved.firstOrNull() ?: return@refreshSchedules
                known = (saved + known).distinctBy { it.choice.key }
                received += stored.choice.key
                onTable(stored)
            }
        )
        for (choice in known.filter { !browser && it.choice.key in received }.map(TimeTable::choice)) {
            if (!stillCurrent()) break
            val cachedTable = known.firstOrNull { it.choice.key == choice.key }
            val semester = withContext(NetworkWork(NetworkPriority.SYNC, NetworkOperation.PERSONAL_SCHEDULE)) {
                loadMissingSemester(choice, cachedTable)
            }
            val saved = persist(semester.tables, stillCurrent)
            known = (saved + known).distinctBy { it.choice.key }
            if (!semester.complete) unavailable += choice.key
            onSemester(choice)
        }
        completed = stillCurrent()
        return ScheduleSynchronization(
            received = received,
            unavailable = unavailable,
            personal = known.filter { it.snapshot.personal && it.choice.key in received },
            completed = completed
        )
    }

    suspend fun readUniversitySchedule(choice: Choice): TimeTable? {
        val account = session ?: return null
        val table = local?.universitySchedule(choice) ?: return null
        return table.takeIf { isSameProfile(account) }
    }

    private fun isSameProfile(previous: Session): Boolean =
        session?.login == previous.login && session?.role == previous.role && session?.teacherName == previous.teacherName

    suspend fun loadRequestedSchedule(choice: Choice, knownPersonal: Boolean, selectedDay: Int? = null): TimeTable =
        withContext(ScheduleReadBatch()) {
            load(choice, personal = knownPersonal || choice.key in accountScheduleKeys, selectedDay = selectedDay)
        }

    suspend fun loadMissingSemester(
        choice: Choice,
        cached: TimeTable?,
        preferredDay: Int? = null,
        onFirstTable: suspend (TimeTable) -> Unit = {}
    ): SemesterDownload = withContext(ScheduleReadBatch()) {
        val account = session ?: throw EiosSessionUnavailable()
        if (browser) return@withContext SemesterDownload(emptyList(), false)
        val calendar = universityCalendar()
        val matching = (listOfNotNull(cached) + cached?.previousPeriods.orEmpty()).firstOrNull {
            it.snapshot.periodKey == calendar.periodKey
        }
        val personal = cached?.snapshot?.personal == true || choice.key in accountScheduleKeys
        if (choice.kind != ScheduleKind.GROUP) {
            if (matching != null) return@withContext SemesterDownload(emptyList(), true)
            val table = load(choice, personal = personal, calendar = calendar)
            if (!isSameProfile(account)) throw EiosSessionUnavailable()
            onFirstTable(table)
            return@withContext SemesterDownload(listOf(table), true)
        }

        val preferredWeek = preferredDay?.let { day ->
            calendar.week?.plus((mondayOf(day) - mondayOf(calendar.day)) / 7)
        }
        val order = (listOfNotNull(preferredWeek, calendar.week) + calendar.weekIds.keys.sorted()).distinct()
        val missing = order.filter { number ->
            val id = calendar.weekIds[number] ?: return@filter false
            matching?.snapshot?.sourceWeekId != id && matching?.weekTables?.get(number)?.snapshot?.sourceWeekId != id
        }
        val tables = mutableListOf<TimeTable>()
        for (number in missing) {
            if (!isSameProfile(account) || calendar.day != kemerovoDay(clock.epochMillis())) break
            val table = try {
                scheduleOrNull {
                    load(choice, personal = personal, calendar = calendar, semesterWeekId = calendar.weekIds.getValue(number))
                }
            } catch (error: EiosHttpFailure) {
                if (error.status != 404) throw error
                null
            }
            if (!isSameProfile(account)) throw EiosSessionUnavailable()
            if (table != null) {
                if (tables.isEmpty()) onFirstTable(table)
                tables += table
            }
        }
        SemesterDownload(tables, tables.size == missing.size)
    }

    suspend fun loadScheduleDirectory(
        catalog: Catalog,
        onFirstGroups: suspend () -> Unit = {},
        force: Boolean = false,
        online: () -> Boolean = { true }
    ): Boolean {
        val epoch = requestEpoch
        val lock = directoryLocks[catalog] ?: return false
        return lock.withLock {
            val savedAt = if (local == null) memoryUpdatedAt[catalog] else local.directoryUpdatedAt(catalog)
            val incomplete = catalog == Catalog.GROUPS && pendingGroups.isNotEmpty()
            if (!force && !incomplete && freshness.directory(savedAt, clock.epochMillis())) {
                if (BuildConfig.DEBUG) {
                    runCatching {
                        val count = catalog.kind?.let { kind ->
                            local?.scheduleDirectory(kind)?.size ?: directoryCache[kind]?.size ?: 0
                        } ?: 0
                        android.util.Log.d(
                            "KemsuCheck",
                            "CATALOG_CACHED $catalog count=$count"
                        )
                    }
                }
                return@withLock false
            }
            suspend fun checkOwner() {
                currentCoroutineContext().ensureActive()
                if (epoch !== requestEpoch || session == null) throw EiosSessionUnavailable()
            }
            suspend fun checkRequest() {
                checkOwner()
                if (!online()) throw EiosAuthFailure(EiosAuthProblem.OFFLINE)
                if (authorization.value.phase.waitsForUser) throw EiosRecoveryCodeRequired()
                directoryPause()?.let { throw it }
            }
            checkRequest()
            val entries = when (catalog) {
                Catalog.TEACHERS -> catalog(Catalog.TEACHERS).map { ScheduleDirectoryEntry(it) }
                Catalog.GROUPS -> loadGroups(::checkRequest, onFirstGroups)
                else -> return@withLock false
            }
            checkOwner()
            val completedAt = clock.epochMillis()
            if (local != null) {
                local.completeDirectory(catalog, entries.mapTo(mutableSetOf()) { it.choice.id }, completedAt)
            } else {
                directoryCache[requireNotNull(catalog.kind)] = entries
                memoryUpdatedAt[catalog] = completedAt
            }
            if (catalog == Catalog.GROUPS) pendingGroups.clear()

            if (BuildConfig.DEBUG) {
                runCatching {
                    val count = catalog.kind?.let { kind ->
                        local?.scheduleDirectory(kind)?.size ?: directoryCache[kind]?.size ?: 0
                    } ?: 0
                    android.util.Log.d(
                        "KemsuCheck",
                        "CATALOG_COMPLETE $catalog count=$count"
                    )
                }
            }
            true
        }
    }

    // A deadline may interrupt a batch after a sibling has already committed its rows.
    fun partialGroups(): List<ScheduleDirectoryEntry> = pendingGroups.values.flatMap { it.entries }

    private suspend fun loadGroups(
        checkRequest: suspend () -> Unit,
        onFirstGroups: suspend () -> Unit
    ): List<ScheduleDirectoryEntry> {
        val faculties = catalog(Catalog.FACULTIES).distinctBy(Choice::id)
        val now = clock.epochMillis()
        val missing = faculties.filterNot { freshness.directory(pendingGroups[it.id]?.savedAt, now) }
        var failure: EiosError? = null
        var published = false
        // Avoid queuing a third faculty behind a request that may deny access.
        for (batch in missing.chunked(minOf(3, policy.maxConcurrentRequests))) {
            checkRequest()
            val errors = coroutineScope {
                batch.map { faculty ->
                    async {
                        checkRequest()
                        val groups = try {
                            catalog(Catalog.GROUPS, faculty.id)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            if (!error.isLocalDirectoryFailure()) throw error
                            return@async error
                        }
                        currentCoroutineContext().ensureActive()
                        val rows = groups.map { ScheduleDirectoryEntry(it, faculty = faculty.name) }
                        pendingGroups[faculty.id] = FacultyPart(rows, clock.epochMillis())
                        if (local == null) synchronized(directoryCache) {
                            val old = directoryCache[ScheduleKind.GROUP].orEmpty()
                            directoryCache[ScheduleKind.GROUP] = (rows + old).distinctBy { it.choice.id }
                        }
                        null
                    }
                }.awaitAll()
            }
            for (error in errors.filterNotNull()) {
                if (failure == null) {
                    failure = EiosError("Не удалось загрузить группы всех институтов.")
                    failure.initCause(error)
                } else failure.addSuppressed(error)
            }
            if (!published && batch.any { pendingGroups[it.id]?.entries?.isNotEmpty() == true }) {
                published = true
                onFirstGroups()
            }
        }
        if (failure != null) throw failure
        return faculties.flatMap { faculty ->
            pendingGroups.getValue(faculty.id).entries.map { it.copy(faculty = faculty.name) }
        }.distinctBy { it.choice.id }.sortedBy { it.choice.name }
    }

    private fun Exception.isLocalDirectoryFailure(): Boolean {
        if (this is NetworkPaused || this is EiosRefreshFailure || directoryPause() != null) return false
        if (this is SerializationException) return true
        if (this is EiosInvalidResponse && http == null) return true
        if (this !is EiosError || this is EiosConnectionSecurityFailure) return false
        if (this is EiosSessionUnavailable && this !is EiosTransientFailure) return false
        val status = http?.status ?: return NetworkFailure.classify(this).kind == NetworkFailureKind.TIMEOUT
        return status in 200..299 || status in setOf(400, 404, 408, 422) || status in 500..599
    }

    private suspend fun <T> scheduleOrNull(action: suspend () -> T): T? = action()

    private suspend fun read(method: String, query: Map<String, Int> = emptyMap()): JsonObject {
        val batch = currentCoroutineContext()[ScheduleReadBatch]
        val isCalendar = method == "currentDayInfo" || method == "weekList"
        if (isCalendar) batch?.calendar?.get(method)?.let { return it }
        val result = requestOnce(method, query, batch?.startedAt).body
        if (isCalendar) batch?.calendar?.put(method, result)
        return result
    }

    private suspend fun requestOnce(method: String, query: Map<String, Int>, startedAt: Long?): ScheduleResponse {
        // Never try mobile directory or week endpoints as a fallback for a browser session.
        if (browser) {
            val supported = when (method) {
                "shedule" -> query.isEmpty()
                "groupSchedule" -> query.keys == setOf("groupId") &&
                    (query["groupId"] ?: 0) > 0
                "prepScheduleById" -> query.keys == setOf("prepId") &&
                    (query["prepId"] ?: 0) > 0
                "facultyList", "teacherList2" -> query.isEmpty()
                "currentDayInfo" -> query.isEmpty()
                "groupList" -> query.keys == setOf("facultyId") &&
                    (query["facultyId"] ?: 0) > 0
                else -> false
            }
            if (!supported) throw unconfirmedSchedule()
        }
        val epoch = requestEpoch
        val key = RequestKey(epoch, method, query)
        while (true) {
            if (epoch !== requestEpoch) throw EiosSessionUnavailable()
            val response = CompletableDeferred<ScheduleResponse>()
            val active = requests.putIfAbsent(key, response)
            if (active != null) {
                try {
                    return active.await()
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            try {
                var result = startedAt?.let { start ->
                    synchronized(recentResponses) {
                        recentResponses[key]?.takeIf { it.at - start >= 0 }?.response
                    }
                }
                if (result == null) {
                    if (epoch !== requestEpoch) throw EiosSessionUnavailable()
                    result = ScheduleResponse(
                        auth.read("/api/schedule/integration/$method", query), clock.epochMillis()
                    )
                    val completed = checkNotNull(result)
                    if (method in sharedScheduleMethods) synchronized(recentResponses) {
                        if (requestEpoch === epoch) {
                            recentResponses.remove(key)
                            recentResponses[key] = RecentResponse(System.nanoTime(), completed)
                            if (recentResponses.size > 24) recentResponses.remove(recentResponses.keys.first())
                        }
                    }
                }
                response.complete(checkNotNull(result))
                return checkNotNull(result)
            } catch (error: Throwable) {
                requests.remove(key, response)
                response.completeExceptionally(error)
                throw error
            } finally {
                requests.remove(key, response)
            }
        }
    }

    private companion object {
        val sharedScheduleMethods = setOf(
            "shedule", "groupSchedule", "prepScheduleById", "teacherList2", "currentDayInfo", "weekList", "getGroupSheduleTable", "prepSheduleTable", "auditorSchedule",
            "facultyList", "groupList", "teacherList", "scheduleAuditorList"
        )
    }

    suspend fun catalog(catalog: Catalog, faculty: Int? = null): List<Choice> = withContext(Dispatchers.IO) {
        val requestAccount = session
        val query = if (faculty == null) emptyMap() else mapOf("facultyId" to faculty)
        val method = if (browser && catalog == Catalog.TEACHERS)
            "teacherList2" else catalog.method
        val items = read(method, query).objects(catalog.list)

        if (BuildConfig.DEBUG && browser) {
            runCatching {
                android.util.Log.d(
                    "KemsuCheck",
                    "CATALOG $method count=${items.size}"
                )
            }
        }
        val entries = items.map { item ->
            val label = item.requiredText(catalog.label)
            val building = if (catalog == Catalog.ROOMS) item.text("auditoryBuild") else null
            val name = if (building.isNullOrBlank()) label else "$label · $building"
            CatalogEntry(Choice(item.number(catalog.id), name, catalog.kind), item.text("specName"), item.text("learnForm"))
        }
        if (catalog == Catalog.OWN) {
            if (requestAccount == null || !isSameProfile(requestAccount)) throw EiosSessionUnavailable()
            val updatedGroups = items.map { item ->
                OwnGroup(item.number("groupId"), item.requiredText("groupName"), item.numberOrNull("facultyId"),
                    item.text("facultyName"), item.numberOrNull("studyYear"), item.numberOrNull("semesterId"))
            }
            ProfileDiagnostics.logStudyYears(updatedGroups)
            if (updatedGroups.any { updated ->
                updated.semesterId != null && ownGroups.any {
                    it.id == updated.id && it.semesterId != null && it.semesterId != updated.semesterId
                }
            }) semesterCalendar = null
            ownGroups = updatedGroups
            local?.saveOwnGroups(requestAccount.login, ownGroups)
            if (!isSameProfile(requestAccount)) throw EiosSessionUnavailable()
        } else {
            local?.saveUniversityCatalog(catalog, faculty, entries)
        }
        entries.map(CatalogEntry::choice).sortedBy(Choice::name)
    }

    suspend fun universityCalendar(): ScheduleCalendarData {
        val calendar = semesterCalendar?.takeIf {
            it.day == kemerovoDay(clock.epochMillis()) && it.currentWeekId != null
        } ?: readCalendar(needsWeeks = true, allowDayFallback = false)
        if (calendar.currentWeekId == null) throw EiosError("ЭИОС не подтвердила текущую учебную неделю.")
        return calendar
    }

    private suspend fun readCalendar(needsWeeks: Boolean, allowDayFallback: Boolean): ScheduleCalendarData {
        val referenceDay = kemerovoDay(clock.epochMillis())
        val cachedSemester = semesterCalendar?.takeIf {
            it.day == referenceDay && it.currentWeekId != null
        }
        if (local != null && cachedSemester != null) return cachedSemester

        val confirmedToday = if (local != null) {
            local.observedAcademicWeeks()[referenceDay]?.takeIf {
                (it.number ?: 0) > 0 && it.parity != null
            }
        } else null
        var weekNumber: Int? = confirmedToday?.number
        var parity: Week? = confirmedToday?.parity
        if (confirmedToday == null) {
            val response = try {
                read("currentDayInfo")
            } catch (error: EiosRefreshFailure) {
                throw error
            } catch (error: EiosTransientFailure) {
                if (!allowDayFallback) throw error
                null
            } catch (error: EiosSessionUnavailable) {
                throw error
            } catch (error: EiosConnectionSecurityFailure) {
                throw error
            } catch (error: EiosError) {
                if (!allowDayFallback) throw error
                null
            }
            val today = response?.optionalObject("currentDay")
            parity = when (today?.strictOptionalText("weekType")?.trim()?.lowercase()?.replace('ё', 'е')) {
                "нечетная" -> Week.ODD
                "четная" -> Week.EVEN
                else -> null
            }
            weekNumber = (today?.get("weekNum") as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
            if (response != null && referenceDay == kemerovoDay(clock.epochMillis())) {
                local?.saveObservedAcademicWeek(ObservedAcademicWeek(referenceDay, weekNumber, parity))
            }
        }
        val cached = semesterCalendar?.takeIf { it.day == referenceDay && it.week == weekNumber && it.currentWeekId != null }
        if (cached != null && local != null) return cached.copy(parity = parity ?: cached.parity)
        if (!needsWeeks) return ScheduleCalendarData(
            referenceDay, weekNumber, parity, cached?.weekIds.orEmpty(), cached?.firstWeekId, cached?.period
        )
        val weeks = read("weekList").objects("result")
        val weekIds = buildMap {
            for (row in weeks) {
                val number = (row["Num"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: continue
                if (number !in this) put(number, row.number("Id"))
            }
        }
        val calendar = ScheduleCalendarData(referenceDay, weekNumber, parity, weekIds, weeks.firstOrNull()?.number("Id"))
        val observed = weekNumber?.let { academicPeriod(calendar.periodKey, referenceDay, it, weekIds.keys) }
        val saved = observed?.let { local?.observeAcademicPeriod(it) ?: it }
        return calendar.copy(period = saved?.takeIf { it.key == calendar.periodKey }).also { semesterCalendar = it }
    }

    private fun unconfirmedSchedule() = UnconfirmedSchedule()

    private suspend fun browserCalendarWeek(today: Int, account: Session): ObservedAcademicWeek? {
        val observations = local?.observedAcademicWeeks().orEmpty()
        val storedConfirmed = local?.let {
            observations[today]?.takeIf { observation ->
                (observation.number ?: 0) > 0 && observation.parity != null
            }
        }
        val parsed = if (storedConfirmed != null) null else try {
            parseCurrentDayInfo(read("currentDayInfo"))
        } catch (error: EiosRefreshFailure) {
            throw error
        } catch (error: EiosTransientFailure) {
            null
        } catch (error: EiosSessionUnavailable) {
            throw error
        } catch (error: EiosConnectionSecurityFailure) {
            throw error
        } catch (error: EiosError) {
            null
        }
        val confirmed = storedConfirmed ?: parsed?.takeIf { (it.number ?: 0) > 0 && it.parity != null }
        if (!isSameProfile(account)) throw EiosSessionUnavailable()
        val period = local?.activeAcademicPeriod()
        val anchor = confirmed ?: confirmedWeekForPanel(
            mondayOf(today), today, period,
            observations.filterValues { (it.number ?: 0) > 0 && it.parity != null }
        )
        val week = academicWeekForDay(today, anchor, period)
        if (storedConfirmed == null && confirmed != null) {
            local?.saveObservedAcademicWeek(confirmed)
            if (week != null && week.day != confirmed.day) local?.saveObservedAcademicWeek(week)
        }
        return week
    }

    private suspend fun browserSchedule(
        account: Session,
        expected: Choice? = null,
        personal: Boolean = true
    ): TimeTable {
        val today = kemerovoDay(clock.epochMillis())
        val startedAt = currentCoroutineContext()[ScheduleReadBatch]?.startedAt
        val response = if (personal) {
            requestOnce("shedule", emptyMap(), startedAt)
        } else {
            val choice = expected ?: throw unconfirmedSchedule()
            if (choice.id <= 0) throw unconfirmedSchedule()
            when (choice.kind) {
                ScheduleKind.GROUP ->
                    requestOnce("groupSchedule", mapOf("groupId" to choice.id), startedAt)
                ScheduleKind.TEACHER ->
                    requestOnce("prepScheduleById", mapOf("prepId" to choice.id), startedAt)
                else -> throw unconfirmedSchedule()
            }
        }
        val name = if (personal) {
            response.body.requiredText("groupName").trim()
        } else {
            checkNotNull(expected).name.trim()
        }
        if (expected != null && expected.name.trim() != name) throw unconfirmedSchedule()
        val group = local?.readOwnGroups(account.login)?.singleOrNull { it.name.trim() == name }
        // The envelope provides a name only. Negative keys stay in the account cache, never in URLs.
        val id = group?.id ?: expected?.id ?: (name.hashCode() or Int.MIN_VALUE)
        val week = browserCalendarWeek(today, account)
        if (!isSameProfile(account) || today != kemerovoDay(clock.epochMillis())) throw EiosSessionUnavailable()
        if ("table" !in response.body) throw EiosInvalidResponse()
        val normalizedBody = JsonObject(
            response.body + ("groupName" to kotlinx.serialization.json.JsonPrimitive(name))
        )
        val target = if (personal) Choice(id, name, ScheduleKind.GROUP)
            else checkNotNull(expected)

        val table = try {
            TimeTable(target, normalizedBody, week?.parity,
                personal = personal, referenceDay = today,
                referenceWeek = week?.number, receivedAt = response.receivedAt)
        } catch (error: Exception) {
            if (BuildConfig.DEBUG) {
                runCatching {
                    android.util.Log.d(
                        "KemsuCheck",
                        "SCHEDULE_PARSE_ERROR kind=${target.kind} " +
                            "error=${error.javaClass.simpleName}"
                    )
                }
            }
            throw error
        }

        if (BuildConfig.DEBUG) {
            runCatching {
                android.util.Log.d(
                    "KemsuCheck",
                    "SCHEDULE_PARSED kind=${target.kind} " +
                        "personal=$personal days=${table.days.size} " +
                        "lessons=${table.days.sumOf { it.lessons.size }} " +
                        "weekKnown=${week != null}"
                )
            }
        }
        return TimeTable(table.snapshot.copy(semesterId = group?.semesterId, firstDay = mondayOf(today), lastDay = mondayOf(today) + 6,
            storedPeriodKey = "browser:${mondayOf(today)}"), table.days)
    }

    suspend fun load(
        choice: Choice,
        allowWeekFallback: Boolean = true,
        personal: Boolean = false,
        calendar: ScheduleCalendarData? = null,
        semesterWeekId: Int? = null,
        selectedDay: Int? = null
    ): TimeTable {
        if (browser) {
            if (choice.kind !in setOf(ScheduleKind.GROUP, ScheduleKind.TEACHER) ||
                (personal && choice.kind != ScheduleKind.GROUP) ||
                semesterWeekId != null) throw unconfirmedSchedule()
            return browserSchedule(session ?: throw EiosSessionUnavailable(), choice, personal)
        }
        val kind = checkNotNull(choice.kind)
        val dates = calendar ?: readCalendar(
            needsWeeks = kind == ScheduleKind.GROUP || local != null,
            allowDayFallback = allowWeekFallback || kind != ScheduleKind.GROUP
        )
        if (local != null && dates.currentWeekId == null) {
            throw EiosError("ЭИОС не подтвердила текущий учебный период.")
        }
        val requestedWeekId = selectedDay?.takeIf { kind == ScheduleKind.GROUP }?.let { day ->
            val weekNumber = dates.week?.plus((mondayOf(day) - mondayOf(dates.day)) / 7)
            val period = dates.period
            if (period != null && day !in period.firstDay..period.lastDay)
                throw EiosError("ЭИОС не вернула данные для выбранной недели.")
            weekNumber?.let(dates.weekIds::get)
                ?: throw EiosError("ЭИОС не вернула данные для выбранной недели.")
        }
        val sourceWeekId = if (kind == ScheduleKind.GROUP) {
            requestedWeekId ?: semesterWeekId ?: dates.currentWeekId
                ?: dates.firstWeekId.takeIf { allowWeekFallback || dates.week == null }
                ?: throw EiosError("ЭИОС не вернула текущую учебную неделю.")
        } else null
        val (method, query) = when (kind) {
            ScheduleKind.GROUP -> "getGroupSheduleTable" to mapOf(
                "groupId" to choice.id, "semesterWeekId" to checkNotNull(sourceWeekId)
            )
            ScheduleKind.TEACHER -> "prepSheduleTable" to mapOf("prepId" to choice.id)
            ScheduleKind.ROOM -> "auditorSchedule" to mapOf("auditoryId" to choice.id)
        }
        val response = requestOnce(method, query, currentCoroutineContext()[ScheduleReadBatch]?.startedAt)
        val table = TimeTable(
            choice, response.body, dates.parity, personal = personal, referenceDay = dates.day,
            referenceWeek = dates.week, semesterWeeks = dates.weekIds.keys.toList(), weekIds = dates.weekIds,
            sourceWeekId = sourceWeekId, receivedAt = response.receivedAt
        )
        val semesterId = if (personal && choice.kind == ScheduleKind.GROUP)
            ownGroups.firstOrNull { it.id == choice.id }?.semesterId else null
        return TimeTable(table.snapshot.copy(
            semesterId = semesterId, firstDay = dates.period?.firstDay, lastDay = dates.period?.lastDay
        ), table.days)
    }
}
