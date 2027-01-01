package ru.schedulekemsu.app

private val subgroupMarker = Regex(
  "(?<![\\p{L}\\p{N}_])п[\\p{Zs}\\t]*/[\\p{Zs}\\t]*г(?!\\p{L})",
  RegexOption.IGNORE_CASE
)
private val subgroupNumber = Regex("[0-9]+")
private val wholeGroupAnnotation = Regex(
  "(?<!\\p{L})(?:вся[\\p{Zs}\\t]+группа|для[\\p{Zs}\\t]+всей[\\p{Zs}\\t]+группы)(?!\\p{L})",
  RegexOption.IGNORE_CASE
)

internal fun lessonAudience(
  kind: ScheduleKind,
  subject: String,
  groupName: String?
): LessonAudience {
  if (kind == ScheduleKind.ROOM) {
    return LessonAudience.Unknown
  }
  val fields = if (kind == ScheduleKind.TEACHER) {
    listOfNotNull(subject, groupName)
  } else {
    listOf(subject)
  }
  var number: Int? = null
  for (field in fields) {
    val markers = subgroupMarker.findAll(field).iterator()
    if (!markers.hasNext()) {
      continue
    }
    val marker = markers.next()
    if (markers.hasNext()) {
      return LessonAudience.Unknown
    }
    val explicitNumber = field.explicitSubgroupNumber(marker) ?: return LessonAudience.Unknown
    if (number != null && number != explicitNumber) {
      return LessonAudience.Unknown
    }
    number = explicitNumber
  }
  if (number == null || fields.any(wholeGroupAnnotation::containsMatchIn)) {
    return LessonAudience.Unknown
  }
  // The negative ID is local. Group schedules and saved selections also carry the owning group ID.
  val localId = Int.MIN_VALUE + number
  return LessonAudience.Subgroups(mapOf(localId to "Подгруппа $number"))
}

private fun String.explicitSubgroupNumber(marker: MatchResult): Int? {
  val before = substring(0, marker.range.first)
  val boundary = before.lastOrNull()
  if (boundary != null && !boundary.isWhitespace() && boundary !in ",;([") {
    return null
  }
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

internal fun subgroupLabel(id: Int, name: String?): String = name?.takeIf(String::isNotBlank)
  ?: if (id > Int.MIN_VALUE && id < 0) {
    "Подгруппа ${id - Int.MIN_VALUE}"
  } else {
    "Подгруппа (ID $id)"
  }
