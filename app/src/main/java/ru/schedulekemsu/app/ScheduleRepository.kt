package ru.schedulekemsu.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.util.concurrent.ConcurrentHashMap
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
    api: EiosApi,
    private val local: LocalData? = null,
    saveSession: suspend (Session) -> Unit = {}
) {
    private val auth = EiosSessionManager(api, saveSession)
    val authorization = auth.authorization
    @Volatile private var semesterCalendar: ScheduleCalendarData? = null
    @Volatile private var teacherCatalog: Pair<Long, List<CatalogEntry>>? = null
    @Volatile private var requestEpoch = Any()
    @Volatile private var accountScheduleKeys = emptySet<Pair<ScheduleKind, Int>>()
    private var ownGroups: List<OwnGroup> = emptyList()
    private data class RequestKey(val epoch: Any, val method: String, val query: Map<String, Int>)
    private data class ScheduleResponse(val body: JsonObject, val receivedAt: Long)
    private data class RecentResponse(val at: Long, val response: ScheduleResponse)
    private val requests = ConcurrentHashMap<RequestKey, CompletableDeferred<ScheduleResponse>>()
    private val recentResponses = linkedMapOf<RequestKey, RecentResponse>()

    var session: Session?
        get() = auth.session
        set(value) {
            if (auth.session?.login != value?.login) {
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

    suspend fun resendRecoveryCode() = auth.resendRecoveryCode()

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

    suspend fun restoreSession() = auth.restoreSession()

    suspend fun refreshSchedules(
        selected: Choice?,
        favorites: List<Choice> = emptyList(),
        onUnavailable: (Choice) -> Unit = {},
        onTable: suspend (TimeTable) -> Unit = {}
    ): List<TimeTable> = withContext(ScheduleReadBatch()) {
        restoreSession()
        val previous = session ?: return@withContext emptyList()
        val groups = if (previous.role != AccountType.TEACHER) scheduleOrNull { catalog(Catalog.OWN) }.orEmpty()
            else emptyList()
        val current = session ?: return@withContext emptyList()
        // Legacy sessions may have valid tokens but no saved profile or password.
        val account = if (groups.isNotEmpty()) auth.recognizeStudent(current) else current
        val own = scheduleOrNull {
            when (account.role) {
                AccountType.STUDENT -> groups
                AccountType.TEACHER -> account.teacherName?.let { name ->
                    listOfNotNull(catalog(Catalog.TEACHERS).findTeacher(name))
                }.orEmpty()
                null -> emptyList()
            }
        }.orEmpty()
        // A catalog request may have renewed the session and received a different profile.
        val browsed = selected?.takeIf {
            account.role == AccountType.STUDENT && (it.kind == ScheduleKind.GROUP || it.kind == ScheduleKind.TEACHER)
        }
        val ownKeys = own.map(Choice::key).toSet()
        if (ownKeys.isNotEmpty() && isSameProfile(account)) accountScheduleKeys = ownKeys
        buildList {
            for (choice in (own + favorites + listOfNotNull(browsed)).distinctBy(Choice::key)) {
                if (!isSameProfile(account)) break
                val table = scheduleOrNull {
                    load(choice, allowWeekFallback = false, personal = choice.key in accountScheduleKeys)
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

    private suspend fun <T> scheduleOrNull(action: suspend () -> T): T? = try {
        action()
    } catch (error: EiosSessionUnavailable) {
        throw error
    } catch (_: EiosError) {
        null
    } catch (_: SerializationException) {
        null
    }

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
        val wifi = currentCoroutineContext()[UniversityWifi]
        val requestStart = startedAt ?: wifi?.let { System.nanoTime() }
        wifi?.awaitDispatch()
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
                val recent = requestStart?.let { start ->
                    synchronized(recentResponses) {
                        recentResponses[key]?.takeIf { it.at - start >= 0 }?.response
                    }
                }
                val result = recent ?: ScheduleResponse(
                    auth.read("/api/schedule/integration/$method", query), System.currentTimeMillis()
                ).also {
                    if (method in sharedScheduleMethods) synchronized(recentResponses) {
                        if (requestEpoch === epoch) {
                            recentResponses.remove(key)
                            recentResponses[key] = RecentResponse(System.nanoTime(), it)
                            if (recentResponses.size > 24) recentResponses.remove(recentResponses.keys.first())
                        }
                    }
                }
                response.complete(result)
                return result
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
            "currentDayInfo", "weekList", "getGroupSheduleTable", "prepSheduleTable", "auditorSchedule",
            "facultyList", "groupList", "teacherList", "scheduleAuditorList"
        )
    }

    suspend fun catalog(catalog: Catalog, faculty: Int? = null, checkpoint: SyncCheckpoint? = null): List<Choice> {
        val query = if (faculty == null) emptyMap() else mapOf("facultyId" to faculty)
        val cachedTeachers = teacherCatalog?.takeIf {
            catalog == Catalog.TEACHERS && checkpoint != null && it.first >= checkpoint.run.startedAt
        }?.second
        if (cachedTeachers != null) {
            local?.saveUniversityCatalog(catalog, faculty, cachedTeachers, checkpoint)
            return cachedTeachers.map(CatalogEntry::choice).sortedBy(Choice::name)
        }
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
            if (updatedGroups.any { updated ->
                updated.semesterId != null && ownGroups.any {
                    it.id == updated.id && it.semesterId != null && it.semesterId != updated.semesterId
                }
            }) semesterCalendar = null
            ownGroups = updatedGroups
            session?.let { local?.saveOwnGroups(it.login, ownGroups) }
        } else {
            local?.saveUniversityCatalog(catalog, faculty, entries, checkpoint)
            if (catalog == Catalog.TEACHERS) teacherCatalog = System.currentTimeMillis() to entries
        }
        return entries.map(CatalogEntry::choice).sortedBy(Choice::name)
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
        } catch (error: EiosSessionUnavailable) {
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
