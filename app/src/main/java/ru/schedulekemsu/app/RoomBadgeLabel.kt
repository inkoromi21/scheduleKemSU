package ru.schedulekemsu.app

private val roomWhitespace = Regex("[\\s\\p{Zs}]+")
private val namedSportsHall = Regex(
    """((?:\S+ )?)спортивный зал ["«„“]?([^"«»„“”]+?)["»“”]?\.?""",
    RegexOption.IGNORE_CASE
)
private val clinicalRoom = Regex(
    """(?:(аудитория|помещение) (№ ?\d+)\.? (?:помещение )?|помещени[ея] )для клинических занятий (.+)""",
    RegexOption.IGNORE_CASE
)
private val blockAuditorium = Regex("""(\d+) блочная аудитория""", RegexOption.IGNORE_CASE)

private val roomLabels = mapOf(
    "отделение офтальмологии №1 гауз \"кузбасская областная клиническая больница им.с.в. беляева\" " +
        "(лечебный корпус офтальмологический литер а)" to "Офтальм. №1 · КОКБ, А",
    "помещение для клинических занятий ккрб им. б.в. батиевского" to "Клин. занятия ККРБ",
    "ветеринарный центр: конференц-зал" to "Ветцентр: конф.-зал",
    "отделение неврологии, палата" to "Неврология, палата",
    "отделение урологии, палата" to "Урология, палата",
    "стрелковый тир (электронный)" to "Электронный тир",
    "научно-образовательный центр" to "Науч.-образ. центр",
    "легкоатлетический манеж" to "Легкоатл. манеж"
)

internal fun roomBadgeLabel(name: String): String {
    val room = name.trim().replace(roomWhitespace, " ")
    roomLabels[room.lowercase()]?.let { return it }
    namedSportsHall.matchEntire(room)?.destructured?.let { (prefix, hall) ->
        return "${prefix}Спорт. зал «${hall.trim()}»"
    }
    clinicalRoom.matchEntire(room)?.destructured?.let { (kind, number, venue) ->
        val prefix = when (kind.lowercase()) {
            "аудитория" -> "Ауд. $number"
            "помещение" -> "Пом. $number"
            else -> "Клин. занятия"
        }
        return "$prefix $venue"
    }
    blockAuditorium.matchEntire(room)?.destructured?.let { (number) ->
        return "$number блочная ауд."
    }
    return room
}

internal fun isNamedSportsHall(room: String) = namedSportsHall.matches(room.trim().replace(roomWhitespace, " "))

private val trailingLessonMarker = Regex(""",\s*зан\.?$""", RegexOption.IGNORE_CASE)
private val onlineLessonLabel = Regex("онлайн дисциплина", RegexOption.IGNORE_CASE)
private val subgroupLabelWhitespace = Regex("(п/г)[\\p{Zs}\\t]+([0-9]+)", RegexOption.IGNORE_CASE)

internal fun lessonSubjectLabel(subject: String): String = subject.trim()
    .replace(trailingLessonMarker, "")
    .replace(onlineLessonLabel, "Онлайн")
    .replace(subgroupLabelWhitespace) { "${it.groupValues[1]}\u00A0${it.groupValues[2]}" }
    .ifBlank { subject }
