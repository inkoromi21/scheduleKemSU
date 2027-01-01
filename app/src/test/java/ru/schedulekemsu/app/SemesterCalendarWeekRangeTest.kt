package ru.schedulekemsu.app

import java.time.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.domain.calendar.academicWeekForDay
import ru.schedulekemsu.app.domain.calendar.dayDataOn
import ru.schedulekemsu.app.domain.calendar.lessonsOn
import ru.schedulekemsu.app.domain.calendar.localDayDataOn
import ru.schedulekemsu.app.domain.calendar.localLessonsOn

internal class SemesterCalendarWeekRangeTest {
  private fun json(source: String): JsonObject = Json.decodeFromString(source)

  private fun epochDay(year: Int, month: Int, dayOfMonth: Int): Int =
    LocalDate.of(year, month, dayOfMonth).toEpochDay().toInt()

  private val week1Monday = epochDay(2026, 8, 24)
  private val week17Wednesday = epochDay(2026, 12, 16)
  private val anchor = ObservedAcademicWeek(week17Wednesday, 17, Week.ODD)
  private val semesterWeeks = (1..17).toList()
  private val period = checkNotNull(
    academicPeriod(
      key = "weeks:${semesterWeeks.joinToString(",")}",
      day = week17Wednesday,
      week = 17,
      weeks = semesterWeeks,
    ),
  )
  private val calendar = LocalAcademicCalendar(period, mapOf(week17Wednesday to anchor))

  private fun dayInWeek(weekNumber: Int, weekdayOffset: Int = 0): Int =
    week1Monday + (weekNumber - 1) * 7 + weekdayOffset

  private fun browserGroupBody(lessonsJson: String): JsonObject = json(
    """
    {
      "success": true,
      "groupName": "ПИ-251",
      "weekTypeList": [],
      "weekDayList": [
        {"DayNum": 1, "DayName": "Понедельник"},
        {"DayNum": 2, "DayName": "Вторник"}
      ],
      "coupleList": [{"Num": 1, "Description": "08:30–10:00"}],
      "table": [[
        $lessonsJson,
        {"coupleAll": [], "coupleEven": [], "coupleOdd": []}
      ]]
    }
    """.trimIndent(),
  )

  private fun browserTeacherBody(lessonsJson: String): JsonObject = json(
    """
    {
      "success": true,
      "weekDayList": [
        {"DayNum": 1, "DayName": "Понедельник"},
        {"DayNum": 2, "DayName": "Вторник"}
      ],
      "coupleList": [{"Num": 1, "Description": "08:30–10:00"}],
      "table": [[
        $lessonsJson,
        {"coupleAll": [], "coupleEven": [], "coupleOdd": []}
      ]]
    }
    """.trimIndent(),
  )

  private fun browserSnapshot(
    body: JsonObject,
    kind: ScheduleKind = ScheduleKind.GROUP,
    referenceDay: Int = dayInWeek(3),
    referenceWeek: Int? = 3,
    week: Week? = Week.ODD,
  ): ScheduleSnapshot = ScheduleSnapshot(
    id = 42,
    name = if (kind == ScheduleKind.GROUP) {
      "ПИ-251"
    } else {
      "Иванов И. И."
    },
    kind = kind,
    week = week,
    body = body,
    savedAt = "2026-09-07T10:00:00.000",
    personal = kind == ScheduleKind.GROUP,
    referenceDay = referenceDay,
    referenceWeek = referenceWeek,
    firstDay = mondayOf(referenceDay),
    lastDay = mondayOf(referenceDay) + 6,
    storedPeriodKey = "browser:${mondayOf(referenceDay)}",
  )

  @Test
  fun parseWeekRangeClassifiesValidAllWeeksBoundedAndInvalidCases() {
    assertEquals(
      WeekRange.AllWeeks,
      parseWeekRange(json("{}"), "minWeekNum", "maxWeekNum"),
    )
    assertEquals(
      WeekRange.AllWeeks,
      parseWeekRange(
        json("""{"minWeekNum": null, "maxWeekNum": null}"""),
        "minWeekNum",
        "maxWeekNum",
      ),
    )
    assertEquals(
      WeekRange.Bounded(1, 16),
      parseWeekRange(
        json("""{"minWeekNum": 1, "maxWeekNum": 16}"""),
        "minWeekNum",
        "maxWeekNum",
      ),
    )
    assertEquals(
      WeekRange.Bounded(5, 5),
      parseWeekRange(
        json("""{"startWeekNum": 5, "endWeekNum": 5}"""),
        "startWeekNum",
        "endWeekNum",
      ),
    )

    val invalidPayloads = listOf(
      """{"minWeekNum": 0, "maxWeekNum": 16}""",
      """{"minWeekNum": -1, "maxWeekNum": 16}""",
      """{"minWeekNum": 10, "maxWeekNum": 5}""",
      """{"minWeekNum": 5, "maxWeekNum": null}""",
      """{"minWeekNum": null, "maxWeekNum": 5}""",
      """{"minWeekNum": 5}""",
      """{"maxWeekNum": 5}""",
      """{"minWeekNum": "1", "maxWeekNum": "16"}""",
      """{"minWeekNum": "abc", "maxWeekNum": "def"}""",
      """{"minWeekNum": true, "maxWeekNum": false}""",
      """{"minWeekNum": 1.5, "maxWeekNum": 16.0}""",
      """{"minWeekNum": [], "maxWeekNum": {}}""",
      """{"minWeekNum": 1, "maxWeekNum": "16"}""",
      """{"minWeekNum": 999999999999, "maxWeekNum": 16}""",
    )
    for (payload in invalidPayloads) {
      assertEquals(
        "Expected Invalid for $payload",
        WeekRange.Invalid,
        parseWeekRange(json(payload), "minWeekNum", "maxWeekNum"),
      )
    }
  }

  @Test
  fun parseWeekRangeWorksAcrossGroupTeacherAndRoomParsers() {
    val groupBody = json(
      """
      {
        "success": true,
        "result": {
          "WeekList": [{"DayNum": 1, "DayName": "Понедельник"}],
          "CoupleList": [{"Num": 1, "Description": "08:30–10:00"}],
          "Table": {
            "weekDay1": {
              "coupleAll1": [
                {"DiscName": "Без границ"},
                {"DiscName": "Валидный", "minWeekNum": 1, "maxWeekNum": 16},
                {"DiscName": "Нулевая", "minWeekNum": 0, "maxWeekNum": 16},
                {"DiscName": "Обратный", "minWeekNum": 10, "maxWeekNum": 5},
                {"DiscName": "Без конца", "minWeekNum": 5, "maxWeekNum": null}
              ],
              "coupleOdd1": [],
              "coupleEven1": []
            }
          }
        }
      }
      """.trimIndent(),
    )
    val groupLessons = groupSchedule(groupBody).single().lessons.associate {
      it.subject to it.weeks
    }
    assertEquals(WeekRange.AllWeeks, groupLessons["Без границ"])
    assertEquals(WeekRange.Bounded(1, 16), groupLessons["Валидный"])
    assertEquals(WeekRange.Invalid, groupLessons["Нулевая"])
    assertEquals(WeekRange.Invalid, groupLessons["Обратный"])
    assertEquals(WeekRange.Invalid, groupLessons["Без конца"])

    val teacherBody = json(
      """
      {
        "success": true,
        "result": {
          "prepScheduleTable": [{
            "weekDay": {"DayNum": 1, "DayName": "Понедельник"},
            "ceilList": [{
              "couple": {"Num": 1, "Description": "08:30–10:00"},
              "ceil": {
                "uneven": [
                  {"discName": "Весь семестр", "startWeekNum": null, "endWeekNum": null},
                  {"discName": "Диапазон", "startWeekNum": 1, "endWeekNum": 16},
                  {"discName": "Отрицательный", "startWeekNum": -1, "endWeekNum": 16},
                  {"discName": "Без начала", "startWeekNum": null, "endWeekNum": 5},
                  {"discName": "Строковый тип", "startWeekNum": "1", "endWeekNum": "16"}
                ],
                "even": []
              }
            }]
          }]
        }
      }
      """.trimIndent(),
    )
    val teacherLessons = teacherSchedule(teacherBody).single().lessons.associate {
      it.subject to it.weeks
    }
    assertEquals(WeekRange.AllWeeks, teacherLessons["Весь семестр"])
    assertEquals(WeekRange.Bounded(1, 16), teacherLessons["Диапазон"])
    assertEquals(WeekRange.Invalid, teacherLessons["Отрицательный"])
    assertEquals(WeekRange.Invalid, teacherLessons["Без начала"])
    assertEquals(WeekRange.Invalid, teacherLessons["Строковый тип"])

    val browserTeacher = browserTeacherBody(
      """
      {
        "coupleAll": [
          {"discName": "Обычная", "startWeekNum": 1, "endWeekNum": 16},
          {"discName": "Повреждённая", "startWeekNum": 10, "endWeekNum": 5}
        ],
        "coupleOdd": [],
        "coupleEven": []
      }
      """.trimIndent(),
    )
    val browserTeacherLessons = browserTeacherSchedule(browserTeacher).first().lessons.associate {
      it.subject to it.weeks
    }
    assertEquals(WeekRange.Bounded(1, 16), browserTeacherLessons["Обычная"])
    assertEquals(WeekRange.Invalid, browserTeacherLessons["Повреждённая"])
  }

  @Test
  fun invalidRangesNeverShowOnAnyWeekIncludingUnknownWeekFallback() {
    val body = browserGroupBody(
      """
      {
        "coupleAll": [
          {"DiscName": "Все недели", "minWeekNum": null, "maxWeekNum": null},
          {"DiscName": "Семестр 1..16", "minWeekNum": 1, "maxWeekNum": 16},
          {"DiscName": "Нулевой 0..16", "minWeekNum": 0, "maxWeekNum": 16},
          {"DiscName": "Минус -1..16", "minWeekNum": -1, "maxWeekNum": 16},
          {"DiscName": "Обратный 10..5", "minWeekNum": 10, "maxWeekNum": 5},
          {"DiscName": "Только начало 5..null", "minWeekNum": 5, "maxWeekNum": null},
          {"DiscName": "Только конец null..5", "minWeekNum": null, "maxWeekNum": 5},
          {"DiscName": "Некорректный тип", "minWeekNum": "bad", "maxWeekNum": true}
        ],
        "coupleOdd": [],
        "coupleEven": []
      }
      """.trimIndent(),
    )
    val table = browserSnapshot(body).table()

    for (weekNumber in 1..16) {
      val subjects = table.dayDataOn(dayInWeek(weekNumber), calendar)?.lessons?.map(Lesson::subject)
      assertEquals(listOf("Все недели", "Семестр 1..16"), subjects)
    }

    val week17Subjects = table.dayDataOn(dayInWeek(17), calendar)?.lessons?.map(Lesson::subject)
    assertEquals(listOf("Все недели"), week17Subjects)

    val unnumberedTable = browserSnapshot(
      body = body,
      referenceDay = dayInWeek(3),
      referenceWeek = null,
      week = null,
    ).table()
    // Unknown week number with bounded lessons cannot be confirmed as complete or empty.
    assertNull(
      unnumberedTable.dayDataOn(dayInWeek(3), LocalAcademicCalendar(null, emptyMap())),
    )
    // Tuesday in the same unnumbered matrix has zero lessons, so it stays a confirmed empty day.
    val emptyCalendar = LocalAcademicCalendar(null, emptyMap())
    assertEquals(
      emptyList<Lesson>(),
      unnumberedTable.lessonsOn(dayInWeek(3, weekdayOffset = 1), emptyCalendar),
    )
  }

  @Test
  fun boundedRangeBoundariesParityAndWeekTransitionsAreConsistent() {
    val body = browserGroupBody(
      """
      {
        "coupleAll": [
          {"DiscName": "Курс 3..6", "minWeekNum": 3, "maxWeekNum": 6}
        ],
        "coupleOdd": [
          {"DiscName": "Нечётная 1..5", "minWeekNum": 1, "maxWeekNum": 5}
        ],
        "coupleEven": [
          {"DiscName": "Чётная 2..6", "minWeekNum": 2, "maxWeekNum": 6}
        ]
      }
      """.trimIndent(),
    )
    val table = browserSnapshot(body).table()

    // Week 1 (odd): first week of odd lesson, bounded 3..6 has not started yet.
    assertEquals(
      listOf("Нечётная 1..5"),
      table.lessonsOn(dayInWeek(1), calendar)?.map(Lesson::subject),
    )
    // Week 2 (even): first week of even lesson, bounded 3..6 still has not started.
    assertEquals(
      listOf("Чётная 2..6"),
      table.lessonsOn(dayInWeek(2), calendar)?.map(Lesson::subject),
    )
    // Week 3 (odd): first week of 3..6 + odd lesson.
    assertEquals(
      listOf("Курс 3..6", "Нечётная 1..5"),
      table.lessonsOn(dayInWeek(3), calendar)?.map(Lesson::subject),
    )
    // Week 5 (odd): last week of odd lesson.
    assertEquals(
      listOf("Курс 3..6", "Нечётная 1..5"),
      table.lessonsOn(dayInWeek(5), calendar)?.map(Lesson::subject),
    )
    // Transition from Sunday of week 5 (odd) to Monday of week 6 (even).
    val week5Sunday = dayInWeek(5, weekdayOffset = 6)
    val week6Monday = dayInWeek(6, weekdayOffset = 0)
    val week5SundayData = table.dayDataOn(week5Sunday, calendar)
    val week6MondayData = table.dayDataOn(week6Monday, calendar)
    assertEquals(5, week5SundayData?.weekNumber)
    assertEquals(Week.ODD, week5SundayData?.parity)
    assertEquals(emptyList<Lesson>(), week5SundayData?.lessons)
    assertEquals(6, week6MondayData?.weekNumber)
    assertEquals(Week.EVEN, week6MondayData?.parity)
    assertEquals(listOf("Курс 3..6", "Чётная 2..6"), week6MondayData?.lessons?.map(Lesson::subject))

    // Week 7 (odd): all bounded lessons have finished -> confirmed empty day, NOT null.
    val week7Data = table.dayDataOn(dayInWeek(7), calendar)
    assertNotNull(week7Data)
    assertEquals(7, week7Data?.weekNumber)
    assertEquals(Week.ODD, week7Data?.parity)
    assertEquals(emptyList<Lesson>(), week7Data?.lessons)
  }

  @Test
  fun distinguishesConfirmedEmptyDayFromInsufficientCalendarCoverage() {
    val body = browserGroupBody(
      """
      {
        "coupleAll": [
          {"DiscName": "Завершённая", "minWeekNum": 1, "maxWeekNum": 4},
          {"DiscName": "Сломанная", "minWeekNum": 20, "maxWeekNum": 5}
        ],
        "coupleOdd": [],
        "coupleEven": []
      }
      """.trimIndent(),
    )
    val table = browserSnapshot(
      body = body,
      referenceDay = dayInWeek(3),
      referenceWeek = 3,
      week = Week.ODD,
    ).table()

    // Week 5 has a finished lesson plus a corrupted lesson -> NOT falsely reported as empty day.
    assertNull(table.dayDataOn(dayInWeek(5), calendar))
    // Tuesday (day 2) has no corrupted lessons -> confirmed empty day inside period.
    val emptyWeek5Tuesday = table.dayDataOn(dayInWeek(5, weekdayOffset = 1), calendar)
    assertNotNull(emptyWeek5Tuesday)
    assertEquals(emptyList<Lesson>(), emptyWeek5Tuesday?.lessons)

    // Dates outside confirmed period coverage return null.
    assertNull(table.dayDataOn(period.firstDay - 1, calendar))
    assertNull(table.dayDataOn(period.lastDay + 1, calendar))

    // Without period, invalid range (20..5) must NOT extend explicitLastLessonWeek beyond week 4.
    val week3Day = dayInWeek(3)
    val localOnly = LocalAcademicCalendar(
      period = null,
      observedWeeks = mapOf(week3Day to ObservedAcademicWeek(week3Day, 3, Week.ODD)),
    )
    assertEquals(
      listOf("Завершённая"),
      table.localLessonsOn(dayInWeek(4), localOnly)?.map(Lesson::subject),
    )
    assertNull(table.localDayDataOn(dayInWeek(5), localOnly))
    assertNull(table.localDayDataOn(dayInWeek(20), localOnly))

    // Contradictory parity on anchor is rejected uniformly across academicWeekForDay and dayDataOn.
    val contradictoryAnchor = ObservedAcademicWeek(week3Day, 3, Week.EVEN)
    assertNull(academicWeekForDay(week3Day, contradictoryAnchor))
    val contradictoryCalendar = LocalAcademicCalendar(
      period = period,
      observedWeeks = mapOf(week3Day to contradictoryAnchor),
    )
    assertNull(table.dayDataOn(week3Day, contradictoryCalendar))

    // Invalid non-positive week numbers in academicPeriod are rejected.
    assertNull(academicPeriod("bad", dayInWeek(1), 0, listOf(0, 1, 2)))
    assertNull(academicPeriod("bad", dayInWeek(1), 1, listOf(0, 1, 2)))
  }

  @Test
  fun legacyCachedJsonSnapshotDecodesAndAppliesNewWeekRangeSemantics() {
    val rawBody = browserGroupBody(
      """
      {
        "coupleAll": [
          {"DiscName": "Без ограничений"},
          {"DiscName": "Границы 1..16", "minWeekNum": 1, "maxWeekNum": 16},
          {"DiscName": "Повреждённый кэш", "minWeekNum": 10, "maxWeekNum": 5}
        ],
        "coupleOdd": [],
        "coupleEven": []
      }
      """.trimIndent(),
    )
    // Legacy ScheduleSnapshot JSON format without newer optional fields.
    val legacyJson = """
      [{
        "id": 42,
        "name": "ПИ-251",
        "kind": "group",
        "week": "odd",
        "body": $rawBody,
        "savedAt": "2026-09-07T10:00:00.000",
        "personal": true,
        "referenceDay": ${dayInWeek(3)},
        "referenceWeek": 3
      }]
    """.trimIndent()

    val restored = decodeScheduleCache(legacyJson).values.single()
    val lessonsBySubject = restored.days.first().lessons.associate { it.subject to it.weeks }
    assertEquals(WeekRange.AllWeeks, lessonsBySubject["Без ограничений"])
    assertEquals(WeekRange.Bounded(1, 16), lessonsBySubject["Границы 1..16"])
    assertEquals(WeekRange.Invalid, lessonsBySubject["Повреждённый кэш"])

    val displayed = restored.lessonsOn(dayInWeek(3), calendar)?.map(Lesson::subject)
    assertEquals(listOf("Без ограничений", "Границы 1..16"), displayed)
  }

  @Test
  fun weekRangeStoredBoundsRoundTripAndHandleLegacyNullBounds() {
    assertEquals(null to null, WeekRange.AllWeeks.storedBounds())
    assertEquals(WeekRange.AllWeeks, WeekRange.fromStoredBounds(null, null))

    assertEquals(1 to 16, WeekRange.Bounded(1, 16).storedBounds())
    assertEquals(WeekRange.Bounded(1, 16), WeekRange.fromStoredBounds(1, 16))

    val invalidStored = WeekRange.Invalid.storedBounds()
    assertEquals(
      WeekRange.Invalid,
      WeekRange.fromStoredBounds(invalidStored.first, invalidStored.second),
    )
    assertEquals(WeekRange.Invalid, WeekRange.fromStoredBounds(0, 16))
    assertEquals(WeekRange.Invalid, WeekRange.fromStoredBounds(-1, 16))
    assertEquals(WeekRange.Invalid, WeekRange.fromStoredBounds(10, 5))
    assertEquals(WeekRange.Invalid, WeekRange.fromStoredBounds(5, null))
    assertEquals(WeekRange.Invalid, WeekRange.fromStoredBounds(null, 5))

    assertTrue(WeekRange.AllWeeks.matchesWeek(1))
    assertTrue(WeekRange.AllWeeks.matchesWeek(null))
    assertFalse(WeekRange.AllWeeks.matchesWeek(0))
    assertTrue(WeekRange.Bounded(1, 16).matchesWeek(1))
    assertTrue(WeekRange.Bounded(1, 16).matchesWeek(16))
    assertFalse(WeekRange.Bounded(1, 16).matchesWeek(17))
    assertFalse(WeekRange.Bounded(1, 16).matchesWeek(null))
    assertFalse(WeekRange.Invalid.matchesWeek(1))
    assertFalse(WeekRange.Invalid.matchesWeek(null))
  }
}
