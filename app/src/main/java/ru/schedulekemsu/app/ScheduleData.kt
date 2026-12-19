package ru.schedulekemsu.app

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Serializable
internal enum class ScheduleKind(val title: String) {
    @SerialName("group") GROUP("Группа"),
    @SerialName("teacher") TEACHER("Преподаватель"),
    @SerialName("room") ROOM("Аудитория")
}

@Serializable
internal data class Choice(val id: Int, val name: String, val kind: ScheduleKind?) {
    val key get() = checkNotNull(kind) to id
    val title get() = "${kind?.title ?: "Факультет"}: $name"
}

private val nameSeparator = Regex("[^\\p{L}\\p{N}]+")
private val groupSeparator = Regex("[\\s\\p{Zs}\\p{Pd}\\u2212]+")

private fun String.nameParts() =
    Normalizer.normalize(this, Normalizer.Form.NFC)
        .lowercase().replace('ё', 'е').split(nameSeparator).filter(String::isNotEmpty)

private fun String.groupSearchKey() = trim().lowercase().replace('ё', 'е').replace(groupSeparator, "-")

internal fun Choice.matchesNameQuery(query: String): Boolean {
    if (kind == ScheduleKind.GROUP) return query.isBlank() || query.groupSearchKey() in name.groupSearchKey()
    val words = query.nameParts()
    if (words.isEmpty()) return true
    val fullName = name.nameParts()
    return words.all { word ->
        fullName.any { part -> if (word.length == 1) part.startsWith(word) else word in part }
    }
}

@Serializable
internal enum class Week {
    @SerialName("odd") ODD,
    @SerialName("even") EVEN,
    @SerialName("both") BOTH
}

@Serializable
internal sealed interface LessonAudience {
    @Serializable
    @SerialName("unknown")
    data object Unknown : LessonAudience

    @Serializable
    @SerialName("wholeGroup")
    data object WholeGroup : LessonAudience

    @Serializable
    @SerialName("subgroups")
    data class Subgroups(val namesById: Map<Int, String?>) : LessonAudience {
        init {
            require(namesById.isNotEmpty())
        }
    }

    fun includesSubgroup(id: Int): Boolean? = when (this) {
        Unknown -> null
        WholeGroup -> true
        is Subgroups -> id in namesById
    }
}

private val subgroupMarker = Regex(
    "(?<![\\p{L}\\p{N}_])п[\\p{Zs}\\t]*/[\\p{Zs}\\t]*г(?!\\p{L})",
    RegexOption.IGNORE_CASE
)
private val subgroupNumber = Regex("[0-9]+")
private val wholeGroupAnnotation = Regex(
    "(?<!\\p{L})(?:вся[\\p{Zs}\\t]+группа|для[\\p{Zs}\\t]+всей[\\p{Zs}\\t]+группы)(?!\\p{L})",
    RegexOption.IGNORE_CASE
)

internal fun lessonAudience(kind: ScheduleKind, subject: String, groupName: String?): LessonAudience {
    if (kind == ScheduleKind.ROOM) return LessonAudience.Unknown
    val fields = if (kind == ScheduleKind.TEACHER) listOfNotNull(subject, groupName) else listOf(subject)
    var number: Int? = null
    for (field in fields) {
        val markers = subgroupMarker.findAll(field).iterator()
        if (!markers.hasNext()) continue
        val marker = markers.next()
        if (markers.hasNext()) return LessonAudience.Unknown
        val explicitNumber = field.explicitSubgroupNumber(marker) ?: return LessonAudience.Unknown
        if (number != null && number != explicitNumber) return LessonAudience.Unknown
        number = explicitNumber
    }
    if (number == null || fields.any(wholeGroupAnnotation::containsMatchIn)) return LessonAudience.Unknown
    // The negative ID is local. Group schedules and saved selections also carry the owning group ID.
    val localId = Int.MIN_VALUE + number
    return LessonAudience.Subgroups(mapOf(localId to "Подгруппа $number"))
}

private fun String.explicitSubgroupNumber(marker: MatchResult): Int? {
    val before = substring(0, marker.range.first)
    val boundary = before.lastOrNull()
    if (boundary != null && !boundary.isWhitespace() && boundary !in ",;([") return null
    val after = substring(marker.range.last + 1).trim()
    val number = when (before.trimEnd().lastOrNull()) {
        '(' -> after.takeIf { it.endsWith(')') }?.dropLast(1)?.trimEnd()
        '[' -> after.takeIf { it.endsWith(']') }?.dropLast(1)?.trimEnd()
        else -> after
    }
    return number?.takeIf(subgroupNumber::matches)?.toIntOrNull()?.takeIf { it > 0 }
}

// Text-derived audiences are recomputed from cached titles. Positive IDs belong to structured data.
internal fun LessonAudience.structuredAudience(): LessonAudience? = when (this) {
    LessonAudience.Unknown -> null
    LessonAudience.WholeGroup -> this
    is LessonAudience.Subgroups -> takeIf { namesById.keys.all { it > 0 } }
}

internal fun subgroupLabel(id: Int, name: String?): String =
    name?.takeIf(String::isNotBlank)
        ?: if (id > Int.MIN_VALUE && id < 0) "Подгруппа ${id - Int.MIN_VALUE}" else "Подгруппа (ID $id)"

internal data class Lesson(
    val number: Int,
    val time: String,
    val week: Week,
    val subject: String,
    val room: String? = null,
    val details: String = "",
    val weeks: IntRange? = null,
    val lessonType: String? = null,
    val teacherName: String? = null,
    val groupName: String? = null,
    val periodType: String? = null,
    val audience: LessonAudience = LessonAudience.Unknown
) {
    fun participantLabel(kind: ScheduleKind): String? = when (kind) {
        ScheduleKind.GROUP -> groupName
        ScheduleKind.TEACHER -> teacherName
        ScheduleKind.ROOM -> null
    }
}

private val participantSeparator = Regex("[,;\\r\\n]+|\\s+/\\s+(?!\\s*[гГ](?!\\p{L}))")
private val scheduleWhitespace = Regex("[\\s\\p{Zs}]+")

internal fun String.participantNameKey(): String = Normalizer.normalize(this, Normalizer.Form.NFC)
    .trim().lowercase().replace('ё', 'е').replace(scheduleWhitespace, " ")

internal fun String.participantNames(): List<String> =
    split(participantSeparator).map(String::trim).filter(String::isNotBlank)

private val adjacentInitials = Regex("""(?<!\p{L})(\p{L}\.)\s*(?=\p{L}\.)""")

internal fun String.withSpacedInitials(): String = replace(adjacentInitials, "$1 ")

internal fun String.abbreviatedTeacherName(): String {
    val parts = trim().split(scheduleWhitespace).filter(String::isNotBlank)
    return if (parts.size == 3) "${parts[0]} ${parts[1].first()}. ${parts[2].first()}." else withSpacedInitials()
}

internal fun String.teacherInitialsKey(abbreviatedOnly: Boolean = false): String? {
    val parts = participantNameKey().replace(".", " ").trim().split(scheduleWhitespace)
    if (parts.size != 3 || parts.any { it.isBlank() } ||
        (abbreviatedOnly && (parts[1].length != 1 || parts[2].length != 1))
    ) return null
    return "${parts[0]} ${parts[1].first()} ${parts[2].first()}"
}

internal fun String.participantNameKeys(): Set<String> =
    (listOf(this) + participantNames()).map(String::participantNameKey).filter(String::isNotBlank).toSet()

// Match only rows shown on the same day. Keep the saved lessons independent for other views and lookups.
internal fun List<Lesson>.mergeTeacherDayLessons(weekNumber: Int?, parity: Week?): List<Lesson> =
    withIndex().groupBy(keySelector = { (index, lesson) ->
        if (lesson.groupName.isNullOrBlank() || lesson.subject == "Занятие") index to lesson
        else null to lesson.copy(
            time = lesson.time.replace(scheduleWhitespace, ""),
            subject = lesson.subject.participantNameKey(),
            room = lesson.room?.participantNameKey(),
            details = "",
            week = if (parity == Week.ODD || parity == Week.EVEN) Week.BOTH else lesson.week,
            weeks = if (weekNumber == null) lesson.weeks else null,
            lessonType = lesson.lessonType?.participantNameKey(),
            teacherName = lesson.teacherName?.participantNameKey(),
            groupName = null,
            periodType = lesson.periodType?.participantNameKey()
        )
    }, valueTransform = { it.value }).values.map { rows ->
        val first = rows.first()
        if (first.groupName.isNullOrBlank()) first
        else {
            val groups = rows.flatMap { it.groupName.orEmpty().participantNames() }
                .distinctBy(String::participantNameKey)
            first.copy(groupName = groups.joinToString(", "))
        }
    }

internal fun participantMatches(name: String, kind: ScheduleKind, choices: List<Choice>): List<Choice> {
    val key = name.participantNameKey()
    if (key.isBlank() || kind == ScheduleKind.ROOM) return emptyList()
    // An abbreviated directory entry must not hide another teacher with the same initials.
    val initials = if (kind == ScheduleKind.TEACHER) key.teacherInitialsKey(abbreviatedOnly = true) else null
    return choices.asSequence().filter { it.kind == kind && it.id > 0 }
        .distinctBy(Choice::id)
        .filter {
            when {
                initials != null -> it.name.teacherInitialsKey() == initials
                kind == ScheduleKind.GROUP -> it.name.groupSearchKey() == name.groupSearchKey()
                else -> it.name.participantNameKey() == key
            }
        }
        .toList()
}

internal data class ScheduleDay(val name: String, val lessons: List<Lesson>, val number: Int)

internal data class AcademicPeriod(val key: String, val firstDay: Int, val lastDay: Int, val observedDay: Int)

internal data class ScheduleDirectoryEntry(
    val choice: Choice,
    val faculty: String? = null,
    val program: String? = null,
    val studyForm: String? = null,
    val department: String? = null,
    val course: Int? = null
)

internal class TimeTable(
    val snapshot: ScheduleSnapshot,
    val days: List<ScheduleDay>,
    val weekTables: Map<Int, TimeTable> = emptyMap(),
    val previousPeriods: List<TimeTable> = emptyList(),
    private val additionalSubgroups: Map<Int, String?> = emptyMap()
) {
    val choice = Choice(snapshot.id, snapshot.name, snapshot.kind)
    val week = snapshot.week
    private val daysByNumber = days.associateBy(ScheduleDay::number)

    val subgroupNamesById: Map<Int, String?> by lazy {
        if (choice.kind != ScheduleKind.GROUP) return@lazy emptyMap()
        // Prefer the latest timetable's names and use other weeks from the same period to fill gaps.
        buildMap {
            for (scheduleDays in sequenceOf(days) + weekTables.values.asSequence().map(TimeTable::days)) {
                for (day in scheduleDays) for (lesson in day.lessons) {
                    val audience = lesson.audience as? LessonAudience.Subgroups ?: continue
                    for ((id, name) in audience.namesById) {
                        if (this[id] == null) put(id, name)
                    }
                }
            }
            for ((id, name) in additionalSubgroups) {
                if (this[id] == null) put(id, name)
            }
        }
    }

    fun withSubgroupObservations(shared: TimeTable): TimeTable {
        if (choice.key != shared.choice.key || snapshot.periodKey == "undated") return this
        val matchingPeriod = (listOf(shared) + shared.previousPeriods).firstOrNull {
            it.snapshot.periodKey == snapshot.periodKey &&
                (snapshot.semesterId == null || it.snapshot.semesterId == null ||
                    snapshot.semesterId == it.snapshot.semesterId)
        } ?: return this
        if (matchingPeriod.subgroupNamesById.isEmpty()) return this
        return TimeTable(snapshot, days, weekTables, previousPeriods, additionalSubgroups + matchingPeriod.subgroupNamesById)
    }

    fun withPreviousPeriods(periods: List<TimeTable>) =
        TimeTable(snapshot, days, weekTables, periods, additionalSubgroups)

    fun withMissingWeeksFrom(download: TimeTable): TimeTable {
        if (snapshot.periodKey != download.snapshot.periodKey || snapshot.semesterId != download.snapshot.semesterId) return this
        val missing = download.weekTables.filterKeys { it !in weekTables }
        if (missing.isEmpty()) return this
        return TimeTable(snapshot, days, weekTables + missing, previousPeriods, additionalSubgroups)
    }

    fun lessonsForWeekday(weekday: Int) = daysByNumber[weekday]?.lessons.orEmpty()

    fun snapshotForPersonalCache(): ScheduleSnapshot = snapshot.copy(
        lessonAudiences = buildMap {
            for (day in days) {
                val audiences = buildMap {
                    day.lessons.forEachIndexed { index, lesson ->
                        lesson.audience.structuredAudience()?.let { put(index, it) }
                    }
                }
                if (audiences.isNotEmpty()) put(day.number, audiences)
            }
        }
    )

    constructor(
        choice: Choice,
        body: JsonObject,
        week: Week?,
        savedAt: String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.ROOT).format(Date()),
        personal: Boolean = false,
        referenceDay: Int? = null,
        referenceWeek: Int? = null,
        semesterWeeks: List<Int> = emptyList(),
        weekIds: Map<Int, Int> = emptyMap(),
        sourceWeekId: Int? = null,
        receivedAt: Long? = null
    ) : this(
        ScheduleSnapshot(choice.id, choice.name, checkNotNull(choice.kind), week, body, savedAt, personal,
            referenceDay, referenceWeek, semesterWeeks, weekIds, sourceWeekId, receivedAt),
        parseSchedule(checkNotNull(choice.kind), body)
    )
}

internal fun List<TimeTable>.currentPeriodTable(): TimeTable? {
    val byRecency = compareByDescending<TimeTable> { it.snapshot.receivedAt ?: 0L }
        .thenByDescending { it.snapshot.savedAt }
    val periods = sortedWith(byRecency).groupBy { it.snapshot.periodKey to it.snapshot.semesterId }.values.map { records ->
        val latest = records.first()
        val weeks = buildMap {
            for (table in records) {
                val snapshot = table.snapshot
                val number = snapshot.weekIds.entries.firstOrNull { it.value == snapshot.sourceWeekId }?.key
                if (number != null && number !in this) put(number, table)
            }
        }
        // A cached slice may have subgroup labels even when its week ID is missing from the calendar.
        val otherSubgroups = buildMap {
            for (table in records) {
                if (table === latest || table in weeks.values) continue
                for ((id, name) in table.subgroupNamesById) {
                    if (this[id] == null) put(id, name)
                }
            }
        }
        TimeTable(latest.snapshot, latest.days, weeks, additionalSubgroups = otherSubgroups)
    }
    val latest = periods.firstOrNull() ?: return null
    return latest.withPreviousPeriods(periods.drop(1))
}

private fun parseSchedule(kind: ScheduleKind, body: JsonObject) = when (kind) {
    ScheduleKind.GROUP -> if ("table" in body) browserGroupSchedule(body) else groupSchedule(body)
    ScheduleKind.TEACHER -> if ("table" in body)
        browserTeacherSchedule(body) else teacherSchedule(body)
    ScheduleKind.ROOM -> roomSchedule(body)
}

@Serializable
internal data class ScheduleSnapshot(
    val id: Int,
    val name: String,
    val kind: ScheduleKind,
    val week: Week?,
    val body: JsonObject,
    val savedAt: String,
    val personal: Boolean = false,
    val referenceDay: Int? = null,
    val referenceWeek: Int? = null,
    val semesterWeeks: List<Int> = emptyList(),
    val weekIds: Map<Int, Int> = emptyMap(),
    val sourceWeekId: Int? = null,
    val receivedAt: Long? = null,
    val semesterId: Int? = null,
    val firstDay: Int? = null,
    val lastDay: Int? = null,
    val storedPeriodKey: String? = null,
    val lessonAudiences: Map<Int, Map<Int, LessonAudience>> = emptyMap()
) {
    val periodKey: String get() = when {
        storedPeriodKey != null -> storedPeriodKey
        weekIds.isNotEmpty() -> "weeks:${weekIds.values.sorted().joinToString(",")}"
        semesterId != null -> "semester:$semesterId"
        referenceDay != null && referenceWeek != null -> "calendar:${mondayOf(referenceDay).toLong() - 7L * (referenceWeek - 1)}"
        else -> "undated"
    }

    fun table(): TimeTable {
        val days = parseSchedule(kind, body)
        if (lessonAudiences.isEmpty()) return TimeTable(this, days)
        return TimeTable(this, days.map { day ->
            val audiences = lessonAudiences[day.number] ?: return@map day
            day.copy(lessons = day.lessons.mapIndexed { index, lesson ->
                audiences[index]?.structuredAudience()
                    ?.let { lesson.copy(audience = it) } ?: lesson
            })
        })
    }
}

internal fun decodeScheduleCache(encoded: String?): Map<Pair<ScheduleKind, Int>, TimeTable> =
    encoded?.let { Json.decodeFromString<List<ScheduleSnapshot>>(it) }.orEmpty()
        .sortedByDescending { it.savedAt }
        .map { it.table() }
        .associateBy { it.choice.key }

internal fun JsonObject.obj(key: String): JsonObject = this[key] as? JsonObject ?: invalid(key)

internal fun JsonObject.optionalObject(key: String): JsonObject? =
    if (this[key] == null || this[key] == JsonNull) null else obj(key)

internal fun JsonObject.objects(key: String): List<JsonObject> =
    (this[key] as? JsonArray ?: invalid(key)).map { it as? JsonObject ?: invalid(key) }

private fun JsonObject.optionalList(key: String): List<JsonObject> =
    if (this[key] == null || this[key] == JsonNull) emptyList() else objects(key)

internal fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.flag(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

internal fun JsonObject.number(key: String): Int = numberOrNull(key) ?: invalid(key)

internal fun JsonObject.numberOrNull(key: String): Int? =
    (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

internal fun JsonObject.requiredText(key: String): String = text(key) ?: invalid(key)

internal fun JsonObject.strictOptionalText(key: String): String? =
    if (this[key] == null || this[key] == JsonNull) null else requiredText(key)

private fun invalid(field: String): Nothing = throw SerializationException("Invalid EIOS field: $field")

private val roomBuckets = linkedMapOf("coupleAll" to Week.BOTH, "coupleOdd" to Week.ODD, "coupleEven" to Week.EVEN)
private val teacherBuckets = linkedMapOf("uneven" to Week.ODD, "even" to Week.EVEN)

private fun lessons(
    period: JsonObject,
    slot: JsonObject,
    buckets: Map<String, Week>,
    fields: List<String>,
    firstWeek: String,
    lastWeek: String,
    kind: ScheduleKind
): List<Lesson> = buckets.flatMap { (key, week) ->
    slot.optionalList(key).mapNotNull { entry ->
        val values = fields.associateWith { field -> entry.text(field)?.takeIf(String::isNotBlank) }
        val first = entry.numberOrNull(firstWeek)
        val last = entry.numberOrNull(lastWeek)
        val weeks = if (first != null && last != null && first > 0 && last >= first) first..last else null
        val subject = values[fields.first()] ?: "Занятие"
        if (values.values.all { it == null } && weeks == null) null else Lesson(
            period.number("Num"), period.requiredText("Description"), week,
            subject = subject,
            room = values["AuditoryName"] ?: values["auditoryName"],
            details = values.filterKeys { it != fields.first() && !it.equals("AuditoryName", ignoreCase = true) }
                .values.filterNotNull().joinToString(" · "),
            weeks = weeks,
            lessonType = values["lessonType"],
            teacherName = values["PrepName"] ?: values["prepName"],
            groupName = values["groupName"],
            periodType = values["periodTypeName"],
            audience = lessonAudience(kind, subject, values["groupName"])
        )
    }
}

internal fun groupSchedule(body: JsonObject): List<ScheduleDay> {
    val result = body.obj("result")
    val table = result.obj("Table")
    val days = result.objects("WeekList").sortedBy { it.number("DayNum") }
    val periods = result.objects("CoupleList").sortedBy { it.number("Num") }
    val fields = listOf("DiscName", "lessonType", "PrepName", "AuditoryName", "periodTypeName")
    return days.map { day ->
        val entries = periods.flatMap { period ->
            val number = period.number("Num")
            val buckets = roomBuckets.mapKeys { (key, _) -> "$key$number" }
            val slot = table.obj("weekDay${day.number("DayNum")}")
            lessons(period, slot, buckets, fields, "minWeekNum", "maxWeekNum", ScheduleKind.GROUP)
        }
        ScheduleDay(day.requiredText("DayName"), entries, day.number("DayNum"))
    }
}

internal fun teacherSchedule(body: JsonObject): List<ScheduleDay> {
    val days = body.obj("result").objects("prepScheduleTable").sortedBy { it.obj("weekDay").number("DayNum") }
    val fields = listOf("discName", "groupName", "lessonType", "auditoryName")
    return days.map { day ->
        val entries = day.optionalList("ceilList").sortedBy { it.obj("couple").number("Num") }.flatMap { slot ->
            lessons(slot.obj("couple"), slot.obj("ceil"), teacherBuckets, fields,
                "startWeekNum", "endWeekNum", ScheduleKind.TEACHER)
        }
        val weekDay = day.obj("weekDay")
        ScheduleDay(weekDay.requiredText("DayName"), entries, weekDay.number("DayNum"))
    }
}

internal fun browserGroupSchedule(body: JsonObject): List<ScheduleDay> {
    if (body.flag("success") != true ||
        body.requiredText("groupName").isBlank()) invalid("shedule")

    body.objects("weekTypeList")
    val days = body.objects("weekDayList")
    val periods = body.objects("coupleList")
    val table = body["table"] as? JsonArray ?: invalid("table")

    if (days.isEmpty() || periods.isEmpty() ||
        table.size != periods.size) invalid("table")

    val aliases = mapOf(
        "discName" to "DiscName",
        "prepName" to "PrepName",
        "auditoryName" to "AuditoryName",
        "startWeekNum" to "minWeekNum",
        "endWeekNum" to "maxWeekNum"
    )

    val normalized = JsonArray(table.map { row ->
        if (row !is JsonArray || row.size != days.size) invalid("table")

        JsonArray(row.map { cell ->
            if (cell !is JsonObject ||
                roomBuckets.keys.none { it in cell }) invalid("table")

            val mapped = cell.toMutableMap()

            for (bucket in roomBuckets.keys) {
                val entries = cell.optionalList(bucket).map { lesson ->
                    val fields = lesson.toMutableMap()

                    for ((target, source) in aliases) {
                        lesson[source]?.let { fields[target] = it }
                    }

                    val item = JsonObject(fields)
                    if (item.text("discName").isNullOrBlank()) invalid(bucket)
                    item
                }

                if (bucket in cell) {
                    mapped[bucket] = JsonArray(entries)
                }
            }

            JsonObject(mapped)
        })
    })

    return matrixSchedule(
        JsonObject(body + ("table" to normalized)),
        ScheduleKind.GROUP
    )
}

internal fun browserTeacherSchedule(body: JsonObject): List<ScheduleDay> {
    if (body.flag("success") != true) invalid("teacherSchedule")

    val days = body.objects("weekDayList")
    val periods = body.objects("coupleList")
    val table = body["table"] as? JsonArray ?: invalid("table")

    if (days.isEmpty() || periods.isEmpty() ||
        table.size != periods.size) invalid("table")

    for (row in table) {
        if (row !is JsonArray || row.size != days.size) invalid("table")
        for (cell in row) {
            if (cell !is JsonObject ||
                roomBuckets.keys.none { it in cell }) invalid("table")

            for (bucket in roomBuckets.keys) {
                if (cell.optionalList(bucket).any {
                    it.text("discName").isNullOrBlank()
                }) invalid(bucket)
            }
        }
    }

    return matrixSchedule(body, ScheduleKind.TEACHER)
}

internal fun roomSchedule(body: JsonObject) = matrixSchedule(body, ScheduleKind.ROOM)

private fun matrixSchedule(body: JsonObject, kind: ScheduleKind): List<ScheduleDay> {
    val days = body.optionalList("weekDayList")
    val periods = body.optionalList("coupleList")
    val table = body["table"] as? JsonArray ?: invalid("table")
    val fields = when (kind) {
        ScheduleKind.GROUP ->
            listOf("discName", "lessonType", "prepName", "auditoryName", "periodTypeName")
        ScheduleKind.TEACHER ->
            listOf("discName", "groupName", "lessonType", "auditoryName")
        else ->
            listOf("discName", "groupName", "lessonType", "prepName")
    }
    val dayOrder = days.indices.sortedBy { days[it].number("DayNum") }
    val periodOrder = periods.indices.sortedBy { periods[it].number("Num") }
    return dayOrder.map { dayIndex ->
        val entries = periodOrder.flatMap { periodIndex ->
            val row = table[periodIndex] as? JsonArray ?: invalid("table")
            val slot = row[dayIndex] as? JsonObject ?: invalid("table")
            lessons(periods[periodIndex], slot, roomBuckets, fields, "startWeekNum", "endWeekNum", kind)
        }
        val day = days[dayIndex]
        ScheduleDay(day.requiredText("DayName"), entries, day.number("DayNum"))
    }
}
