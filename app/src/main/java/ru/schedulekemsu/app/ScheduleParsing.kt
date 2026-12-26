package ru.schedulekemsu.app

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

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

internal fun JsonObject.numberOrNull(key: String): Int? = this[key]?.strictIntOrNull()

private fun JsonElement?.isMissingOrNull(): Boolean = this == null || this is JsonNull

private fun JsonElement.strictIntOrNull(): Int? =
  (this as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

internal fun parseWeekRange(entry: JsonObject, firstKey: String, lastKey: String): WeekRange {
  val rawFirst = entry[firstKey]
  val rawLast = entry[lastKey]
  if (rawFirst.isMissingOrNull() && rawLast.isMissingOrNull()) {
    return WeekRange.AllWeeks
  }
  if (rawFirst.isMissingOrNull() || rawLast.isMissingOrNull()) {
    return WeekRange.Invalid
  }
  val first = rawFirst?.strictIntOrNull()
  val last = rawLast?.strictIntOrNull()
  return if (first != null && last != null && first > 0 && last >= first) {
    WeekRange.Bounded(first, last)
  } else {
    WeekRange.Invalid
  }
}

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
    val weeks = parseWeekRange(entry, firstWeek, lastWeek)
    val subject = values[fields.first()] ?: "Занятие"
    if (values.values.all { it == null } && weeks == WeekRange.AllWeeks) {
      return@mapNotNull null
    }
    Lesson(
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
