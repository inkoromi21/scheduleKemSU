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

private val participantSeparator = Regex("[,;\\r\\n]+|\\s+/\\s+")
private val scheduleWhitespace = Regex("[\\s\\p{Zs}]+")

internal fun String.participantNameKey(): String = Normalizer.normalize(this, Normalizer.Form.NFC)
    .trim().lowercase().replace('ё', 'е').replace(scheduleWhitespace, " ")

internal fun String.participantNameKeys(): Set<String> =
    (listOf(this) + split(participantSeparator)).map(String::participantNameKey).filter(String::isNotBlank).toSet()

internal fun Lesson.matchesRelatedLesson(other: Lesson): Boolean =
    subject != "Занятие" && subject.participantNameKey() == other.subject.participantNameKey() &&
        number == other.number && time.replace(scheduleWhitespace, "") == other.time.replace(scheduleWhitespace, "") &&
        (room == null || other.room == null || room.participantNameKey() == other.room.participantNameKey()) &&
        (lessonType == null || other.lessonType == null ||
            lessonType.participantNameKey() == other.lessonType.participantNameKey())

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
    val previousPeriods: List<TimeTable> = emptyList()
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
        }
    }

    fun lessonsForWeekday(weekday: Int) = daysByNumber[weekday]?.lessons.orEmpty()

    fun snapshotForPersonalCache(): ScheduleSnapshot = snapshot.copy(
        lessonAudiences = buildMap {
            for (day in days) {
                val audiences = buildMap {
                    day.lessons.forEachIndexed { index, lesson ->
                        if (lesson.audience != LessonAudience.Unknown) put(index, lesson.audience)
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
        TimeTable(latest.snapshot, latest.days, weeks)
    }
    val latest = periods.firstOrNull() ?: return null
    return TimeTable(latest.snapshot, latest.days, latest.weekTables, periods.drop(1))
}

private fun parseSchedule(kind: ScheduleKind, body: JsonObject) = when (kind) {
    ScheduleKind.GROUP -> groupSchedule(body)
    ScheduleKind.TEACHER -> teacherSchedule(body)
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
                audiences[index]?.let { lesson.copy(audience = it) } ?: lesson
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
    lastWeek: String
): List<Lesson> = buckets.flatMap { (key, week) ->
    slot.optionalList(key).mapNotNull { entry ->
        val values = fields.associateWith { field -> entry.text(field)?.takeIf(String::isNotBlank) }
        val first = entry.numberOrNull(firstWeek)
        val last = entry.numberOrNull(lastWeek)
        val weeks = if (first != null && last != null && first > 0 && last >= first) first..last else null
        if (values.values.all { it == null } && weeks == null) null else Lesson(
            period.number("Num"), period.requiredText("Description"), week,
            subject = values[fields.first()] ?: "Занятие",
            room = values["AuditoryName"] ?: values["auditoryName"],
            details = values.filterKeys { it != fields.first() && !it.equals("AuditoryName", ignoreCase = true) }
                .values.filterNotNull().joinToString(" · "),
            weeks = weeks,
            lessonType = values["lessonType"],
            teacherName = values["PrepName"] ?: values["prepName"],
            groupName = values["groupName"],
            periodType = values["periodTypeName"],
            // The verified EIOS fields do not establish which subgroups attend.
            audience = LessonAudience.Unknown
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
            lessons(period, slot, buckets, fields, "minWeekNum", "maxWeekNum")
        }
        ScheduleDay(day.requiredText("DayName"), entries, day.number("DayNum"))
    }
}

internal fun teacherSchedule(body: JsonObject): List<ScheduleDay> {
    val days = body.obj("result").objects("prepScheduleTable").sortedBy { it.obj("weekDay").number("DayNum") }
    val fields = listOf("discName", "groupName", "lessonType", "auditoryName")
    return days.map { day ->
        val entries = day.optionalList("ceilList").sortedBy { it.obj("couple").number("Num") }.flatMap { slot ->
            lessons(slot.obj("couple"), slot.obj("ceil"), teacherBuckets, fields, "startWeekNum", "endWeekNum")
        }
        val weekDay = day.obj("weekDay")
        ScheduleDay(weekDay.requiredText("DayName"), entries, weekDay.number("DayNum"))
    }
}

internal fun roomSchedule(body: JsonObject): List<ScheduleDay> {
    val days = body.optionalList("weekDayList")
    val periods = body.optionalList("coupleList")
    val table = body["table"] as? JsonArray ?: invalid("table")
    val fields = listOf("discName", "groupName", "lessonType", "prepName")
    val dayOrder = days.indices.sortedBy { days[it].number("DayNum") }
    val periodOrder = periods.indices.sortedBy { periods[it].number("Num") }
    return dayOrder.map { dayIndex ->
        val entries = periodOrder.flatMap { periodIndex ->
            val row = table[periodIndex] as? JsonArray ?: invalid("table")
            val slot = row[dayIndex] as? JsonObject ?: invalid("table")
            lessons(periods[periodIndex], slot, roomBuckets, fields, "startWeekNum", "endWeekNum")
        }
        val day = days[dayIndex]
        ScheduleDay(day.requiredText("DayName"), entries, day.number("DayNum"))
    }
}
