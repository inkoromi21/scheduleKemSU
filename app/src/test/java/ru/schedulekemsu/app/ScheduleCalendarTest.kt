package ru.schedulekemsu.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

internal class ScheduleCalendarTest {
    private fun json(source: String) = Json.decodeFromString<JsonObject>(source)

    private fun day(year: Int, month: Int, day: Int): Int =
        LocalDate.of(year, month, day).toEpochDay().toInt()

    private fun info(
        weekNum: String = "17",
        weekType: String = "нечётная",
        currentDate: String = "16.12.2026",
        currentDay: String = "Среда",
        currentDayNum: String = "3",
        startOfWeek: String = "14.12.2026",
        endOfWeek: String = "20.12.2026",
        success: String = "true"
    ) = """
        {"success":$success,"currentDay":{
            "weekNum":$weekNum,"weekType":"$weekType","currentDate":"$currentDate",
            "currentDay":"$currentDay","currentDayNum":$currentDayNum,
            "startOfWeek":"$startOfWeek","endOfWeek":"$endOfWeek"
        }}
    """.trimIndent()

    @Test
    fun weekdayAnchorConfirmsWeekNumberAndParity() {
        val parsed = parseCurrentDayInfo(json(info()))
        val wednesday = day(2026, 12, 16)

        assertEquals(ObservedAcademicWeek(wednesday, 17, Week.ODD), parsed)
        assertEquals(
            ObservedAcademicWeek(day(2026, 12, 14), 17, Week.ODD),
            academicWeekForDay(day(2026, 12, 14), parsed)
        )
        assertEquals(
            ObservedAcademicWeek(day(2026, 12, 18), 17, Week.ODD),
            academicWeekForDay(day(2026, 12, 18), parsed)
        )
        assertEquals(17, parseCurrentDayInfo(json(info(weekNum = "\"17\"")))?.number)
    }

    @Test
    fun weekTransitionChangesWeekNumberAndParity() {
        val parsed = parseCurrentDayInfo(json(info()))

        assertEquals(
            ObservedAcademicWeek(day(2026, 12, 20), 17, Week.ODD),
            academicWeekForDay(day(2026, 12, 20), parsed)
        )
        assertEquals(
            ObservedAcademicWeek(day(2026, 12, 21), 18, Week.EVEN),
            academicWeekForDay(day(2026, 12, 21), parsed)
        )
        assertEquals(
            ObservedAcademicWeek(day(2026, 12, 13), 16, Week.EVEN),
            academicWeekForDay(day(2026, 12, 13), parsed)
        )
        assertEquals(
            ObservedAcademicWeek(day(2026, 12, 28), 19, Week.ODD),
            academicWeekForDay(day(2026, 12, 28), parsed)
        )
    }

    @Test
    fun sundayResponseBindsUpcomingWeekNumberToStartOfWeek() {
        val parsed = parseCurrentDayInfo(json(info(
            currentDate = "20.12.2026",
            currentDay = "Воскресенье",
            currentDayNum = "7",
            startOfWeek = "21.12.2026",
            endOfWeek = "27.12.2026"
        )))

        assertEquals(ObservedAcademicWeek(day(2026, 12, 21), 17, Week.ODD), parsed)
        assertEquals(
            ObservedAcademicWeek(day(2026, 12, 20), 16, Week.EVEN),
            academicWeekForDay(day(2026, 12, 20), parsed)
        )
        assertEquals(
            ObservedAcademicWeek(day(2026, 12, 21), 17, Week.ODD),
            academicWeekForDay(day(2026, 12, 21), parsed)
        )
    }

    @Test
    fun realSundayResponseMapsDecember20ToWeek16EvenAndNextWeekToWeek17Odd() {
        val parsed = parseCurrentDayInfo(json("""
            {"success":true,"currentDay":{
                "weekNum":17,"weekType":"нечетная","currentDate":"20.12.2026",
                "currentDay":"Воскресенье","currentDayNum":7,
                "startOfWeek":"21.12.2026","endOfWeek":"27.12.2026"
            }}
        """.trimIndent()))

        assertEquals(ObservedAcademicWeek(day(2026, 12, 21), 17, Week.ODD), parsed)
        assertEquals(
            ObservedAcademicWeek(day(2026, 12, 20), 16, Week.EVEN),
            academicWeekForDay(day(2026, 12, 20), parsed)
        )
        for (dayOfWeek in 21..27) {
            assertEquals(
                ObservedAcademicWeek(day(2026, 12, dayOfWeek), 17, Week.ODD),
                academicWeekForDay(day(2026, 12, dayOfWeek), parsed)
            )
        }
    }

    @Test
    fun invalidCurrentDayInfoIsRejected() {
        val invalid = listOf(
            info(success = "false"),
            """{"success":true}""",
            info(weekNum = "0"),
            info(weekNum = "\"abc\""),
            info(weekType = "неизвестная"),
            info(weekType = "чётная"),
            info(currentDate = "31.02.2026"),
            info(currentDate = "2026-12-16"),
            info(currentDayNum = "4"),
            info(currentDay = "Четверг"),
            info(startOfWeek = "15.12.2026"),
            info(endOfWeek = "21.12.2026"),
            info(currentDate = "21.12.2026", currentDay = "Понедельник", currentDayNum = "1"),
            info(
                currentDate = "20.12.2026", currentDay = "Воскресенье", currentDayNum = "7",
                startOfWeek = "28.12.2026", endOfWeek = "03.01.2027"
            ),
            info(
                currentDate = "19.12.2026", currentDay = "Суббота", currentDayNum = "6",
                startOfWeek = "21.12.2026", endOfWeek = "27.12.2026"
            ),
            """{"success":true,"currentDay":{"weekNum":17,"weekType":"нечётная",
                "currentDate":"16.12.2026","currentDay":"Среда","currentDayNum":3,
                "startOfWeek":"14.12.2026"}}"""
        )

        for (source in invalid) {
            assertNull(source, parseCurrentDayInfo(json(source)))
        }
    }

    @Test
    fun confirmedPeriodBoundsLimitCalendarWithoutLessonWeekLimit() {
        val anchor = checkNotNull(parseCurrentDayInfo(json(info())))
        val weeks = (1..17).toList()
        val period = checkNotNull(
            academicPeriod("weeks:${weeks.joinToString(",")}", day(2026, 12, 16), 17, weeks)
        )

        assertEquals(day(2026, 8, 24), period.firstDay)
        assertEquals(day(2026, 12, 20), period.lastDay)
        assertEquals(
            ObservedAcademicWeek(day(2026, 8, 24), 1, Week.ODD),
            academicWeekForDay(period.firstDay, anchor, period)
        )
        assertEquals(
            ObservedAcademicWeek(day(2026, 12, 20), 17, Week.ODD),
            academicWeekForDay(period.lastDay, anchor, period)
        )
        assertNull(academicWeekForDay(period.firstDay - 1, anchor, period))
        assertNull(academicWeekForDay(period.lastDay + 1, anchor, period))

    val lesson = Lesson(
      1,
      "08:30–10:00",
      Week.ODD,
      "Математика",
      weeks = WeekRange.Bounded(1, 9),
    )
    assertEquals(9, (lesson.weeks as WeekRange.Bounded).last)
        assertEquals(17, academicWeekForDay(period.lastDay, anchor, period)?.number)

        val firstWeekAnchor = ObservedAcademicWeek(day(2026, 8, 24), 1, Week.ODD)
        assertNull(academicWeekForDay(day(2026, 8, 17), firstWeekAnchor))
    }
}
