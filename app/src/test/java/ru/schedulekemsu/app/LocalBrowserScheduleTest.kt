package ru.schedulekemsu.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

internal class LocalBrowserScheduleTest {
    private fun json(source: String) = Json.decodeFromString<JsonObject>(source)

    private fun day(year: Int, month: Int, day: Int): Int =
        LocalDate.of(year, month, day).toEpochDay().toInt()

    private val wednesday = day(2026, 12, 16)
    private val anchor = ObservedAcademicWeek(wednesday, 17, Week.ODD)
    private val weeks = (1..17).toList()
    private val period = checkNotNull(
        academicPeriod("weeks:${weeks.joinToString(",")}", wednesday, 17, weeks)
    )
    private val calendar = LocalAcademicCalendar(period, mapOf(wednesday to anchor))
    private val week3Monday = period.firstDay + 14

    private fun groupBody() = json("""
        {"success":true,"groupName":"ПИ-251","weekTypeList":[],
         "weekDayList":[{"DayNum":1,"DayName":"Понедельник"},{"DayNum":2,"DayName":"Вторник"}],
         "coupleList":[{"Num":1,"Description":"08:30–10:00"}],
         "table":[[
           {"coupleAll":[{"DiscName":"Математика","PrepName":"Иванов","AuditoryName":"201",
              "lessonType":"Лекция","minWeekNum":1,"maxWeekNum":15}],
            "coupleEven":[{"DiscName":"Физика","PrepName":"Сидоров","AuditoryName":"301",
              "lessonType":"Лекция","minWeekNum":2,"maxWeekNum":10}],
            "coupleOdd":[{"DiscName":"История","PrepName":"Орлов","AuditoryName":"105",
              "lessonType":"Семинар","minWeekNum":5,"maxWeekNum":9}]},
           {"coupleAll":[],"coupleEven":[],"coupleOdd":[]}
         ]]}
    """.trimIndent())

    private fun teacherBody() = json("""
        {"success":true,
         "weekDayList":[{"DayNum":1,"DayName":"Понедельник"},{"DayNum":2,"DayName":"Вторник"}],
         "coupleList":[{"Num":1,"Description":"08:30–10:00"}],
         "table":[[
           {"coupleAll":[{"discName":"Информатика","auditoryName":"105","lessonType":"Практика",
              "groupName":"ПИ-251","startWeekNum":1,"endWeekNum":8}],
            "coupleEven":[],"coupleOdd":[]},
           {"coupleAll":[],"coupleEven":[],"coupleOdd":[]}
         ]]}
    """.trimIndent())

    private fun browserSnapshot(
        kind: ScheduleKind = ScheduleKind.GROUP,
        name: String = "ПИ-251",
        body: JsonObject = groupBody(),
        personal: Boolean = true,
        referenceDay: Int = week3Monday,
        referenceWeek: Int? = 3,
        week: Week? = Week.ODD,
        semesterId: Int? = null
    ) = ScheduleSnapshot(
        id = 42, name = name, kind = kind, week = week, body = body,
        savedAt = "2026-09-07T10:00:00.000", personal = personal,
        referenceDay = referenceDay, referenceWeek = referenceWeek,
        firstDay = mondayOf(referenceDay), lastDay = mondayOf(referenceDay) + 6,
        storedPeriodKey = "browser:${mondayOf(referenceDay)}", semesterId = semesterId
    )

    @Test
    fun localScheduleUsesSavedBrowserMatrixAcrossConfirmedWeeks() {
        val table = browserSnapshot().table()
        val week4 = period.firstDay + 21
        val week5 = period.firstDay + 28
        val week11 = period.firstDay + 70
        val week16 = period.firstDay + 105

        assertEquals(
            listOf("Математика", "Физика"),
            table.localLessonsOn(week4, calendar)?.map(Lesson::subject)
        )
        assertEquals(
            listOf("Математика", "Физика"),
            table.lessonsOn(week4, calendar)?.map(Lesson::subject)
        )
        assertEquals(
            listOf("Математика", "История"),
            table.localLessonsOn(week5, calendar)?.map(Lesson::subject)
        )
        assertEquals(
            listOf("Математика"),
            table.localLessonsOn(week11, calendar)?.map(Lesson::subject)
        )
        assertEquals(emptyList<String>(), table.localLessonsOn(week16, calendar)?.map(Lesson::subject))
        assertEquals(emptyList<String>(), table.localLessonsOn(week4 + 1, calendar)?.map(Lesson::subject))
    }

    @Test
    fun localScheduleCalculatesOtherWeeksWithoutAcademicPeriod() {
        val table = browserSnapshot().table()
        val noPeriod = LocalAcademicCalendar(null, mapOf(wednesday to anchor))
        val week4 = period.firstDay + 21
        val week5 = period.firstDay + 28
        val week11 = period.firstDay + 70
        val week16 = period.firstDay + 105

        assertEquals(
            listOf("Математика", "Физика"),
            table.localLessonsOn(week4, noPeriod)?.map(Lesson::subject)
        )
        assertEquals(
            listOf("Математика", "История"),
            table.localLessonsOn(week5, noPeriod)?.map(Lesson::subject)
        )
        assertEquals(
            listOf("Математика"),
            table.localLessonsOn(week11, noPeriod)?.map(Lesson::subject)
        )
        assertEquals(emptyList<String>(), table.localLessonsOn(week16, noPeriod)?.map(Lesson::subject))
        assertEquals(emptyList<String>(), table.localLessonsOn(week4 + 1, noPeriod)?.map(Lesson::subject))
    }

    @Test
    fun localScheduleCoverageEndsAtConfirmedOrExplicitLastWeekWithoutPeriod() {
        val noPeriod = LocalAcademicCalendar(null, mapOf(wednesday to anchor))
        val table = browserSnapshot().table()

        assertNull(table.localLessonsOn(period.firstDay - 1, noPeriod))
        assertNull(table.localLessonsOn(period.firstDay + 119, noPeriod))

        val extendedBody = json(groupBody().toString().replace("\"maxWeekNum\":15", "\"maxWeekNum\":20"))
        val extended = browserSnapshot(body = extendedBody).table()
        assertEquals(
            listOf("Математика"),
            extended.localLessonsOn(period.firstDay + 119, noPeriod)?.map(Lesson::subject)
        )
        assertEquals(
            listOf("Математика"),
            extended.localLessonsOn(period.firstDay + 126, noPeriod)?.map(Lesson::subject)
        )
        assertNull(extended.localLessonsOn(period.firstDay + 140, noPeriod))
    }

    @Test
    fun localScheduleRejectsIncompatibleCalendarBindingWithoutPeriod() {
        val table = browserSnapshot().table()
        val week4 = period.firstDay + 21
        val week1Monday = mondayOf(wednesday)

        val reset = LocalAcademicCalendar(
            null, mapOf(wednesday to ObservedAcademicWeek(wednesday, 1, Week.ODD))
        )
        assertNull(table.localLessonsOn(week1Monday, reset))

        val renumbered = LocalAcademicCalendar(
            null, mapOf(wednesday to ObservedAcademicWeek(wednesday, 18, Week.EVEN))
        )
        assertNull(table.localLessonsOn(week4, renumbered))

        val wrongParity = LocalAcademicCalendar(
            null, mapOf(wednesday to ObservedAcademicWeek(wednesday, 17, Week.EVEN))
        )
        assertNull(table.localLessonsOn(week4, wrongParity))

        val sunday = day(2026, 12, 20)
        val nextMonday = day(2026, 12, 21)
        val incompatibleSunday = LocalAcademicCalendar(
            null, mapOf(nextMonday to ObservedAcademicWeek(nextMonday, 18, Week.EVEN))
        )
        val sundayTable = browserSnapshot(
            referenceDay = sunday, referenceWeek = 16, week = Week.EVEN
        ).table()
        assertNull(sundayTable.localLessonsOn(sunday, incompatibleSunday))
    }

    @Test
    fun sundayCleanInstallCalendarSwitchesWeeksLocally() {
        val sunday = day(2026, 12, 20)
        val nextMonday = day(2026, 12, 21)
        val sundayAnchor = ObservedAcademicWeek(nextMonday, 17, Week.ODD)
        val sundayCalendar = LocalAcademicCalendar(
            null,
            mapOf(
                nextMonday to sundayAnchor,
                sunday to checkNotNull(academicWeekForDay(sunday, sundayAnchor))
            )
        )
        val table = browserSnapshot(
            referenceDay = sunday, referenceWeek = 16, week = Week.EVEN
        ).table()

        val sundayData = table.dayDataOn(sunday, sundayCalendar)
        assertNotNull(sundayData)
        assertEquals(16, sundayData?.weekNumber)
        assertEquals(Week.EVEN, sundayData?.parity)

        val mondayData = table.dayDataOn(nextMonday, sundayCalendar)
        assertNotNull(mondayData)
        assertEquals(17, mondayData?.weekNumber)
        assertEquals(Week.ODD, mondayData?.parity)

        val previousMonday = day(2026, 12, 14)
        val previousData = table.dayDataOn(previousMonday, sundayCalendar)
        assertNotNull(previousData)
        assertEquals(16, previousData?.weekNumber)
        assertEquals(Week.EVEN, previousData?.parity)

        val earlierWeekMonday = day(2026, 12, 7)
        val earlierData = table.dayDataOn(earlierWeekMonday, sundayCalendar)
        assertNotNull(earlierData)
        assertEquals(15, earlierData?.weekNumber)
        assertEquals(Week.ODD, earlierData?.parity)
        assertEquals(listOf("Математика"), earlierData?.lessons?.map(Lesson::subject))
    }

    @Test
    fun localScheduleUsesStoredBrowserKeyWhenRoomBodyIsEmpty() {
        val snapshot = browserSnapshot(body = JsonObject(emptyMap()))
        val table = TimeTable(
            snapshot,
            listOf(
                ScheduleDay(
                    "Понедельник",
                    listOf(
            Lesson(
              1,
              "08:30–10:00",
              Week.BOTH,
              "Математика",
              weeks = WeekRange.Bounded(1, 15),
            ),
            Lesson(
              1,
              "08:30–10:00",
              Week.EVEN,
              "Физика",
              weeks = WeekRange.Bounded(2, 10),
            )
                    ),
                    1
                ),
                ScheduleDay("Вторник", emptyList(), 2)
            )
        )
        val week4 = period.firstDay + 21
        val week5 = period.firstDay + 28

        assertEquals(0, snapshot.body.size)
        assertEquals("browser:$week3Monday", snapshot.storedPeriodKey)
        assertEquals(
            listOf("Математика", "Физика"),
            table.localLessonsOn(week4, calendar)?.map(Lesson::subject)
        )
        assertEquals(
            listOf("Математика"),
            table.localLessonsOn(week5, calendar)?.map(Lesson::subject)
        )
        assertEquals(emptyList<String>(), table.localLessonsOn(week4 + 1, calendar)?.map(Lesson::subject))
    }

    @Test
    fun localScheduleRespectsConfirmedPeriodAndRejectsAnotherSemesterMatrix() {
        val table = browserSnapshot(semesterId = 1).table()
        val semester2 = LocalAcademicCalendar(
            period.copy(key = "semester:2"), mapOf(wednesday to anchor)
        )
        val week4 = period.firstDay + 21

        assertNull(table.localLessonsOn(week4, semester2))
        assertNull(table.localLessonsOn(period.lastDay + 1, calendar))

        val oldTable = browserSnapshot(
            referenceDay = period.firstDay - 7, referenceWeek = 2, week = Week.EVEN
        ).table()
        assertNull(oldTable.localLessonsOn(week4, calendar))
    }

    @Test
    fun localScheduleSupportsPersonalGroupAndTeacherMatrices() {
        val week4 = period.firstDay + 21
        val week9 = period.firstDay + 56

        val personal = browserSnapshot(personal = true).table()
        val group = browserSnapshot(personal = false).table()
        val teacher = browserSnapshot(
            kind = ScheduleKind.TEACHER, name = "Иванов", body = teacherBody(), personal = false
        ).table()

        assertEquals(
            listOf("Математика", "Физика"),
            personal.localLessonsOn(week4, calendar)?.map(Lesson::subject)
        )
        assertEquals(
            listOf("Математика", "Физика"),
            group.localLessonsOn(week4, calendar)?.map(Lesson::subject)
        )
        assertEquals(
            listOf("Информатика"),
            teacher.localLessonsOn(week4, calendar)?.map(Lesson::subject)
        )
        assertEquals(emptyList<String>(), teacher.localLessonsOn(week9, calendar)?.map(Lesson::subject))
    }

    @Test
    fun localScheduleReturnsNullForUnknownCalendarBindingOrNonBrowserMatrix() {
        val unknown = browserSnapshot(referenceWeek = null, week = null).table()
        assertNull(unknown.localLessonsOn(week3Monday, LocalAcademicCalendar(null, emptyMap())))

        val legacyBody = json("""
            {"result":{
              "WeekList":[{"DayNum":1,"DayName":"Понедельник"}],
              "CoupleList":[{"Num":1,"Description":"08:30–10:00"}],
              "Table":{"weekDay1":{"coupleAll1":[{"DiscName":"История","PrepName":"Орлов",
                "AuditoryName":"105","lessonType":"Семинар","minWeekNum":1,"maxWeekNum":15}]}}
            }}
        """.trimIndent())
        val legacy = browserSnapshot(body = legacyBody).copy(storedPeriodKey = null).table()
        assertNull(legacy.localLessonsOn(period.firstDay + 21, calendar))
    }

    @Test
    fun unifiedDayDataSwitchesLocallyAndDistinguishesEmptyDayFromMissingCoverage() {
        val table = browserSnapshot().table()
        val week4 = period.firstDay + 21
        val week16 = period.firstDay + 105

        val populated = table.dayDataOn(week4, calendar)
        assertNotNull(populated)
        assertEquals(4, populated?.weekNumber)
        assertEquals(Week.EVEN, populated?.parity)
        assertEquals(listOf("Математика", "Физика"), populated?.lessons?.map(Lesson::subject))
        assertEquals(populated?.lessons, table.lessonsOn(week4, calendar))

        val empty = table.dayDataOn(week16, calendar)
        assertNotNull(empty)
        assertEquals(16, empty?.weekNumber)
        assertEquals(Week.EVEN, empty?.parity)
        assertEquals(emptyList<Lesson>(), empty?.lessons)
        assertEquals(empty?.lessons, table.lessonsOn(week16, calendar))

        assertNull(table.dayDataOn(period.lastDay + 1, calendar))
        assertNull(table.lessonsOn(period.lastDay + 1, calendar))
    }

    @Test
    fun unknownBindingKeepsExplicitlyLoadedWeekWithoutInventingParity() {
        val noBinding = LocalAcademicCalendar(null, emptyMap())
        val explicit = browserSnapshot(referenceWeek = null, week = null).table()
        val week3Monday = period.firstDay + 14

    // Monday has bounded and parity-dependent lessons that cannot be confirmed without week/parity.
    assertNull(explicit.dayDataOn(week3Monday, noBinding))
    assertNull(explicit.academicWeekOn(week3Monday, noBinding))
    // Tuesday is genuinely empty in the loaded matrix, so it remains a confirmed empty day.
    val emptyDay = explicit.dayDataOn(week3Monday + 1, noBinding)
    assertNotNull(emptyDay)
    assertNull(emptyDay?.weekNumber)
    assertNull(emptyDay?.parity)
    assertEquals(emptyList<Lesson>(), emptyDay?.lessons)
    assertEquals(
      ObservedAcademicWeek(week3Monday + 1, null, null),
      explicit.academicWeekOn(week3Monday + 1, noBinding),
    )
    assertNull(explicit.dayDataOn(week3Monday + 7, noBinding))
    }

    @Test
    fun confirmedCalendarSuppliesWeekLabelAndLegacyMatrixStaysReadable() {
        val table = browserSnapshot().table()
        val week3Monday = period.firstDay + 14
        val week4 = period.firstDay + 21

        assertEquals(ObservedAcademicWeek(week4, 4, Week.EVEN), table.academicWeekOn(week4, calendar))

        val legacy = TimeTable(
            ScheduleSnapshot(
                id = 7, name = "Room", kind = ScheduleKind.ROOM, week = null,
                body = JsonObject(emptyMap()), savedAt = "",
                referenceDay = week3Monday, firstDay = week3Monday, lastDay = week3Monday + 6
            ),
            listOf(
                ScheduleDay("Понедельник", listOf(Lesson(1, "08:30–10:00", Week.BOTH, "История")), 1)
            )
        )
        val data = legacy.dayDataOn(week3Monday, LocalAcademicCalendar(null, emptyMap()))
        assertEquals(listOf("История"), data?.lessons?.map(Lesson::subject))
        assertNull(data?.weekNumber)
        assertNull(data?.parity)
    }

    @Test
    fun partialMatrixDoesNotConfirmMissingTeachingColumnsOrAnotherSemester() {
        val table = browserSnapshot(semesterId = 1).table()
        assertEquals(emptyList<Lesson>(), table.lessonsOn(week3Monday + 1, calendar))
        assertNull(table.dayDataOn(week3Monday + 2, calendar))
        val mismatched = browserSnapshot().copy(storedPeriodKey = "browser:${week3Monday + 7}").table()
        assertNull(mismatched.dayDataOn(week3Monday, calendar))
        assertNull(table.dayDataOn(week3Monday, calendar.copy(period = period.copy(key = "semester:2"))))
    }

    @Test
    fun conflictingNumbersAndParityCannotFallBackToExplicitWeek() {
        val table = browserSnapshot().table()
        for (bad in listOf(
            ObservedAcademicWeek(week3Monday + 1, 5, Week.ODD),
            ObservedAcademicWeek(week3Monday + 1, 3, Week.EVEN)
        )) {
            val observations = listOf(ObservedAcademicWeek(week3Monday, 3, Week.ODD), bad, anchor)
            val conflict = LocalAcademicCalendar(period, observations.associateBy { it.day })
            assertNull(table.academicWeekOn(week3Monday, conflict))
            assertNull(table.dayDataOn(week3Monday, conflict))
        }
    }

    @Test
    fun academicYearBoundaryRequiresEvidenceForSelectedWeek() {
        val monday = day(2026, 12, 28)
        val observation = ObservedAcademicWeek(monday, 18, Week.EVEN)
        val bounded = LocalAcademicCalendar(
            AcademicPeriod("semester:1", monday - 7, monday + 13, monday), mapOf(monday to observation)
        )
        val noMatrix = TimeTable(browserSnapshot().copy(kind = ScheduleKind.ROOM, body = json("{}")), emptyList())
        for ((offset, number) in listOf(-7 to 17, 4 to 18, 7 to 19)) {
            val selected = monday + offset
            assertEquals(ObservedAcademicWeek(selected, number, if (number == 18) Week.EVEN else Week.ODD),
                noMatrix.academicWeekOn(selected, bounded))
        }
        assertNull(noMatrix.academicWeekOn(monday - 8, bounded))
        assertNull(noMatrix.academicWeekOn(monday + 14, bounded))
        assertNull(noMatrix.academicWeekOn(monday + 7, bounded.copy(period = null)))
        assertNull(noMatrix.academicWeekOn(monday, LocalAcademicCalendar(null, emptyMap())))
    }

    @Test
    fun newestCompatibleMatrixWinsOverOlderExactWeek() {
        val old = browserSnapshot().copy(receivedAt = 100).table()
        val updated = browserSnapshot(referenceDay = week3Monday + 7, referenceWeek = 4, week = Week.EVEN)
            .copy(receivedAt = 200).table().withPreviousPeriods(listOf(old))
        assertEquals(200L, updated.dayDataOn(week3Monday, calendar)?.snapshot?.receivedAt)
    }
}
