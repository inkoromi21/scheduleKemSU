package ru.schedulekemsu.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

internal class BrowserCalendarTest : EiosApiTestSupport() {
    private val schedule = "/api/schedule/integration/shedule"
    private val calendar = "/api/schedule/integration/currentDayInfo"

    // Synthetic integration cell. Only the envelope has been seen in a browser.
    private val matrix = """{"success":true,"groupName":"G","weekTypeList":[],
        "weekDayList":[{"DayNum":1,"DayName":"Пн"}],"coupleList":[{"Num":1,"Description":"08:00"}],
        "table":[[{"coupleOdd":[{"discName":"Тест п/г 1","prepName":"T","auditoryName":"101"}]}]]}"""

    private fun browserSession() = Session(
        "test", "a", "r", null, accountType = AccountType.STUDENT,
        cookies = listOf(
            "accessToken=a; Path=/; Secure; HttpOnly",
            "refreshToken=r; Path=/; Secure; HttpOnly"
        )
    )

    private fun currentDayInfo(day: Int): String {
        val monday = mondayOf(day)
        val dayNum = weekdayIndex(day) + 1
        val dayName = listOf(
            "Понедельник", "Вторник", "Среда", "Четверг", "Пятница", "Суббота", "Воскресенье"
        )[dayNum - 1]
        return """{"success":true,"currentDay":{
            "weekNum":17,"weekType":"нечётная",
            "currentDate":"${formatScheduleDay(day, "dd.MM.yyyy")}",
            "currentDay":"$dayName","currentDayNum":$dayNum,
            "startOfWeek":"${formatScheduleDay(monday, "dd.MM.yyyy")}",
            "endOfWeek":"${formatScheduleDay(monday + 6, "dd.MM.yyyy")}"}}"""
    }

    private val sundayResponse = """{"success":true,"currentDay":{
        "weekNum":17,"weekType":"нечетная","currentDate":"20.12.2026",
        "currentDay":"Воскресенье","currentDayNum":7,
        "startOfWeek":"21.12.2026","endOfWeek":"27.12.2026"}}"""

    @Test
    fun confirmedCalendarResponseBindsBrowserSnapshot() = runBlocking {
        val today = kemerovoDay()
        val paths = mutableListOf<String>()
        val api = testApi(browser = true) { request ->
            val path = request.url.encodedPath
            paths += path
            assertTrue(request.url.encodedQuery.isEmpty())
            when (path) {
                schedule -> request.reply(200, matrix)
                calendar -> request.reply(200, currentDayInfo(today))
                else -> error("Unexpected route: $path")
            }
        }
        val repo = scheduleRepository(api)
        repo.session = browserSession()
        val table = repo.refreshSchedules(null).single()

        assertEquals(listOf(schedule, calendar), paths)
        assertEquals(today, table.snapshot.referenceDay)
        assertEquals(17, table.snapshot.referenceWeek)
        assertEquals(Week.ODD, table.snapshot.week)
        assertEquals(mondayOf(today), table.snapshot.firstDay)
        assertEquals(mondayOf(today) + 6, table.snapshot.lastDay)
        assertEquals(ObservedAcademicWeek(today, 17, Week.ODD), table.observedWeeks()[today])
    }

    @Test
    fun sundayCalendarBindsUpcomingWeekToStartOfWeek() = runBlocking {
        val today = kemerovoDay()
        val anchor = ObservedAcademicWeek(LocalDate.of(2026, 12, 21).toEpochDay().toInt(), 17, Week.ODD)
        val expected = academicWeekForDay(today, anchor)
        val paths = mutableListOf<String>()
        val api = testApi(browser = true) { request ->
            val path = request.url.encodedPath
            paths += path
            when (path) {
                schedule -> request.reply(200, matrix)
                calendar -> request.reply(200, sundayResponse)
                else -> error("Unexpected route: $path")
            }
        }
        val repo = scheduleRepository(api)
        repo.session = browserSession()
        val table = repo.refreshSchedules(null).single()

        assertEquals(listOf(schedule, calendar), paths)
        assertEquals(today, table.snapshot.referenceDay)
        assertEquals(expected?.number, table.snapshot.referenceWeek)
        assertEquals(expected?.parity, table.snapshot.week)
        if (expected != null) {
            assertEquals(
                ObservedAcademicWeek(today, expected.number, expected.parity),
                table.observedWeeks()[today]
            )
        } else {
            assertTrue(table.observedWeeks().isEmpty())
        }
        assertTrue(table.days.isNotEmpty())
    }

    @Test
    fun unavailableCalendarStillLoadsScheduleWithoutFalseWeek() = runBlocking {
        for (status in listOf(404, 503)) {
            val paths = mutableListOf<String>()
            val api = testApi(browser = true) { request ->
                val path = request.url.encodedPath
                paths += path
                when (path) {
                    schedule -> request.reply(200, matrix)
                    calendar -> request.reply(status, "{}")
                    else -> error("Unexpected route: $path")
                }
            }
            val repo = scheduleRepository(api)
            repo.session = browserSession()
            val table = repo.refreshSchedules(null).single()

            assertEquals(listOf(schedule, calendar), paths)
            assertEquals(kemerovoDay(), table.snapshot.referenceDay)
            assertNull(table.snapshot.referenceWeek)
            assertNull(table.snapshot.week)
            assertTrue(table.observedWeeks().isEmpty())
            assertTrue(table.days.isNotEmpty())
        }
    }
}
