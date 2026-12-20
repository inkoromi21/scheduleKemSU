package ru.schedulekemsu.app

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun parseSchedule(kind: ScheduleKind, body: JsonObject) = when (kind) {
    ScheduleKind.GROUP -> if ("table" in body) browserGroupSchedule(body) else groupSchedule(body)
    ScheduleKind.TEACHER -> if ("table" in body)
        browserTeacherSchedule(body) else teacherSchedule(body)
    ScheduleKind.ROOM -> roomSchedule(body)
}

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
