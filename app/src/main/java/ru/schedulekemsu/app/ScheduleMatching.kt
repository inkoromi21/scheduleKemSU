package ru.schedulekemsu.app

import java.text.Normalizer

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

private val nameWhitespace = Regex("\\s+")

internal fun List<Choice>.findTeacher(name: String) =
    singleOrNull { it.name.matchesTeacher(name) }

internal fun String.matchesTeacher(name: String) =
    trim().replace(nameWhitespace, " ").equals(name.trim().replace(nameWhitespace, " "), ignoreCase = true)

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
      weeks = if (weekNumber == null) lesson.weeks else WeekRange.AllWeeks,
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
