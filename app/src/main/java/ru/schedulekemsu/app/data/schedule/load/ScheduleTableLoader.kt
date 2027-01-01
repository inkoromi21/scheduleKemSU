package ru.schedulekemsu.app.data.schedule.load

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosError
import ru.schedulekemsu.app.EiosInvalidResponse
import ru.schedulekemsu.app.EiosSessionUnavailable
import ru.schedulekemsu.app.NetworkClock
import ru.schedulekemsu.app.ObservedAcademicWeek
import ru.schedulekemsu.app.PersonalScheduleAvailability
import ru.schedulekemsu.app.ScheduleCalendarData
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.SystemNetworkClock
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.UnconfirmedSchedule
import ru.schedulekemsu.app.data.calendar.AcademicCalendarRepository
import ru.schedulekemsu.app.data.network.EiosAuthorizedClient
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.network.ScheduleResponse
import ru.schedulekemsu.app.data.study.StudyRepository
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.flag
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.requiredText

/** Signals that EIOS returned a valid non-error response without an active personal schedule. */
internal class PersonalScheduleUnavailable(val availability: PersonalScheduleAvailability) :
  EiosError("Личное расписание недоступно.")

/**
 * Loads one table through the graph's gate. The caller owns batching, retries across weeks
 * and publication. Only account keys and a caller's personal snapshot establish ownership.
 */
internal class ScheduleTableLoader(
  private val authorizedClient: EiosAuthorizedClient,
  private val requestGate: ScheduleRequestGate,
  private val calendarRepository: AcademicCalendarRepository,
  private val studyRepository: StudyRepository,
  private val isPersonal: (Choice) -> Boolean,
  private val clock: NetworkClock = SystemNetworkClock,
  private val diagnosticLog: (String) -> Unit = {},
) {
  suspend fun load(
    choice: Choice,
    allowWeekFallback: Boolean = true,
    knownPersonal: Boolean = false,
    calendar: ScheduleCalendarData? = null,
    semesterWeekId: Int? = null,
    selectedDay: Int? = null,
    account: AccountIdentity = authorizedClient.currentAccount() ?: throw EiosSessionUnavailable(),
  ): TimeTable {
    ensureOwner(account)
    val personal = knownPersonal || isPersonal(choice)
    if (!requestGate.supportsPerWeekDownload) {
      return loadSingleWeekTable(account, choice, personal, semesterWeekId)
    }
    if (choice.id < 0) {
      throw UnconfirmedSchedule()
    }
    val kind = checkNotNull(choice.kind)
    val dates = calendarRepository.readCalendar(
      supplied = calendar,
      kind = kind,
      allowWeekFallback = allowWeekFallback,
    )
    val sourceWeekId = resolveSourceWeekId(
      kind = kind,
      dates = dates,
      selectedDay = selectedDay,
      semesterWeekId = semesterWeekId,
      allowWeekFallback = allowWeekFallback,
    )
    ensureOwner(account)
    val (method, query) = scheduleEndpointFor(kind, choice.id, sourceWeekId)
    val response = requestGate.requestOnce(method, query)
    ensureOwner(account)
    val table = TimeTable(
      choice = choice,
      body = response.body,
      week = dates.parity,
      personal = personal,
      referenceDay = dates.day,
      referenceWeek = dates.week,
      semesterWeeks = dates.weekIds.keys.toList(),
      weekIds = dates.weekIds,
      sourceWeekId = sourceWeekId,
      receivedAt = response.receivedAt,
    )
    val semesterId = if (personal && choice.kind == ScheduleKind.GROUP) {
      studyRepository.currentOwnGroups().firstOrNull { group -> group.id == choice.id }?.semesterId
    } else {
      null
    }
    ensureOwner(account)
    return TimeTable(
      snapshot = table.snapshot.copy(
        semesterId = semesterId,
        firstDay = dates.period?.firstDay,
        lastDay = dates.period?.lastDay,
      ),
      days = table.days,
    )
  }

  private fun ensureOwner(account: AccountIdentity) {
    if (!authorizedClient.isSameScheduleAccount(account)) {
      throw EiosSessionUnavailable()
    }
  }

  /** The personal browser endpoint takes no group identifier, including on first launch. */
  suspend fun loadOwnBrowserTable(account: AccountIdentity): TimeTable {
    if (requestGate.supportsPerWeekDownload || account.role == AccountType.TEACHER) {
      throw UnconfirmedSchedule()
    }
    return loadSingleWeekSchedule(account, expected = null, personal = true)
  }

  private suspend fun loadSingleWeekTable(
    account: AccountIdentity,
    choice: Choice,
    personal: Boolean,
    semesterWeekId: Int?,
  ): TimeTable {
    if (choice.kind !in setOf(ScheduleKind.GROUP, ScheduleKind.TEACHER) ||
      (personal && choice.kind != ScheduleKind.GROUP) ||
      semesterWeekId != null
    ) {
      throw UnconfirmedSchedule()
    }
    return loadSingleWeekSchedule(account, choice, personal)
  }

  private fun resolveSourceWeekId(
    kind: ScheduleKind,
    dates: ScheduleCalendarData,
    selectedDay: Int?,
    semesterWeekId: Int?,
    allowWeekFallback: Boolean,
  ): Int? {
    if (kind != ScheduleKind.GROUP) {
      return null
    }
    val requestedWeekId = selectedDay?.let { day ->
      val weekNumber = dates.week?.plus((mondayOf(day) - mondayOf(dates.day)) / DAYS_IN_WEEK)
      val period = dates.period
      if (period != null && day !in period.firstDay..period.lastDay) {
        throw EiosError("ЭИОС не вернула данные для выбранной недели.")
      }
      weekNumber?.let(dates.weekIds::get)
        ?: throw EiosError("ЭИОС не вернула данные для выбранной недели.")
    }
    return requestedWeekId
      ?: semesterWeekId
      ?: dates.currentWeekId
      ?: dates.firstWeekId.takeIf { allowWeekFallback || dates.week == null }
      ?: throw EiosError("ЭИОС не вернула текущую учебную неделю.")
  }

  private fun scheduleEndpointFor(
    kind: ScheduleKind,
    targetId: Int,
    sourceWeekId: Int?,
  ): Pair<String, Map<String, Int>> = when (kind) {
    ScheduleKind.GROUP -> "getGroupSheduleTable" to mapOf(
      "groupId" to targetId,
      "semesterWeekId" to checkNotNull(sourceWeekId),
    )

    ScheduleKind.TEACHER -> "prepSheduleTable" to mapOf("prepId" to targetId)

    ScheduleKind.ROOM -> "auditorSchedule" to mapOf("auditoryId" to targetId)
  }

  private suspend fun loadSingleWeekSchedule(
    account: AccountIdentity,
    expected: Choice?,
    personal: Boolean,
  ): TimeTable {
    ensureOwner(account)
    val today = kemerovoDay(clock.epochMillis())
    val response = fetchSingleWeekResponse(expected, personal)
    if (personal) {
      detectUnavailablePersonalSchedule(response.body)?.let { availability ->
        throw PersonalScheduleUnavailable(availability)
      }
    }
    val name = if (personal) {
      response.body.requiredText("groupName").trim()
    } else {
      checkNotNull(expected).name.trim()
    }
    if (expected != null && expected.name.trim() != name) {
      throw UnconfirmedSchedule()
    }
    val group = studyRepository.readCachedGroups(account).singleOrNull { own ->
      own.name.trim() == name
    }
    // The browser schedule response provides no server groupId or semesterId.
    // A negative local cache key stays strictly local (never sent in URLs or external routes).
    val targetId = group?.id?.takeIf { id -> id > 0 }
      ?: expected?.id
      ?: (name.hashCode() or Int.MIN_VALUE)
    val week = calendarRepository.singleWeekCalendarAnchor(today, account)
    if (!authorizedClient.isSameAccount(account) || today != kemerovoDay(clock.epochMillis())) {
      throw EiosSessionUnavailable()
    }
    if ("table" !in response.body) {
      throw EiosInvalidResponse()
    }
    val normalizedBody = JsonObject(response.body + ("groupName" to JsonPrimitive(name)))
    val target = if (personal) {
      Choice(targetId, name, ScheduleKind.GROUP)
    } else {
      checkNotNull(expected)
    }
    val table = parseSingleWeekTable(target, normalizedBody, week, personal, today, response)
    val monday = mondayOf(today)
    return TimeTable(
      snapshot = table.snapshot.copy(
        semesterId = group?.semesterId,
        firstDay = monday,
        lastDay = monday + LAST_DAY_OFFSET_IN_WEEK,
        storedPeriodKey = "browser:$monday",
      ),
      days = table.days,
    )
  }

  private suspend fun fetchSingleWeekResponse(
    expected: Choice?,
    personal: Boolean,
  ): ScheduleResponse {
    if (personal) {
      return requestGate.requestOnce("shedule")
    }
    val choice = expected ?: throw UnconfirmedSchedule()
    if (choice.id <= 0) {
      throw UnconfirmedSchedule()
    }
    return when (choice.kind) {
      ScheduleKind.GROUP -> requestGate.requestOnce("groupSchedule", mapOf("groupId" to choice.id))

      ScheduleKind.TEACHER ->
        requestGate.requestOnce("prepScheduleById", mapOf("prepId" to choice.id))

      else -> throw UnconfirmedSchedule()
    }
  }

  private fun parseSingleWeekTable(
    target: Choice,
    normalizedBody: JsonObject,
    week: ObservedAcademicWeek?,
    personal: Boolean,
    today: Int,
    response: ScheduleResponse,
  ): TimeTable {
    val table = try {
      TimeTable(
        choice = target,
        body = normalizedBody,
        week = week?.parity,
        personal = personal,
        referenceDay = today,
        referenceWeek = week?.number,
        receivedAt = response.receivedAt,
      )
    } catch (error: Exception) {
      diagnosticLog(
        "SCHEDULE_PARSE_ERROR kind=${target.kind} error=${error.javaClass.simpleName}",
      )
      throw error
    }
    val lessonCount = table.days.sumOf { day -> day.lessons.size }
    diagnosticLog(
      "SCHEDULE_PARSED kind=${target.kind} personal=$personal " +
        "days=${table.days.size} lessons=$lessonCount weekKnown=${week != null}",
    )
    return table
  }

  private fun detectUnavailablePersonalSchedule(body: JsonObject): PersonalScheduleAvailability? {
    if (body.flag("success") != true) {
      return null
    }
    // Incomplete or malformed payloads (missing keys or non-array table) must fail as
    // TEMPORARILY_UNAVAILABLE rather than being treated as an absence of personal schedule.
    val tableArray = body["table"] as? JsonArray ?: return null
    if ("groupName" !in body) {
      return null
    }
    val rawGroup = body["groupName"]
    val explicitlyEmptyGroup = rawGroup is JsonNull ||
      (rawGroup is JsonPrimitive && rawGroup.isString && rawGroup.content.isBlank())
    if (explicitlyEmptyGroup) {
      return if (tableArray.isEmpty()) {
        PersonalScheduleAvailability.NO_PERSONAL_SCHEDULE
      } else {
        null
      }
    }
    val hasValidGroup = rawGroup is JsonPrimitive &&
      rawGroup.isString &&
      rawGroup.content.isNotBlank()
    if (!hasValidGroup) {
      return null
    }
    val emptyMatrix = tableArray.isEmpty() ||
      (body["weekDayList"] as? JsonArray)?.isEmpty() == true ||
      (body["coupleList"] as? JsonArray)?.isEmpty() == true
    return if (emptyMatrix) {
      PersonalScheduleAvailability.EMPTY_SCHEDULE
    } else {
      null
    }
  }

  private companion object {
    const val DAYS_IN_WEEK = 7
    const val LAST_DAY_OFFSET_IN_WEEK = 6
  }
}
