package ru.schedulekemsu.app

internal const val DEMO_TEACHER = "Демонстрационный Лектор"
internal const val DEMO_FACULTIES =
  """{"result":[{"Id":1,"Faculty":"Цифровые системы"},{"Id":2,"Faculty":"Экономика"}]}"""

internal fun demoGroup(account: Int) = "ДЕМО-10$account"

internal fun demoIdentity(account: Int) =
  """{"id":$account,"login":"demo$account","userType":"обучающийся","blocked":0,
    "lastName":"Студент","firstName":"Демо $account","GROUP_NAME":"${demoGroup(account)}",
    "GROUP_NAME_LIST":"${demoGroup(account)}","SPEC_CODE":"09.03.03"}"""

/** Anchor a synthetic 18-week term to the current academic week in Kemerovo. */
internal fun demoCalendar(day: Int): String {
  val monday = mondayOf(day)
  val firstMonday = 20_759 // 2026-11-02, expressed in epoch days.
  val number = 1 + Math.floorMod((monday - firstMonday) / 7, 18)
  val parity = if (number % 2 == 1) {
    "нечётная"
  } else {
    "чётная"
  }
  fun date(value: Int) = formatScheduleDay(value, "dd.MM.yyyy")
  return """{"success":true,"currentDay":{"weekNum":$number,"weekType":"$parity",
    "currentDate":"${date(day)}","currentDay":"${formatScheduleDay(day, "EEEE")}",
    "currentDayNum":${weekdayIndex(day) + 1},"startOfWeek":"${date(monday)}",
    "endOfWeek":"${date(monday + 6)}"}}"""
}

internal fun demoMatrix(account: Int): String {
  val days = listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс")
  val headers = days.mapIndexed { index, name ->
    """{"DayNum":${index + 1},"DayName":"$name"}"""
  }
  val subjects = listOf("Базы данных", "Алгоритмы", "Экономика", "Статистика", "Логика")
  val group = demoGroup(account)
  fun lesson(name: String, room: Int) =
    """{"discName":"$name","groupName":"$group","prepName":"$DEMO_TEACHER",
      "lessonType":"Практика","auditoryName":"$room","startWeekNum":1,"endWeekNum":18}"""
  val first = subjects.indices.map { index ->
    val odd = lesson(subjects[index], 201 + account)
    val even = lesson(subjects[(index + 1) % subjects.size], 301 + account)
    """{"coupleOdd":[$odd],"coupleEven":[$even]}"""
  }
  val second = subjects.reversed().map { subject ->
    val one = lesson("$subject п/г 1", 401)
    val two = lesson("$subject п/г 2", 402)
    """{"coupleAll":[$one,$two]}"""
  }
  val weekend = List(2) { """{"coupleAll":[]}""" }
  return """{"success":true,"groupName":"$group","weekTypeList":[],"weekDayList":$headers,
    "coupleList":[{"Num":1,"Description":"08:30–10:00"},{"Num":2,"Description":"10:10–11:40"}],
    "table":[${first + weekend},${second + weekend}]}"""
}
