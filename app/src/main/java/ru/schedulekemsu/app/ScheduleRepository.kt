package ru.schedulekemsu.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.IOException
import java.net.ProtocolException
import java.security.cert.CertificateException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal enum class Catalog(val method: String, val list: String, val id: String, val label: String, val kind: ScheduleKind?) {
    OWN("currentGroupList", "currentGroupList", "groupId", "groupName", ScheduleKind.GROUP),
    FACULTIES("facultyList", "result", "Id", "Faculty", null),
    GROUPS("groupList", "result", "Id", "GroupName", ScheduleKind.GROUP),
    TEACHERS("teacherList", "teacherList", "prepId", "fio", ScheduleKind.TEACHER),
    ROOMS("scheduleAuditorList", "auditorList", "auditoryId", "auditoryName", ScheduleKind.ROOM)
}

@Serializable
internal data class OwnGroup(
    val id: Int,
    val name: String,
    val instituteId: Int?,
    val instituteName: String?,
    val studyYear: Int?,
    val semesterId: Int?
)

internal data class CatalogEntry(
    val choice: Choice,
    val programName: String?,
    val studyForm: String?,
    val course: Int? = null,
    val programId: Int? = null,
    val department: UniversityDepartment? = null
)

internal data class UniversityDepartment(val id: Int?, val name: String, val instituteId: Int?)

internal data class SemesterDownload(val tables: List<TimeTable>, val complete: Boolean)

internal data class ScheduleCalendarData(
    val day: Int,
    val week: Int?,
    val parity: Week?,
    val weekIds: Map<Int, Int>,
    val firstWeekId: Int?,
    val period: AcademicPeriod? = null
) {
    val currentWeekId get() = week?.let(weekIds::get)
    val periodKey get() = "weeks:${weekIds.values.sorted().joinToString(",")}"
}

internal fun List<Choice>.findTeacher(name: String) =
    singleOrNull { it.name.matchesTeacher(name) }

private val nameWhitespace = Regex("\\s+")

internal fun String.matchesTeacher(name: String) =
    trim().replace(nameWhitespace, " ").equals(name.trim().replace(nameWhitespace, " "), ignoreCase = true)

private class ScheduleReadBatch : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ScheduleReadBatch>
    val startedAt = System.nanoTime()
    val calendar = mutableMapOf<String, JsonObject>()
}

internal class ScheduleRepository(
    private val api: EiosApi,
    private val local: LocalData? = null,
    saveSession: suspend (Session) -> Unit = {}
) {
    private val auth = EiosSessionManager(api, saveSession = saveSession)
    val authorization = auth.authorization
    @Volatile private var semesterCalendar: ScheduleCalendarData? = null
    @Volatile private var requestEpoch = Any()
    @Volatile private var accountScheduleKeys = emptySet<Pair<ScheduleKind, Int>>()
    private var ownGroups: List<OwnGroup> = emptyList()
    private val directoryLocks = mapOf(Catalog.GROUPS to Mutex(), Catalog.TEACHERS to Mutex())
    private data class RequestKey(val epoch: Any, val method: String, val query: Map<String, Int>)
    private data class ScheduleResponse(val body: JsonObject, val receivedAt: Long)
    private data class RecentResponse(val at: Long, val response: ScheduleResponse)
    private val requests = ConcurrentHashMap<RequestKey, CompletableDeferred<ScheduleResponse>>()
    private val recentResponses = linkedMapOf<RequestKey, RecentResponse>()

    var session: Session?
        get() = auth.session
        set(value) {
            if (auth.session?.let { Triple(it.login, it.role, it.teacherName) } !=
                value?.let { Triple(it.login, it.role, it.teacherName) }
            ) {
                ownGroups = emptyList()
                resetRequestScope()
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

    suspend fun logout(clearAccount: suspend () -> Unit) {
        auth.logout(clearAccount)
        ownGroups = emptyList()
        resetRequestScope()
    }

    private fun resetRequestScope() {
        accountScheduleKeys = emptySet()
        synchronized(recentResponses) {
            requestEpoch = Any()
            recentResponses.clear()
        }
    }

    suspend fun profile(
        previous: UserProfile?,
        refreshOwnGroups: Boolean,
        onPartFinished: (ProfileRequest) -> Unit,
        onPart: suspend (UserProfile) -> Unit
    ): UserProfile = withContext(ProfileDiagnostics) {
        val account = session ?: throw EiosSessionUnavailable()
        var result = previous?.takeIf { it.role == account.role } ?: UserProfile(role = account.role)
        suspend fun publish(updated: UserProfile) {
            currentCoroutineContext().ensureActive()
            if (session?.login != account.login) throw EiosSessionUnavailable()
            result = updated
            onPart(result)
        }
        var incomplete = false
        suspend fun part(request: ProfileRequest, action: suspend () -> Unit) {
            currentCoroutineContext().ensureActive()
            if (session?.login != account.login) throw EiosSessionUnavailable()
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                ProfileDiagnostics.log(request.label, "part_error=${ProfileDiagnostics.failure(error)}")
                when (error) {
                    is EiosAuthFailure -> {
                        // SERVICE_UNAVAILABLE can mean either a failed resource or failed session recovery.
                        if (error.problem != EiosAuthProblem.SERVICE_UNAVAILABLE ||
                            authorization.value.phase != EiosAuthPhase.READY || session?.login != account.login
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
        part(ProfileRequest.IDENTITY) {
            val identity = auth.read(ProfileRequest.IDENTITY.path, emptyMap())
            val name = listOf("lastName", "firstName", "middleName")
                .mapNotNull { identity.text(it)?.trim()?.takeIf(String::isNotEmpty) }.joinToString(" ")
            ProfileDiagnostics.log("identity", "name_present=${name.isNotEmpty()} role_field_present=${identity.containsKey("userType")}")
            if (name.isEmpty()) incomplete = true
            publish(result.copy(role = session?.role, name = name.ifEmpty { result.name.orEmpty() }.ifBlank { null }))
        }
        when (result.role) {
            AccountType.STUDENT -> part(ProfileRequest.OWN_GROUPS) {
                if (refreshOwnGroups) {
                    catalog(Catalog.OWN)
                } else {
                    val groups = ownGroups.ifEmpty { local?.readOwnGroups(account.login).orEmpty() }
                    if (groups.isEmpty()) catalog(Catalog.OWN)
                    else ProfileDiagnostics.logStudyYears(groups)
                }
            }
            AccountType.TEACHER -> part(ProfileRequest.EMPLOYEE_INFO) {
                val response = auth.read(ProfileRequest.EMPLOYEE_INFO.path, emptyMap())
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
            val info = auth.read(ProfileRequest.USER_INFO.path, emptyMap())
            val userInfo = info["userInfo"] as? JsonObject
            val photoField = userInfo?.get("PHOTO_URL")
            val rawUrl = userInfo?.text("PHOTO_URL")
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
                val bytes = api.photo(url, current?.access ?: throw EiosSessionUnavailable(),
                    sameOriginOnly = result.role != AccountType.TEACHER)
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
            throw EiosError("Не удалось полностью обновить профиль.")
        }
        result
    }

    fun discardCachedData() {
        semesterCalendar = null
        ownGroups = emptyList()
        resetRequestScope()
    }

    suspend fun restoreSession() = auth.restoreSession()

    suspend fun refreshSchedules(
        selected: Choice?,
        onUnavailable: (Choice) -> Unit = {},
        onTable: suspend (TimeTable) -> Unit = {}
    ): List<TimeTable> = withContext(ScheduleReadBatch()) {
        restoreSession()
        val previous = session ?: return@withContext emptyList()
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
                if (!isSameProfile(account)) break
                val table = try {
                    scheduleOrNull {
                        load(choice, allowWeekFallback = false, personal = choice.key in accountScheduleKeys)
                    }
                } catch (_: EiosTransientFailure) {
                    null
                }
                if (!isSameProfile(account)) break
                if (table != null) {
                    onTable(table)
                    add(table)
                } else onUnavailable(choice)
            }
        }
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
        beforeRequest: suspend () -> Unit = {},
        onFirstTable: suspend (TimeTable) -> Unit = {}
    ): SemesterDownload = withContext(ScheduleReadBatch()) {
        beforeRequest()
        val account = session ?: throw EiosSessionUnavailable()
        val calendar = universityCalendar()
        val matching = (listOfNotNull(cached) + cached?.previousPeriods.orEmpty()).firstOrNull {
            it.snapshot.periodKey == calendar.periodKey
        }
        val personal = cached?.snapshot?.personal == true || choice.key in accountScheduleKeys
        if (choice.kind != ScheduleKind.GROUP) {
            if (matching != null) return@withContext SemesterDownload(emptyList(), true)
            beforeRequest()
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
            beforeRequest()
            if (!isSameProfile(account) || calendar.day != kemerovoDay()) break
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

    suspend fun loadScheduleDirectory(catalog: Catalog, onFirstGroups: suspend () -> Unit = {}): Boolean {
        val lock = directoryLocks[catalog] ?: return false
        return lock.withLock {
            val savedAt = local?.directoryUpdatedAt(catalog)
            if (savedAt != null && System.currentTimeMillis() - savedAt in 0 until DIRECTORY_MAX_AGE)
                return@withLock false
            when (catalog) {
                Catalog.TEACHERS -> catalog(Catalog.TEACHERS)
                Catalog.GROUPS -> {
                    val faculties = catalog(Catalog.FACULTIES).distinctBy(Choice::id)
                    var published = false
                    var complete = true
                    for (batch in faculties.chunked(3)) {
                        val groups = coroutineScope {
                            batch.map { faculty ->
                                async { scheduleOrNull { catalog(Catalog.GROUPS, faculty.id) } }
                            }.awaitAll()
                        }
                        if (groups.any { it == null }) complete = false
                        if (!published && groups.any { !it.isNullOrEmpty() }) {
                            published = true
                            onFirstGroups()
                        }
                    }
                    if (!complete) throw EiosError("Не удалось загрузить группы всех институтов.")
                }
                else -> return@withLock false
            }
            local?.markDirectoryUpdated(catalog, System.currentTimeMillis())
            true
        }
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
                    for (attempt in 0..MAX_TRANSIENT_RETRIES) {
                        if (epoch !== requestEpoch) throw EiosSessionUnavailable()
                        try {
                            result = ScheduleResponse(
                                auth.read("/api/schedule/integration/$method", query), System.currentTimeMillis()
                            )
                            break
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: EiosInvalidResponse) {
                            if (attempt == MAX_TRANSIENT_RETRIES) throw error
                            delay(TRANSIENT_RETRY_DELAYS_MS[attempt])
                        } catch (error: EiosTransientFailure) {
                            if (attempt == MAX_TRANSIENT_RETRIES) throw error
                            delay(retryDelayMillis(attempt, error.retryAfter))
                        } catch (error: EiosAuthFailure) {
                            if (error.problem != EiosAuthProblem.SERVICE_UNAVAILABLE || attempt == MAX_TRANSIENT_RETRIES) throw error
                            delay(TRANSIENT_RETRY_DELAYS_MS[attempt])
                        } catch (error: EiosError) {
                            throw error
                        } catch (error: Exception) {
                            if (attempt == MAX_TRANSIENT_RETRIES || !error.isTransientTransportFailure()) throw error
                            delay(TRANSIENT_RETRY_DELAYS_MS[attempt])
                        }
                    }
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
        const val DIRECTORY_MAX_AGE = 24 * 60 * 60 * 1000L
        const val MAX_TRANSIENT_RETRIES = 2
        const val MAX_RETRY_AFTER_MS = 10_000L
        val TRANSIENT_RETRY_DELAYS_MS = longArrayOf(350, 900)

        fun Throwable.isTransientTransportFailure(): Boolean {
            if (this is CancellationException || this is EiosConnectionSecurityFailure || this is EiosInvalidResponse) return false
            val causes = generateSequence(this) { it.cause }.toList()
            if (causes.any {
                    it is CancellationException || it is SSLException || it is CertificateException ||
                        it is ProtocolException || it is EiosConnectionSecurityFailure
                }
            ) return false
            return causes.any { it is IOException }
        }

        fun retryDelayMillis(attempt: Int, retryAfter: String?): Long {
            val fallback = TRANSIENT_RETRY_DELAYS_MS[attempt]
            val value = retryAfter?.trim()?.takeIf(String::isNotEmpty) ?: return fallback
            value.toLongOrNull()?.let { seconds ->
                if (seconds < 0) return fallback
                val wait = if (seconds > MAX_RETRY_AFTER_MS / 1_000L) MAX_RETRY_AFTER_MS + 1 else seconds * 1_000L
                return boundedRetryAfter(wait)
            }
            val parsed = runCatching { 
                val formatter = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                    isLenient = false
                    timeZone = TimeZone.getTimeZone("GMT")
                }
                formatter.parse(value)?.time
            }.getOrNull() ?: return fallback
            return boundedRetryAfter(parsed - System.currentTimeMillis())
        }

        fun boundedRetryAfter(waitMillis: Long): Long =
            if (waitMillis > MAX_RETRY_AFTER_MS) throw EiosError("ЭИОС запросила слишком долгую паузу перед повтором. Попробуйте позже.")
            else waitMillis.coerceAtLeast(0L)

        val sharedScheduleMethods = setOf(
            "currentDayInfo", "weekList", "getGroupSheduleTable", "prepSheduleTable", "auditorSchedule",
            "facultyList", "groupList", "teacherList", "scheduleAuditorList"
        )
    }

    suspend fun catalog(catalog: Catalog, faculty: Int? = null): List<Choice> = withContext(Dispatchers.IO) {
        val query = if (faculty == null) emptyMap() else mapOf("facultyId" to faculty)
        val items = read(catalog.method, query).objects(catalog.list)
        val entries = items.map { item ->
            val label = item.requiredText(catalog.label)
            val building = if (catalog == Catalog.ROOMS) item.text("auditoryBuild") else null
            val name = if (building.isNullOrBlank()) label else "$label · $building"
            CatalogEntry(Choice(item.number(catalog.id), name, catalog.kind), item.text("specName"), item.text("learnForm"))
        }
        if (catalog == Catalog.OWN) {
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
            session?.let { local?.saveOwnGroups(it.login, ownGroups) }
        } else {
            local?.saveUniversityCatalog(catalog, faculty, entries)
        }
        entries.map(CatalogEntry::choice).sortedBy(Choice::name)
    }

    suspend fun universityCalendar(): ScheduleCalendarData {
        val calendar = semesterCalendar?.takeIf { it.day == kemerovoDay() && it.currentWeekId != null }
            ?: readCalendar(needsWeeks = true, allowDayFallback = false)
        if (calendar.currentWeekId == null) throw EiosError("ЭИОС не подтвердила текущую учебную неделю.")
        return calendar
    }

    private suspend fun readCalendar(needsWeeks: Boolean, allowDayFallback: Boolean): ScheduleCalendarData {
        val referenceDay = kemerovoDay()
        val response = try {
            read("currentDayInfo")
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
        val parity = when (today?.strictOptionalText("weekType")?.trim()?.lowercase()?.replace('ё', 'е')) {
            "нечетная" -> Week.ODD
            "четная" -> Week.EVEN
            else -> null
        }
        val weekNumber = (today?.get("weekNum") as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
        if (response != null && referenceDay == kemerovoDay()) {
            local?.saveObservedAcademicWeek(ObservedAcademicWeek(referenceDay, weekNumber, parity))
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

    suspend fun load(
        choice: Choice,
        allowWeekFallback: Boolean = true,
        personal: Boolean = false,
        calendar: ScheduleCalendarData? = null,
        semesterWeekId: Int? = null,
        selectedDay: Int? = null
    ): TimeTable {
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
