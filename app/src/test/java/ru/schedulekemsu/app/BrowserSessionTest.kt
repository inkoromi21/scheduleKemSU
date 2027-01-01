package ru.schedulekemsu.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.domain.calendar.dayDataOn
import ru.schedulekemsu.app.domain.calendar.tableOn
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.domain.model.EiosAuthPhase
import ru.schedulekemsu.app.presentation.schedule.ScheduleDayRequest
import ru.schedulekemsu.app.presentation.schedule.ScheduleDisplay
import ru.schedulekemsu.app.presentation.schedule.ScheduleVisit
import ru.schedulekemsu.app.presentation.schedule.loading.readOpeningCache
import ru.schedulekemsu.app.presentation.schedule.withDayResult
import ru.schedulekemsu.app.presentation.schedule.withOpenedSchedule

internal class BrowserSessionTest : EiosApiTestSupport() {
  @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
  @Test
  fun accountTypeKeepsStoredEnumNamesAndSerialDescriptor() {
    val serializer = AccountType.serializer()
    assertEquals("ru.schedulekemsu.app.AccountType", serializer.descriptor.serialName)
    for (role in AccountType.entries) {
      val stored = "\"" + role.name + "\""
      assertEquals(stored, Json.encodeToString(serializer, role))
      assertEquals(role, Json.decodeFromString(serializer, stored))
    }
  }

  private val schedule = "/api/schedule/integration/shedule"
  private val groupSchedule = "/api/schedule/integration/groupSchedule"
  private val prepScheduleById = "/api/schedule/integration/prepScheduleById"
  private val teacherList2 = "/api/schedule/integration/teacherList2"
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
      if (path == teacherList2) {
        assertEquals("prepFio=", request.url.encodedQuery)
      } else {
        assertTrue(request.url.encodedQuery.isEmpty())
      }
      assertEquals(
        if (path.startsWith(auth)) {
          "POST"
        } else {
          "GET"
        },
        request.method
      )
      when (path) {
        auth + "auth" -> request.reply(
          200,
          """{"twoFactorAuthEnabled":true}""",
          setCookies = listOf("challenge=test; Path=/; Secure")
        )

        auth + "auth-by-code" -> {
          assertEquals("challenge=test", request.header("Cookie"))
          assertEquals(
            Json.parseToJsonElement(
              """{"login":"test","code":"012345","lifetime":"3m"}"""
            ),
            Json.parseToJsonElement(checkNotNull(request.body).decodeToString())
          )
          request.reply(
            200,
            """{"accessToken":"a","refreshToken":"r"}""",
            setCookies = cookies("a", "r")
          )
        }

        profile -> request.reply(200, """{"userInfo":{"userType":"обучающийся"}}""")

        schedule -> if (paths.count { it == schedule } == 1) {
          assertTrue(request.header("Cookie").orEmpty().contains("accessToken=a"))
          request.reply(401, """{"message":"jwt expired"}""")
        } else {
          assertTrue(request.header("Cookie").orEmpty().contains("accessToken=b"))
          request.reply(200, matrix)
        }

        calendar -> request.reply(
          200,
          """{"success":true,"currentDay":{
                    "weekNum":17,"weekType":"нечётная","currentDate":"16.12.2026",
                    "currentDay":"Среда","currentDayNum":3,
                    "startOfWeek":"14.12.2026","endOfWeek":"20.12.2026"}}"""
        )

        teacherList2 -> request.reply(
          200,
          """{"teacherList":[{"prepId":3,"fio":"Иванов Иван Иванович"}]}""",
        )

        auth + "refresh-token" -> {
          assertEquals("""{"useCookies":true}""", request.body?.decodeToString())
          assertTrue(request.header("Cookie").orEmpty().contains("refreshToken=r"))
          request.reply(200, """{"success":true}""", setCookies = cookies("b", "s"))
        }

        auth + "clear-tokens" -> {
          assertTrue(request.header("Cookie").orEmpty().contains("refreshToken=s"))
          request.reply(503, "{}")
        }

        else -> error("Unexpected route")
      }
    }
    val clock = FakeNetworkClock(1_797_397_200_000L) // 16.12.2026, 12:00 в Кемерове
    val original = scheduleRepositoryTestGraph(api, clock = clock)
    assertNull(original.authRepository.login("test", "fixture"))
    val saved = original.authRepository.confirm("test", "012345")
    assertEquals(AccountType.STUDENT, saved.role)
    val restored = scheduleRepositoryTestGraph(api, clock = clock)
    restored.authRepository.session = saved
    restored.authRepository.ensureSessionReady()
    val table = restored.ownScheduleRepository.refreshSchedules(null).single()
    assertTrue(table.snapshot.personal)
    val day = kemerovoDay(clock.epochMillis())
    val period = AcademicPeriod("cached", day - 10, day + 10, day)
    assertSame(table, table.tableOn(day, period))
    assertNull(table.tableOn(day + 7, period))
    assertEquals("G", table.choice.name)
    assertEquals(
      listOf(Choice(3, "Иванов Иван Иванович", ScheduleKind.TEACHER)),
      restored.directoryRepository.catalog(Catalog.TEACHERS),
    )
    val lesson = table.snapshot.table().days.single().lessons.single()
    assertEquals("101", lesson.room)
    assertEquals("T", lesson.teacherName)
    assertEquals(Week.ODD, lesson.week)
    assertEquals("b", restored.authRepository.session?.access)
    restored.authRepository.logout()
    assertNull(restored.authRepository.session)
    assertEquals(
      listOf(
        auth + "auth",
        auth + "auth-by-code",
        profile,
        schedule,
        auth + "refresh-token",
        schedule,
        calendar,
        teacherList2,
        auth + "clear-tokens",
      ),
      paths,
    )
  }

  @Test
  fun browserRefreshRejectsMissingSuccessFlagWithoutPersisting() = runBlocking {
    val requests = mutableListOf<String>()
    val api = testApi(browser = true) { request ->
      requests += request.url.encodedPath
      when (request.url.encodedPath) {
        schedule -> request.reply(401, """{"message":"jwt expired"}""")

        auth + "refresh-token" -> request.reply(
          200,
          """{"accessToken":"b","refreshToken":"s"}""",
          setCookies = cookies("b", "s"),
        )

        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    var saved = 0
    val manager = EiosSessionManager(api) { saved++ }
    val original = Session("test", "a", "r", null, cookies = cookies("a", "r"))
    manager.session = original
    val error = runCatching { manager.read(schedule, emptyMap()) }.exceptionOrNull()
    assertTrue(error is EiosRefreshFailure)
    assertTrue(error?.cause is EiosInvalidResponse)
    assertEquals(0, saved)
    assertSame(original, manager.session)
    assertFalse(manager.authorization.value.phase.waitsForUser)
    assertEquals(listOf(schedule, auth + "refresh-token"), requests)
  }

  @Test
  fun browserTeacherCatalogInvalidPayloadFailsWithTypedErrorAndKeepsSession() = runBlocking {
    val api = testApi(browser = true) { request ->
      assertEquals(teacherList2, request.url.encodedPath)
      assertEquals("prepFio=", request.url.encodedQuery)
      request.reply(200, """{"success":true}""")
    }
    val graph = scheduleRepositoryTestGraph(api)
    val original = Session("test", "a", "r", null, cookies = cookies("a", "r"))
    graph.authRepository.session = original
    val failure = runCatching {
      graph.directoryRepository.catalog(Catalog.TEACHERS)
    }.exceptionOrNull()
    assertTrue(failure is SerializationException || failure is EiosInvalidResponse)
    assertEquals(original.login, graph.authRepository.session?.login)
    assertEquals(original.access, graph.authRepository.session?.access)
    assertEquals(original.refresh, graph.authRepository.session?.refresh)
    assertEquals(EiosAuthPhase.READY, graph.authRepository.authorization.value.phase)
  }

  @Test
  fun trimmedJwtExpiredMessageTriggersRefreshConsistently() = runBlocking {
    val paths = mutableListOf<String>()
    val api = testApi(browser = true) { request ->
      paths += request.url.encodedPath
      when (request.url.encodedPath) {
        schedule -> if (paths.count { it == schedule } == 1) {
          request.reply(401, """{"message":" jwt expired "}""")
        } else {
          assertTrue(request.header("Cookie").orEmpty().contains("accessToken=b"))
          request.reply(200, matrix)
        }

        auth + "refresh-token" -> request.reply(
          200,
          """{"success":true}""",
          setCookies = cookies("b", "s"),
        )

        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val manager = EiosSessionManager(api) {}
    manager.session = Session("test", "a", "r", null, cookies = cookies("a", "r"))
    val reply = manager.read(schedule, emptyMap())
    assertEquals("G", reply.text("groupName"))
    assertEquals("b", manager.session?.access)
    assertEquals(listOf(schedule, auth + "refresh-token", schedule), paths)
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
        assertTrue(
          runCatching {
            manager.read(schedule, emptyMap())
          }.exceptionOrNull() is EiosSessionUnavailable
        )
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

  private fun currentDayInfo(day: Int): String {
    val dayNumber = weekdayIndex(day) + 1
    val dayName = listOf(
      "Понедельник",
      "Вторник",
      "Среда",
      "Четверг",
      "Пятница",
      "Суббота",
      "Воскресенье"
    )[dayNumber - 1]
    val monday = mondayOf(day)
    return """{"success":true,"currentDay":{
            "weekNum":10,"weekType":"чётная",
            "currentDate":"${formatScheduleDay(day, "dd.MM.yyyy")}",
            "currentDay":"$dayName","currentDayNum":$dayNumber,
            "startOfWeek":"${formatScheduleDay(monday, "dd.MM.yyyy")}",
            "endOfWeek":"${formatScheduleDay(monday + 6, "dd.MM.yyyy")}"}}"""
  }

  private val groupMatrix = """{"success":true,"groupName":"ПИ-251","weekTypeList":[],
        "weekDayList":[{"DayNum":1,"DayName":"Понедельник"}],
        "coupleList":[{"Num":1,"Description":"08:30–10:00"}],
        "table":[[{"coupleAll":[{"DiscName":"Математика","PrepName":"Иванов",
        "AuditoryName":"201","lessonType":"Лекция","minWeekNum":1,"maxWeekNum":15}],
        "coupleEven":[],"coupleOdd":[]}]]}"""

  private val teacherMatrix = """{"success":true,
        "weekDayList":[{"DayNum":1,"DayName":"Понедельник"}],
        "coupleList":[{"Num":1,"Description":"08:30–10:00"}],
        "table":[[{"coupleAll":[{"discName":"Информатика","auditoryName":"105",
        "lessonType":"Практика","groupName":"ПИ-251","startWeekNum":1,"endWeekNum":20}],
        "coupleEven":[],"coupleOdd":[]}]]}"""

  @Test
  fun malformedGroupRefreshDoesNotTriggerRecoveryOrAutomaticReplay() = runBlocking {
    var calls = 0
    val today = kemerovoDay()
    val api = testApi(browser = true) { request ->
      when (request.url.encodedPath) {
        groupSchedule -> request.reply(
          200,
          if (++calls == 2) {
"""{"groupName":"Test"}"""
          } else {
            groupMatrix
          }
        )

        calendar -> request.reply(200, currentDayInfo(today))

        else -> error("Unexpected request")
      }
    }
    val graph = scheduleRepositoryTestGraph(api)
    graph.authRepository.session = Session("test", "a", "r", null, cookies = cookies("a", "r"))
    val choice = Choice(42, "ПИ-251", ScheduleKind.GROUP)
    suspend fun load() = graph.externalScheduleRepository.loadRequestedSchedule(
      choice,
      knownPersonal = false,
      selectedDay = mondayOf(today)
    )
    val cached = load()
    val error = runCatching { load() }.exceptionOrNull() as Exception
    val failure = error.failureFor(
      FailedOperation.GROUP,
      true,
      graph.authRepository.authorization.value.phase
    )
    assertEquals(NetworkFailureKind.INVALID_RESPONSE, failure.category)
    assertNull(failure.recovery)
    assertTrue(failure.cached)
    assertEquals(2, calls)
    assertEquals(cached.days, load().days)
    assertEquals(3, calls)
  }

  @Test
  fun failedLocalReadStillAllowsNetworkDayAndClearsVisitWarning() = runBlocking {
    val today = kemerovoDay()
    val api = testApi(browser = true) { request ->
      when (request.url.encodedPath) {
        groupSchedule -> request.reply(200, groupMatrix)
        calendar -> request.reply(200, currentDayInfo(today))
        else -> error("Unexpected route")
      }
    }
    val graph = scheduleRepositoryTestGraph(api)
    graph.authRepository.session = Session("test", "a", "r", null, cookies = cookies("a", "r"))
    val choice = Choice(42, "ПИ-251", ScheduleKind.GROUP)
    val day = mondayOf(today) + 21
    val screen = MutableStateFlow(
      ScheduleDisplay(hasSession = true).withAccount(graph.authRepository.currentAccount())
        .withOpenedSchedule(null, ScheduleVisit(1, day, choice)),
    )
    screen.readOpeningCache({ true }) { throw java.io.IOException() }
    assertNotNull(screen.value.scheduleVisit?.cacheReadWarning)
    assertTrue(screen.value.needsEnsureForDay(day))
    val table = graph.externalScheduleRepository.loadRequestedSchedule(
      choice,
      knownPersonal = false,
      selectedDay = day
    )
    assertNotNull(table.dayDataOn(day, LocalAcademicCalendar(null, table.observedWeeks())))
    val restored = screen.value.copy(
      schedule = table
    ).withDayResult(ScheduleDayRequest(choice.key, mondayOf(day)), null)
    assertNull(restored.scheduleVisit?.cacheReadWarning)
  }

  @Test
  fun initialGroupScheduleOutsideCurrentWeekLoadsMatrixAndSwitchesLocally() = runBlocking {
    val requests = mutableListOf<Pair<String, String>>()
    val today = kemerovoDay()
    val api = testApi(browser = true) { request ->
      requests += request.url.encodedPath to request.url.encodedQuery
      when (request.url.encodedPath) {
        groupSchedule -> request.reply(200, groupMatrix)
        calendar -> request.reply(200, currentDayInfo(today))
        else -> error("Unexpected route ${request.url.encodedPath}")
      }
    }
    val graph = scheduleRepositoryTestGraph(api)
    graph.authRepository.session = Session("test", "a", "r", null, cookies = cookies("a", "r"))
    val selected = mondayOf(today) + 21
    val table = graph.externalScheduleRepository.loadRequestedSchedule(
      Choice(42, "ПИ-251", ScheduleKind.GROUP),
      knownPersonal = false,
      selectedDay = selected
    )

    assertEquals(listOf(groupSchedule to "groupId=42", calendar to ""), requests)
    assertEquals(today, table.snapshot.referenceDay)
    assertEquals(mondayOf(today), table.snapshot.firstDay)
    assertEquals(mondayOf(today) + 6, table.snapshot.lastDay)
    assertEquals("browser:${mondayOf(today)}", table.snapshot.storedPeriodKey)

    val local = LocalAcademicCalendar(null, table.observedWeeks())
    val selectedData = table.dayDataOn(selected, local)
    assertNotNull(selectedData)
    assertEquals(13, selectedData?.weekNumber)
    assertEquals(Week.ODD, selectedData?.parity)
    assertEquals(listOf("Математика"), selectedData?.lessons?.map(Lesson::subject))

    val nextData = table.dayDataOn(selected + 7, local)
    assertNotNull(nextData)
    assertEquals(14, nextData?.weekNumber)
    assertEquals(Week.EVEN, nextData?.parity)
    assertEquals(listOf("Математика"), nextData?.lessons?.map(Lesson::subject))
    assertEquals(2, requests.size)
  }

  @Test
  fun initialTeacherScheduleOutsideCurrentWeekLoadsMatrixAndSwitchesLocally() = runBlocking {
    val requests = mutableListOf<Pair<String, String>>()
    val today = kemerovoDay()
    val api = testApi(browser = true) { request ->
      requests += request.url.encodedPath to request.url.encodedQuery
      when (request.url.encodedPath) {
        prepScheduleById -> request.reply(200, teacherMatrix)
        calendar -> request.reply(200, currentDayInfo(today))
        else -> error("Unexpected route ${request.url.encodedPath}")
      }
    }
    val graph = scheduleRepositoryTestGraph(api)
    graph.authRepository.session = Session("test", "a", "r", null, cookies = cookies("a", "r"))
    val selected = mondayOf(today) + 21
    val table = graph.externalScheduleRepository.loadRequestedSchedule(
      Choice(17, "Иванов", ScheduleKind.TEACHER),
      knownPersonal = false,
      selectedDay = selected
    )

    assertEquals(listOf(prepScheduleById to "prepId=17", calendar to ""), requests)
    assertEquals(today, table.snapshot.referenceDay)
    assertEquals(mondayOf(today), table.snapshot.firstDay)
    assertEquals(mondayOf(today) + 6, table.snapshot.lastDay)
    assertEquals("browser:${mondayOf(today)}", table.snapshot.storedPeriodKey)

    val local = LocalAcademicCalendar(null, table.observedWeeks())
    val selectedData = table.dayDataOn(selected, local)
    assertNotNull(selectedData)
    assertEquals(13, selectedData?.weekNumber)
    assertEquals(Week.ODD, selectedData?.parity)
    assertEquals(listOf("Информатика"), selectedData?.lessons?.map(Lesson::subject))

    val nextData = table.dayDataOn(selected + 7, local)
    assertNotNull(nextData)
    assertEquals(14, nextData?.weekNumber)
    assertEquals(Week.EVEN, nextData?.parity)
    assertEquals(listOf("Информатика"), nextData?.lessons?.map(Lesson::subject))
    assertEquals(2, requests.size)
  }

  @Test
  fun browserWeeklyPreloadMakesNoNetworkRequests() = runBlocking {
    var requests = 0
    val api = testApi(browser = true) {
      requests++
      it.reply(200, "{}")
    }
    val graph = scheduleRepositoryTestGraph(api)
    graph.authRepository.session = Session("test", "a", "r", null, cookies = cookies("a", "r"))

    val semester = graph.semesterSynchronizer.loadMissingSemester(
      Choice(42, "ПИ-251", ScheduleKind.GROUP),
      cached = null,
      preferredDay = mondayOf(kemerovoDay()) + 7
    )

    assertTrue(api.browser)
    assertTrue(semester.tables.isEmpty())
    assertFalse(semester.complete)
    assertEquals(0, requests)
  }

  @Test
  fun simultaneousReadersShareOnlyEquivalentRequestsAndWaiterCanCancel() = runBlocking {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val queries = java.util.concurrent.ConcurrentLinkedQueue<String>()
    val today = kemerovoDay()
    val api = testApi(browser = true) { request ->
      when (request.url.encodedPath) {
        groupSchedule -> {
          queries.add(request.url.encodedQuery)
          entered.complete(Unit)
          release.await()
          request.reply(200, groupMatrix)
        }

        calendar -> request.reply(200, currentDayInfo(today))

        else -> error("Unexpected route")
      }
    }
    val graph = scheduleRepositoryTestGraph(api)
    graph.authRepository.session = Session("test", "a", "r", null, cookies = cookies("a", "r"))
    suspend fun load(id: Int) = graph.externalScheduleRepository.loadRequestedSchedule(
      Choice(id, "ПИ-251", ScheduleKind.GROUP),
      knownPersonal = false,
      selectedDay = mondayOf(today)
    )
    withTimeout(10_000) {
      val first = async { load(42) }
      entered.await()
      val cancelled = async(start = CoroutineStart.UNDISPATCHED) { load(42) }
      val waiting = async(start = CoroutineStart.UNDISPATCHED) { load(42) }
      cancelled.cancelAndJoin()
      val other = async(start = CoroutineStart.UNDISPATCHED) { load(43) }
      release.complete(Unit)
      assertEquals(first.await().days, waiting.await().days)
      assertEquals(43, other.await().choice.id)
      assertEquals(listOf("groupId=42", "groupId=43"), queries.toList())
      assertEquals(42, load(42).choice.id)
      assertEquals(listOf("groupId=42", "groupId=43", "groupId=42"), queries.toList())
    }
  }
}
