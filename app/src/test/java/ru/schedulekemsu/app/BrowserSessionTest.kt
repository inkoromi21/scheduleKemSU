package ru.schedulekemsu.app

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

internal class BrowserSessionTest : EiosApiTestSupport() {
    private val schedule = "/api/schedule/integration/shedule"
    private val calendar = "/api/schedule/integration/currentDayInfo"
    private val profile = "/api/person-area-user-info"
    private val auth = "/api/security/auth/"
    private fun cookies(access: String, refresh: String) = listOf(
        "accessToken=$access; Path=/; Secure; HttpOnly",
        "refreshToken=$refresh; Path=/; Secure; HttpOnly"
    )

    // Synthetic integration cells. Only the envelope has been seen in a browser.
    private val matrix = """{"success":true,"groupName":"G","weekTypeList":[],
        "weekDayList":[{"DayNum":1,"DayName":"Пн"}],"coupleList":[{"Num":1,"Description":"08:00"}],
        "table":[[{"coupleOdd":[{"discName":"Тест п/г 1","prepName":"T","auditoryName":"101"}]}]]}"""

    @Test
    fun challengeRestoreRefreshOwnScheduleAndLogout() = runBlocking {
        val paths = mutableListOf<String>()
        val api = testApi(browser = true) { request ->
            val path = request.url.encodedPath
            paths += path
            assertNull(request.header("x-access-token"))
            assertNull(request.header("Origin"))
            assertNull(request.header("Referer"))
            assertTrue(request.url.encodedQuery.isEmpty())
            assertEquals(if (path.startsWith(auth)) "POST" else "GET", request.method)
            when (path) {
                auth + "auth" -> request.reply(200, """{"twoFactorAuthEnabled":true}""",
                    setCookies = listOf("challenge=test; Path=/; Secure"))
                auth + "auth-by-code" -> {
                    assertEquals("challenge=test", request.header("Cookie"))
                    assertEquals(Json.parseToJsonElement("""{"login":"test","code":"012345","lifetime":"3m"}"""),
                        Json.parseToJsonElement(checkNotNull(request.body).decodeToString()))
                    request.reply(200, """{"accessToken":"a","refreshToken":"r"}""", setCookies = cookies("a", "r"))
                }
                profile -> request.reply(200, """{"userInfo":{"userType":"обучающийся"}}""")
                schedule -> if (paths.count { it == schedule } == 1) {
                    assertTrue(request.header("Cookie").orEmpty().contains("accessToken=a"))
                    request.reply(401, """{"message":"jwt expired"}""")
                } else {
                    assertTrue(request.header("Cookie").orEmpty().contains("accessToken=b"))
                    request.reply(200, matrix)
                }
                calendar -> request.reply(200, """{"success":true,"currentDay":{
                    "weekNum":17,"weekType":"нечётная","currentDate":"16.12.2026",
                    "currentDay":"Среда","currentDayNum":3,
                    "startOfWeek":"14.12.2026","endOfWeek":"20.12.2026"}}""")
                auth + "refresh-token" -> {
                    assertEquals("""{"useCookies":true}""", request.body?.decodeToString())
                    assertTrue(request.header("Cookie").orEmpty().contains("refreshToken=r"))
                    request.reply(200, """{"accessToken":"b","refreshToken":"s"}""", setCookies = cookies("b", "s"))
                }
                auth + "clear-tokens" -> {
                    assertTrue(request.header("Cookie").orEmpty().contains("refreshToken=s"))
                    request.reply(503, "{}")
                }
                else -> error("Unexpected route")
            }
        }
        val original = ScheduleRepository(api)
        assertNull(original.login("test", "fixture"))
        val saved = original.confirm("test", "012345", "fixture")
        assertEquals(AccountType.STUDENT, saved.role)
        val restored = ScheduleRepository(api)
        restored.session = saved
        restored.restoreSession()
        val table = restored.refreshSchedules(null).single()
        assertTrue(table.snapshot.personal)
        val day = kemerovoDay()
        val period = AcademicPeriod("cached", day - 10, day + 10, day)
        assertSame(table, table.tableOn(day, period))
        assertNull(table.tableOn(day + 7, period))
        assertEquals("G", table.choice.name)
        assertTrue(runCatching { restored.catalog(Catalog.TEACHERS) }.isFailure)
        val lesson = table.snapshot.table().days.single().lessons.single()
        assertEquals("101", lesson.room)
        assertEquals("T", lesson.teacherName)
        assertEquals(Week.ODD, lesson.week)
        assertEquals("b", restored.session?.access)
        restored.logout()
        assertNull(restored.session)
        assertEquals(listOf(auth + "auth", auth + "auth-by-code", profile, schedule,
            auth + "refresh-token", schedule, calendar, auth + "clear-tokens"), paths)
    }

    @Test
    fun forbiddenStopsSubsequentReadsAndDoesNotTriggerRefresh() = runBlocking {
        val paths = mutableListOf<String>()
        val api = testApi(browser = true) {
            paths += it.url.encodedPath
            it.reply(403, """{"success":false,"message":"Нет доступа"}""")
        }
        val manager = EiosSessionManager(api) {}
        manager.session = Session("test", "a", "r", null, cookies = cookies("a", "r"))
        for (path in listOf(schedule, profile, schedule)) {
            val failure = runCatching { manager.read(path, emptyMap()) }.exceptionOrNull()
            assertEquals(403, (failure as EiosError).http?.status)
        }
        assertEquals(listOf(schedule), paths)
    }

    @Test
    fun accessDenialInJsonAndNonExpiredUnauthorizedStopTheSession() = runBlocking {
        for (status in listOf(200, 401)) {
            var count = 0
            val api = testApi(browser = true) {
                count++
                it.reply(status, """{"success":false,"message":"Нет доступа"}""")
            }
            val manager = EiosSessionManager(api) {}
            manager.session = Session("test", "a", "r", null, cookies = cookies("a", "r"))
            repeat(2) {
                assertTrue(runCatching { manager.read(schedule, emptyMap()) }.exceptionOrNull() is EiosSessionUnavailable)
            }
            assertEquals(1, count)
        }
    }

    @Test
    fun browserRejectsTokensWithoutMatchingServerCookiesBeforeProtectedReads() = runBlocking {
        var count = 0
        val api = testApi(browser = true) {
            count++
            it.reply(200, """{"accessToken":"a","refreshToken":"r"}""")
        }
        val manager = EiosSessionManager(api) {}
        val failure = runCatching { manager.login("test", "fixture") }.exceptionOrNull()
        assertTrue(failure is EiosInvalidResponse)
        assertNull(manager.session)
        assertEquals(1, count)
    }

    @Test
    fun unknownCellsCannotBecomeEmptyDays() {
        val invalid = matrix.replace("coupleOdd", "unknown")
        assertThrows(SerializationException::class.java) {
            browserGroupSchedule(Json.parseToJsonElement(invalid).jsonObject)
        }
    }
}
