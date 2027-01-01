package ru.schedulekemsu.app

import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.data.network.StaticNetworkStatusProvider
import ru.schedulekemsu.app.domain.calendar.academicWeekOn
import ru.schedulekemsu.app.domain.calendar.dayInPeriod
import ru.schedulekemsu.app.domain.calendar.lessonsOn
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.domain.model.EiosAuthPhase
import ru.schedulekemsu.app.presentation.schedule.ScheduleDisplay
import ru.schedulekemsu.app.presentation.schedule.ScheduleSection
import ru.schedulekemsu.app.presentation.schedule.ScheduleVisit
import ru.schedulekemsu.app.presentation.search.ScheduleSearchCategory
import ru.schedulekemsu.app.presentation.search.SearchViewModel
import ru.schedulekemsu.app.presentation.search.directoryMatches

internal class ScheduleTest : EiosApiTestSupport() {
  @Test
  fun lessonProgressUsesKemerovoTimeAndTheSelectedDay() {
    val now = Instant.parse("2026-12-04T05:50:00Z").toEpochMilli()
    val day = kemerovoDay(now)
    val time = "12:20 – 13:50"

    assertEquals(1f / 3, lessonProgressAt(day, time, now) ?: -1f, 0.0001f)
    assertEquals(0f, lessonProgressAt(day, time, now - 30 * 60_000L) ?: -1f, 0f)
    assertNull(lessonProgressAt(day, time, now - 31 * 60_000L))
    assertNull(lessonProgressAt(day, time, now + 60 * 60_000L))
    assertNull(lessonProgressAt(day - 1, time, now))
    assertNull(lessonProgressAt(day, "12:70–13:50", now))
    assertNull(lessonProgressAt(day, "13:50–12:20", now))
  }

  @Test
  fun groupKeepsParityAndAllowsMissingSlots() {
    val parsed = groupSchedule(json(groupResponse.replace("coupleEven1", "unused")))
    assertEquals(listOf(Week.BOTH, Week.ODD), parsed.single().lessons.map { it.week })
    assertEquals("Математика", parsed.single().lessons.first().subject)
    assertEquals("Лекция", parsed.single().lessons.first().details)
    assertEquals("105", parsed.single().lessons.first().room)
    assertEquals(WeekRange.Bounded(3, 8), parsed.single().lessons.last().weeks)
  }

  @Test
  fun browserGroupMatrixKeepsParityRangesSubgroupsAndMultipleLessons() {
    val body =
      json(
        """
            {"success":true,"groupName":"ПИ-251","weekTypeList":[],
             "weekDayList":[{"DayNum":2,"DayName":"Вторник"},{"DayNum":1,"DayName":"Понедельник"}],
             "coupleList":[{"Num":2,"Description":"10:10–11:40"},{"Num":1,"Description":"08:30–10:00"}],
             "table":[
               [{"coupleAll":[
                    {"DiscName":"Программирование (п/г 1)","PrepName":"Иванов","AuditoryName":"201",
                     "lessonType":"Практика","minWeekNum":2,"maxWeekNum":9},
                    {"DiscName":"Программирование (п/г 2)","PrepName":"Петров","AuditoryName":"202",
                     "lessonType":"Практика","minWeekNum":4,"maxWeekNum":6}
                ],"coupleEven":[{"DiscName":"Физика","PrepName":"Сидоров","AuditoryName":"301",
                    "lessonType":"Лекция","minWeekNum":2,"maxWeekNum":10}],"coupleOdd":[]},
                {"coupleAll":[],"coupleEven":[],"coupleOdd":[{"DiscName":"История","PrepName":"Орлов",
                    "AuditoryName":"105","lessonType":"Семинар","minWeekNum":1,"maxWeekNum":15}]}],
               [{"coupleAll":[],"coupleEven":[],"coupleOdd":[]},
                {"coupleAll":[],"coupleEven":[],"coupleOdd":[]}]
             ]}
        """.trimIndent()
      )

    val days = browserGroupSchedule(body)
    assertEquals(listOf(1, 2), days.map { it.number })
    assertEquals(listOf("Понедельник", "Вторник"), days.map { it.name })
    assertEquals("История", days.first().lessons.single().subject)
    assertEquals(3, days.last().lessons.size)
    val lessons = listOf(
      "Программирование (п/г 1)",
      "Программирование (п/г 2)",
      "Физика"
    ).map { subject ->
      days.last().lessons.single { it.subject == subject }
    } + days.first().lessons
    assertEquals(listOf(Week.BOTH, Week.BOTH, Week.EVEN, Week.ODD), lessons.map { it.week })
    assertEquals(listOf(2, 2, 2, 2), lessons.map { it.number })
    assertEquals(
      listOf(
        WeekRange.Bounded(2, 9),
        WeekRange.Bounded(4, 6),
        WeekRange.Bounded(2, 10),
        WeekRange.Bounded(1, 15),
      ),
      lessons.map { it.weeks },
    )
    assertEquals("Программирование (п/г 1)", lessons[0].subject)
    assertEquals("Иванов", lessons[0].teacherName)
    assertEquals("201", lessons[0].room)
    assertEquals("Практика", lessons[0].lessonType)
    assertEquals("Практика · Иванов", lessons[0].details)
    assertEquals("Программирование (п/г 2)", lessons[1].subject)
    assertEquals("Петров", lessons[1].teacherName)
    assertEquals("Физика", lessons[2].subject)
    assertEquals("301", lessons[2].room)
    assertEquals("Лекция · Сидоров", lessons[2].details)
    assertEquals("История", lessons[3].subject)
    assertEquals("Семинар · Орлов", lessons[3].details)
    assertEquals(
      mapOf(Int.MIN_VALUE + 1 to "Подгруппа 1"),
      (lessons[0].audience as LessonAudience.Subgroups).namesById
    )
    assertEquals(
      mapOf(Int.MIN_VALUE + 2 to "Подгруппа 2"),
      (lessons[1].audience as LessonAudience.Subgroups).namesById
    )
    assertEquals(LessonAudience.Unknown, lessons[2].audience)
  }

  @Test
  fun browserTeacherMatrixKeepsParityRangesGroupsAndSameCellLessons() {
    val body =
      json(
        """
            {"success":true,
             "weekDayList":[{"DayNum":1,"DayName":"Понедельник"},{"DayNum":2,"DayName":"Вторник"}],
             "coupleList":[{"Num":1,"Description":"08:30–10:00"},{"Num":2,"Description":"10:10–11:40"}],
             "table":[
               [{"coupleId":1,"weekDayId":1,"coupleAll":[
                    {"discName":"Информатика","auditoryName":"105","lessonType":"Практика",
                     "groupName":"ПИ-251","startWeekNum":1,"endWeekNum":8},
                    {"discName":"Информатика","auditoryName":"106","lessonType":"Практика",
                     "groupName":"ПИ-252","startWeekNum":3,"endWeekNum":10}
                ],"coupleEven":[{"discName":"Физика","auditoryName":"301","lessonType":"Лекция",
                    "groupName":"ПИ-251 / ПИ-252","startWeekNum":2,"endWeekNum":6}],"coupleOdd":[]},
                {"coupleId":1,"weekDayId":2,"coupleAll":[],"coupleEven":[],"coupleOdd":[]}],
               [{"coupleId":2,"weekDayId":1,"coupleAll":[],"coupleEven":[],
                 "coupleOdd":[{"discName":"Информатика","auditoryName":"203","lessonType":"Семинар",
                    "groupName":"ПИ-251","startWeekNum":5,"endWeekNum":9}]},
                {"coupleId":2,"weekDayId":2,"coupleAll":[],"coupleEven":[],"coupleOdd":[]}]
             ]}
        """.trimIndent()
      )

    val days = browserTeacherSchedule(body)
    assertEquals(listOf(1, 2), days.map { it.number })
    assertEquals(emptyList<Lesson>(), days.last().lessons)
    val lessons = days.first().lessons
    assertEquals(listOf(1, 1, 1, 2), lessons.map { it.number })
    assertEquals(listOf(Week.BOTH, Week.BOTH, Week.EVEN, Week.ODD), lessons.map { it.week })
    assertEquals(
      listOf(
        WeekRange.Bounded(1, 8),
        WeekRange.Bounded(3, 10),
        WeekRange.Bounded(2, 6),
        WeekRange.Bounded(5, 9),
      ),
      lessons.map { it.weeks },
    )
    assertEquals(
      listOf("ПИ-251", "ПИ-252", "ПИ-251 / ПИ-252", "ПИ-251"),
      lessons.map {
        it.groupName
      }
    )
    assertEquals(listOf("105", "106", "301", "203"), lessons.map { it.room })
    assertEquals(
      listOf("Практика", "Практика", "Лекция", "Семинар"),
      lessons.map {
        it.lessonType
      }
    )
    assertEquals("ПИ-251 · Практика", lessons[0].details)
    assertEquals("ПИ-252 · Практика", lessons[1].details)
    assertEquals("ПИ-251 / ПИ-252 · Лекция", lessons[2].details)
    assertEquals("ПИ-251 · Семинар", lessons[3].details)
    assertEquals(LessonAudience.Unknown, lessons[0].audience)
  }

  @Test
  fun teacherKeepsAllLessonsInOneSlotAndOptionalDetails() {
    val parsed = teacherSchedule(json(teacherResponse.replace("\"startWeekNum\":1,", "")))
    assertEquals(listOf(Week.ODD, Week.ODD), parsed.single().lessons.map { it.week })
    assertEquals("Информатика", parsed.single().lessons.last().subject)
    assertEquals("ПИ-252", parsed.single().lessons.last().details)
  }

  @Test
  fun teacherFreeSlotsHaveTimesBeforeAndBetweenCachedLessons() {
    val day = kemerovoDay(Instant.parse("2026-12-10T05:00:00Z").toEpochMilli())
    val snapshot = ScheduleSnapshot(
      17,
      "Преподаватель",
      ScheduleKind.TEACHER,
      Week.ODD,
      JsonObject(emptyMap()),
      "2026-12-10",
      referenceDay = day
    )
    val data = ScheduleDayData(
      snapshot,
      listOf(
        Lesson(3, "11:45–13:20", Week.ODD, "Программирование"),
        Lesson(5, "15:30–17:05", Week.ODD, "Базы данных")
      ),
      null,
      Week.ODD
    )
    val occupiedSlots = setOf(3, 5)

    assertEquals(
      mapOf(
        1 to "8:00–9:35",
        2 to "9:45–11:20",
        3 to "11:45–13:20",
        4 to "13:30–15:05",
        5 to "15:30–17:05"
      ),
      data.agendaSlotTimes(day, occupiedSlots)
    )
    val withCatalogue = data.copy(
      snapshot = snapshot.copy(
        body = json(
          """
            {"result":{"prepScheduleTable":[
                {"weekDay":{"DayNum":4},"ceilList":[{"couple":{"Num":4,"Description":"13:45–15:20"}}]}
            ]}}
          """.trimIndent()
        )
      )
    )
    assertEquals("13:45–15:20", withCatalogue.agendaSlotTimes(day, occupiedSlots)[4])
  }

  @Test
  fun teacherDayCombinesGroupsOnlyForTheSameLesson() {
    val first = Lesson(
      5,
      "15:30–17:05",
      Week.ODD,
      "Философия",
      room = "7326",
      weeks = WeekRange.Bounded(1, 17),
      lessonType = "Практика",
      groupName = "ПБм-261",
    )
    val otherGroups = first.copy(
      week = Week.BOTH,
      weeks = WeekRange.Bounded(5, 10),
      groupName = "РСм-261 / ЖСм-261; пбм-261",
    )
    val differentRoom = first.copy(room = "7327", groupName = "ОПм-261")
    val differentType = first.copy(lessonType = "Лекция", groupName = "ОПм-261")
    val differentSlot = first.copy(number = 6, time = "17:15–18:50", groupName = "ОПм-261")
    val missingGroup = first.copy(groupName = null)
    val rows =
      listOf(first, otherGroups, differentRoom, differentType, differentSlot, missingGroup)

    assertEquals(
      listOf(
        first.copy(groupName = "ПБм-261, РСм-261, ЖСм-261"),
        differentRoom,
        differentType,
        differentSlot,
        missingGroup
      ),
      rows.mergeTeacherDayLessons(weekNumber = 7, parity = Week.ODD)
    )
    assertEquals(2, listOf(first, otherGroups).mergeTeacherDayLessons(null, null).size)
  }

  @Test
  fun roomKeepsPeriodAndDayIndexWhenSortingHeaders() {
    val parsed = roomSchedule(json(roomResponse))
    assertEquals(listOf("Понедельник", "Вторник"), parsed.map { it.name })
    assertEquals(
      listOf(
        Lesson(
          1,
          "08:30–10:00",
          Week.ODD,
          "Информатика",
          details = "ПИ-251",
          weeks = WeekRange.Bounded(3, 8),
          groupName = "ПИ-251",
        )
      ),
      parsed.first().lessons
    )
    assertEquals(
      listOf(
        Lesson(2, "10:10–11:40", Week.BOTH, "Математика"),
        Lesson(2, "10:10–11:40", Week.EVEN, "Физика")
      ),
      parsed.last().lessons
    )
  }

  @Test
  fun loginCatalogsAndLoadsMatchReferenceRequestOrder() = runBlocking {
    val responses = mapOf(
      EiosApi.MOBILE_LOGIN_PATH to """{"twoFactorAuthEnabled":true}""",
      "/api/auth-by-code" to """{"accessToken":"access","refreshToken":"refresh"}""",
      "/api/security/users" to """{"userType":"обучающийся"}""",
      "currentGroupList" to """{"currentGroupList":[{"groupId":42,"groupName":"ПИ-251"}]}""",
      "facultyList" to """{"result":[{"Id":8,"Faculty":"Институт цифры"}]}""",
      "groupList?facultyId=8" to """{"result":[{"Id":42,"GroupName":"ПИ-251"}]}""",
      "teacherList" to """{"teacherList":[{"prepId":17,"fio":"Тестовый преподаватель"}]}""",
      "scheduleAuditorList" to
        """{"auditorList":[{"auditoryId":23,"auditoryName":"105","auditoryBuild":"Корпус 5"}]}""",
      "currentDayInfo" to """{"currentDay":{"weekType":"Чётная","weekNum":2}}""",
      "weekList" to """{"result":[{"Id":71,"Num":1},{"Id":72,"Num":2},{"Id":73,"Num":2}]}""",
      "getGroupSheduleTable?groupId=42&semesterWeekId=72" to groupResponse,
      "prepSheduleTable?prepId=17" to teacherResponse,
      "auditorSchedule?auditoryId=23" to roomResponse
    )
    val fixture = Fixture { it.reply(200, responses[it.route] ?: error("Unexpected route")) }
    val graph = fixture.graph
    assertNull(graph.authRepository.login("tester", "fixture-password"))
    assertNull(graph.authRepository.session)
    graph.authRepository.session =
      graph.authRepository.confirm("tester", "012345")
    assertEquals("access", graph.authRepository.session?.access)
    assertFalse("\"password\"" in Json.encodeToString(graph.authRepository.session))
    assertEquals(AccountType.STUDENT, graph.authRepository.session?.role)
    val group = graph.studyRepository.loadOwnGroups().single()
    val faculty = graph.directoryRepository.catalog(Catalog.FACULTIES).single()
    assertEquals(group, graph.directoryRepository.catalog(Catalog.GROUPS, faculty.id).single())
    val teacher = graph.directoryRepository.catalog(Catalog.TEACHERS).single()
    val room = graph.directoryRepository.catalog(Catalog.ROOMS).single()
    assertEquals("105 · Корпус 5", room.name)
    assertEquals(Week.EVEN, graph.tableLoader.load(group).week)
    assertEquals(teacher, graph.tableLoader.load(teacher).choice)
    assertEquals(room, graph.tableLoader.load(room).choice)
    assertEquals(
      responses.keys.take(8) + listOf(
        "currentDayInfo",
        "weekList",
        "getGroupSheduleTable?groupId=42&semesterWeekId=72",
        "currentDayInfo",
        "prepSheduleTable?prepId=17",
        "currentDayInfo",
        "auditorSchedule?auditoryId=23"
      ),
      fixture.requests.map { it.route }
    )
    val (login, code) = fixture.requests
    val loginLifetime = "5m"
    assertEquals(
      json("""{"login":"tester","password":"fixture-password","lifetime":"$loginLifetime"}"""),
      login.json()
    )
    assertEquals(json("""{"login":"tester","code":"012345","lifetime":"5m"}"""), code.json())
    assertEquals("application/json", login.header("Content-Type"))
    assertEquals(listOf("POST", "POST"), fixture.requests.take(2).map { it.method })
    assertTrue(fixture.requests.take(2).all { it.header("x-access-token") == null })
    assertTrue(
      fixture.requests.drop(2).all {
        it.method == "GET" &&
          it.header("x-access-token") == "access"
      }
    )
    assertTrue(
      fixture.requests.all {
        it.header("User-Agent") ==
          "KemsuSchedule/3.0.0 (Android 15)"
      }
    )
  }

  @Test
  fun optionalRefreshAndEmployeeNameMatchReference() = runBlocking {
    val fixture = Fixture {
      when (it.route) {
        EiosApi.MOBILE_LOGIN_PATH -> it.reply(
          200,
          """{"accessToken":"access","userInfo":{"userType":"обучающийся"}}"""
        )

        "/api/security/users" -> it.reply(
          200,
          """{"userType":"сотрудник","firstName":" Иван ","lastName":"Иванов"}"""
        )

        else -> error("Unexpected route: ${it.route}")
      }
    }
    val session = fixture.graph.authRepository.login("tester", "password")!!
    assertEquals(AccountType.TEACHER, session.role)
    assertEquals("Иванов Иван", session.teacherName)
    assertEquals(
      listOf(EiosApi.MOBILE_LOGIN_PATH, "/api/security/users"),
      fixture.requests.map {
        it.route
      }
    )
    assertEquals("GET", fixture.requests.last().method)
    assertEquals("access", fixture.requests.last().header("x-access-token"))
    assertNull(session.refresh)
    val restored = Json.decodeFromString<Session>(Json.encodeToString(session))
    assertEquals(session.login, restored.login)
    assertEquals(session.access, restored.access)
    assertEquals(session.teacherName, restored.teacherName)
    assertEquals(AccountType.TEACHER, restored.accountType)
    assertNull(restored.refresh)
    assertFalse("\"password\"" in Json.encodeToString(restored))
    val legacy = Json.decodeFromString<Session>(
      """{"login":"tester","access":"access","refresh":null,"teacherName":null}"""
    )
    assertFalse("\"password\"" in Json.encodeToString(legacy))
    assertNull(legacy.role)
    val legacyTeacher = Json.decodeFromString<Session>(
      """{"login":"tester","access":"access","refresh":null,"teacherName":"Иванов Иван"}"""
    )
    assertEquals(AccountType.TEACHER, legacyTeacher.role)
  }

  @Test
  fun expiredTokenRefreshesOnceAndRetriesUsingRotatedToken() = runBlocking {
    val fixture = Fixture { request ->
      when {
        request.route == "/api/refresh-token" -> request.reply(
          200,
          """{"accessToken":"new","refreshToken":"rotated"}"""
        )

        request.header(
          "x-access-token"
        ) == "old" -> request.reply(401, """{"message":"jwt expired"}""")

        else -> request.reply(200, """{"currentGroupList":[]}""")
      }
    }
    fixture.graph.authRepository.session = Session("tester", "old", "refresh", null)
    assertTrue(fixture.graph.studyRepository.loadOwnGroups().isEmpty())
    assertEquals(
      listOf(
        "currentGroupList",
        "/api/refresh-token",
        "/api/security/users",
        "currentGroupList"
      ),
      fixture.requests.map { it.route }
    )
    assertEquals(
      listOf("old", "old", "new", "new"),
      fixture.requests.map {
        it.header("x-access-token")
      }
    )
    assertEquals(
      json("""{"accessToken":"old","refreshToken":"refresh"}"""),
      fixture.requests[1].json()
    )
    assertEquals("new", fixture.graph.authRepository.session?.access)
    assertEquals("rotated", fixture.graph.authRepository.session?.refresh)
  }

  @Test
  fun ordinaryUnauthorizedDoesNotRefresh() = runBlocking {
    val fixture = Fixture { it.reply(401, """{"message":"denied"}""") }
    fixture.graph.authRepository.session = Session("tester", "old", "refresh", null)
    assertEquals(
      "ЭИОС не подтвердила данные входа (HTTP 401).",
      runCatching {
        fixture.graph.studyRepository.loadOwnGroups()
      }.exceptionOrNull()?.message
    )
    assertEquals(listOf("currentGroupList"), fixture.requests.map { it.route })
    assertEquals("old", fixture.graph.authRepository.session?.access)
  }

  @Test
  fun rejectedOrMissingRefreshKeepsProfileWithoutTokens() = runBlocking {
    for (refresh in listOf(null, "refresh")) {
      val fixture = Fixture {
        if (it.route == "/api/refresh-token") {
          it.reply(403, "{}")
        } else {
          it.reply(401, """{"message":"jwt expired"}""")
        }
      }
      fixture.graph.authRepository.session = Session("tester", "old", refresh, null)
      assertEquals(
        EiosRecoveryCodeRequired().message,
        runCatching {
          fixture.graph.studyRepository.loadOwnGroups()
        }.exceptionOrNull()?.message
      )
      val retained = checkNotNull(fixture.graph.authRepository.session)
      assertEquals("tester", retained.login)
      assertNull(retained.teacherName)
      assertFalse("\"password\"" in Json.encodeToString(retained))
      assertNull(retained.role)
      assertEquals("old", retained.access)
      assertEquals(refresh, retained.refresh)
      assertFalse(retained.passwordRejected)
      assertEquals(
        EiosAuthPhase.PASSWORD_REQUIRED,
        fixture.graph.authRepository.authorization.value.phase
      )
      assertEquals(
        if (refresh == null) {
          1
        } else {
          2
        },
        fixture.requests.size
      )
      assertEquals(
        if (refresh == null) {
          listOf("currentGroupList")
        } else {
          listOf("currentGroupList", "/api/refresh-token")
        },
        fixture.requests.map { it.route }
      )
      assertTrue(fixture.savedSessions.isEmpty())
    }
  }

  @Test
  fun rejectedRefreshWaitsForUserBeforeSigningInWithSavedCredentials() = runBlocking {
    val fixture = Fixture { request ->
      when {
        request.route == "/api/refresh-token" -> request.reply(403, "{}")

        request.route == EiosApi.MOBILE_LOGIN_PATH ->
          request.reply(200, """{"accessToken":"new","refreshToken":"rotated"}""")

        request.header(
          "x-access-token"
        ) == "old" -> request.reply(401, """{"message":"jwt expired"}""")

        else -> request.reply(200, """{"currentGroupList":[]}""")
      }
    }
    fixture.graph.authRepository.session =
      Session("tester", "old", "refresh", null)
    assertTrue(
      runCatching {
        fixture.graph.studyRepository.loadOwnGroups()
      }.exceptionOrNull() is EiosRecoveryCodeRequired
    )
    assertEquals(
      listOf("currentGroupList", "/api/refresh-token"),
      fixture.requests.map {
        it.route
      }
    )
    assertTrue(fixture.graph.authRepository.reauthenticateWithPassword("secret fixture") != null)
    assertTrue(fixture.graph.studyRepository.loadOwnGroups().isEmpty())
    assertEquals(
      listOf(
        "currentGroupList",
        "/api/refresh-token",
        EiosApi.MOBILE_LOGIN_PATH,
        "/api/security/users",
        "currentGroupList"
      ),
      fixture.requests.map { it.route }
    )
    assertEquals("secret fixture", fixture.requests[2].json().text("password"))
    assertEquals("new", fixture.requests.last().header("x-access-token"))
    val persisted = fixture.savedSessions.last()
    assertEquals("rotated", persisted.refresh)
    assertFalse("\"password\"" in Json.encodeToString(persisted))
  }

  @Test
  fun startupRestoresExpiredSessionAndKeepsCredentialsOnNetworkFailure() = runBlocking {
    val expiredJwt = "e30.eyJleHAiOjF9.signature"
    var offline = true
    val fixture = Fixture {
      if (offline) {
        throw IOException()
      }
      it.reply(200, """{"accessToken":"renewed","refreshToken":"rotated"}""")
    }
    val restored = Session("tester", expiredJwt, "refresh", null, AccountType.STUDENT)
    fixture.graph.authRepository.session = restored
    assertTrue(
      runCatching {
        fixture.graph.authRepository.ensureSessionReady()
      }.exceptionOrNull() is EiosError
    )
    assertEquals(restored, fixture.graph.authRepository.session)
    assertTrue(fixture.savedSessions.isEmpty())

    offline = false
    // A new attempt is allowed only after the failed refresh's sharing window.
    assertTrue(
      runCatching {
        fixture.graph.authRepository.ensureSessionReady()
      }.exceptionOrNull() is EiosRefreshFailure
    )
    assertEquals(1, fixture.requests.size)
    fixture.clock += 30.seconds
    fixture.graph.authRepository.ensureSessionReady()
    assertEquals(
      listOf("/api/refresh-token", "/api/refresh-token"),
      fixture.requests.map {
        it.route
      }
    )
    assertEquals("renewed", fixture.savedSessions.single().access)
    assertFalse("\"password\"" in Json.encodeToString(fixture.savedSessions.single()))
    assertEquals(AccountType.STUDENT, fixture.savedSessions.single().role)
  }

  @Test
  fun profileRenewsExpiredTokenOnceAndPersistsResolvedRole() = runBlocking {
    val fixture = Fixture {
      when {
        it.route == "/api/refresh-token" -> it.reply(
          200,
          """{"accessToken":"new","refreshToken":"rotated"}"""
        )

        it.route == "/api/security/users" && it.header("x-access-token") == "old" ->
          it.reply(401, """{"message":"jwt expired"}""")

        it.route == "/api/security/users" -> it.reply(200, """{"userType":"обучающийся"}""")

        else -> error("Unexpected route: ${it.route}")
      }
    }
    fixture.graph.authRepository.session = Session("tester", "old", "refresh", null)
    fixture.graph.authRepository.ensureSessionReady()
    assertEquals(
      listOf("/api/security/users", "/api/refresh-token", "/api/security/users"),
      fixture.requests.map { it.route }
    )
    assertEquals(
      listOf("old", "old", "new"),
      fixture.requests.map {
        it.header("x-access-token")
      }
    )
    assertEquals("rotated", fixture.savedSessions.last().refresh)
    assertEquals(AccountType.STUDENT, fixture.savedSessions.last().role)
  }

  @Test
  fun startupWithoutTokensKeepsAccountIfEiosRequiresCode() = runBlocking {
    val fixture = Fixture { it.reply(200, """{"twoFactorAuthEnabled":true}""") }
    val restored = Session("tester", null, null, null)
    fixture.graph.authRepository.session = restored
    assertTrue(
      runCatching {
        fixture.graph.authRepository.ensureSessionReady()
      }.exceptionOrNull() is EiosRecoveryCodeRequired
    )
    assertTrue(fixture.requests.isEmpty())
    assertNull(fixture.graph.authRepository.reauthenticateWithPassword("secret fixture"))
    assertEquals(listOf(EiosApi.MOBILE_LOGIN_PATH), fixture.requests.map { it.route })
    assertEquals(restored, fixture.graph.authRepository.session)
    assertTrue(fixture.savedSessions.isEmpty())
  }

  @Test
  fun groupFallsBackToFirstWeekIfCurrentDayFails() = runBlocking {
    val fixture = Fixture {
      when (it.route) {
        "currentDayInfo" -> it.reply(501, "{}")

        // Unavailable endpoint without an API-wide overload.
        "weekList" -> it.reply(200, """{"result":[{"Id":71,"Num":1},{"Id":72,"Num":2}]}""")

        "getGroupSheduleTable?groupId=42&semesterWeekId=71" -> it.reply(200, groupResponse)

        else -> error("Unexpected route")
      }
    }
    fixture.graph.authRepository.session = Session("tester", "access", null, null)
    assertNull(fixture.graph.tableLoader.load(Choice(42, "ПИ-251", ScheduleKind.GROUP)).week)
    assertEquals(
      "getGroupSheduleTable?groupId=42&semesterWeekId=71",
      fixture.requests.last().route
    )
  }

  @Test
  fun requestedGroupDateLoadsItsWeekAndConfirmsAnEmptyDay() = runBlocking {
    val fixture = Fixture {
      when (it.route) {
        "currentDayInfo" -> it.reply(
          200,
          """{"currentDay":{"weekNum":2,"weekType":"чётная"}}"""
        )

        "weekList" -> it.reply(200, """{"result":[{"Id":72,"Num":2},{"Id":73,"Num":3}]}""")

        "getGroupSheduleTable?groupId=42&semesterWeekId=73" -> it.reply(200, groupResponse)

        else -> error("Unexpected route")
      }
    }
    fixture.graph.authRepository.session = Session("tester", "access", null, null)
    val choice = Choice(42, "ПИ-251", ScheduleKind.GROUP)
    val monday = mondayOf(kemerovoDay()) + 7

    val table = fixture.graph.externalScheduleRepository.loadRequestedSchedule(
      choice,
      knownPersonal = true,
      selectedDay =
        monday + 1
    )

    assertTrue(table.snapshot.personal)
    assertNull(table.lessonsOn(monday - 7))
    assertEquals(emptyList<Lesson>(), table.lessonsOn(monday + 1))
    assertTrue(table.lessonsOn(monday).orEmpty().isNotEmpty())
  }

  @Test
  fun semesterDownloadStartsWithPreferredWeekAndRetriesOnlyMissingWeeks() = runBlocking {
    var thirdWeekAvailable = false
    val fixture = Fixture {
      when (it.route) {
        "currentDayInfo" -> it.reply(
          200,
          """{"currentDay":{"weekNum":2,"weekType":"чётная"}}"""
        )

        "weekList" -> it.reply(
          200,
          """{"result":[{"Id":71,"Num":1},{"Id":72,"Num":2},{"Id":73,"Num":3}]}"""
        )

        "getGroupSheduleTable?groupId=42&semesterWeekId=71",
        "getGroupSheduleTable?groupId=42&semesterWeekId=72" -> it.reply(200, groupResponse)

        "getGroupSheduleTable?groupId=42&semesterWeekId=73" ->
          if (thirdWeekAvailable) {
            it.reply(200, groupResponse)
          } else {
            it.reply(404, "{}")
          }

        else -> error("Unexpected route")
      }
    }
    val graph = fixture.graph
    graph.authRepository.session =
      Session("tester", "access", null, null, accountType = AccountType.STUDENT)
    val choice = Choice(42, "ПИ-251", ScheduleKind.GROUP)
    val requested = mutableListOf<Int?>()
    val first = graph.semesterSynchronizer.loadMissingSemester(
      choice,
      cached = null,
      preferredDay =
        kemerovoDay() - 7
    ) {
      requested += it.snapshot.sourceWeekId
    }
    assertEquals(listOf(71), requested)
    assertEquals(listOf(71, 72), first.tables.map { it.snapshot.sourceWeekId })
    assertFalse(first.complete)

    thirdWeekAvailable = true
    fixture.requests.clear()
    val retry = graph.semesterSynchronizer.loadMissingSemester(
      choice,
      cached = first.tables.currentPeriodTable()
    )
    assertTrue(retry.complete)
    assertEquals(listOf(73), retry.tables.map { it.snapshot.sourceWeekId })
    assertEquals(
      listOf("getGroupSheduleTable?groupId=42&semesterWeekId=73"),
      fixture.requests.map { it.route }.filter { it.startsWith("getGroupSheduleTable") }
    )
  }

  @Test
  fun confirmedRecoveryFetchesOwnScheduleWithNewSession() = runBlocking {
    val fixture = Fixture {
      when (it.route) {
        EiosApi.MOBILE_LOGIN_PATH -> it.reply(
          200,
          """{"accessToken":"new","userInfo":{"userType":"обучающийся"}}"""
        )

        "/api/security/users" -> it.reply(501, "{}")

        // Unavailable endpoint without an API-wide overload.
        "currentGroupList" -> it.reply(
          200,
          """{"currentGroupList":[{"groupId":42,"groupName":"ПИ-251"}]}"""
        )

        "currentDayInfo" -> it.reply(
          200,
          """{"currentDay":{"weekNum":2,"weekType":"чётная"}}"""
        )

        "weekList" -> it.reply(200, """{"result":[{"Id":71,"Num":1},{"Id":72,"Num":2}]}""")

        "getGroupSheduleTable?groupId=42&semesterWeekId=72" -> it.reply(200, groupResponse)

        else -> error("Unexpected route")
      }
    }
    val own = Choice(42, "ПИ-251", ScheduleKind.GROUP)
    fixture.graph.authRepository.session =
      Session("tester", null, null, null)
    assertTrue(
      runCatching {
        fixture.graph.authRepository.ensureSessionReady()
      }.exceptionOrNull() is EiosRecoveryCodeRequired
    )
    assertTrue(fixture.graph.authRepository.reauthenticateWithPassword("secret fixture") != null)
    val schedule = fixture.graph.ownScheduleRepository.refreshSchedules(own).single()
    assertEquals(own, schedule.choice)
    assertEquals(Week.EVEN, schedule.week)
    assertTrue(schedule.snapshot.personal)
    assertEquals(EiosApi.MOBILE_LOGIN_PATH, fixture.requests.first().route)
    assertTrue(fixture.requests.drop(1).all { it.header("x-access-token") == "new" })
    assertEquals("new", fixture.savedSessions.single().access)
  }

  @Test
  fun backgroundFailureKeepsCachedWeekAndRetriesOnNextSync() = runBlocking {
    var online = false
    val fixture = Fixture {
      when (it.route) {
        "currentGroupList" -> it.reply(
          200,
          """{"currentGroupList":[{"groupId":42,"groupName":"ПИ-251"}]}"""
        )

        "currentDayInfo" -> if (online) {
          it.reply(200, """{"currentDay":{"weekNum":2}}""")
        } else {
          throw IOException()
        }

        "weekList" -> it.reply(200, """{"result":[{"Id":71,"Num":1},{"Id":72,"Num":2}]}""")

        "getGroupSheduleTable?groupId=42&semesterWeekId=72" -> it.reply(200, groupResponse)

        else -> error("Unexpected route")
      }
    }
    fixture.graph.authRepository.session =
      Session("tester", "access", null, null, accountType = AccountType.STUDENT)
    assertTrue(fixture.graph.ownScheduleRepository.refreshSchedules(null).isEmpty())
    assertEquals(
      listOf("currentGroupList") + List(2) { "currentDayInfo" },
      fixture.requests.map { it.route }
    )
    online = true
    assertEquals(
      42,
      fixture.graph.ownScheduleRepository.refreshSchedules(null).single().choice.id
    )
  }

  @Test
  fun backgroundSyncMatchesWeekNumbersAcrossJsonRepresentations() = runBlocking {
    val fixture = Fixture {
      when (it.route) {
        "currentGroupList" -> it.reply(
          200,
          """{"currentGroupList":[{"groupId":42,"groupName":"ПИ-251"}]}"""
        )

        "currentDayInfo" -> it.reply(
          200,
          """{"currentDay":{"weekNum":"2","weekType":"чётная"}}"""
        )

        "weekList" -> it.reply(200, """{"result":[{"Id":71,"Num":1},{"Id":72,"Num":2}]}""")

        "getGroupSheduleTable?groupId=42&semesterWeekId=72" -> it.reply(200, groupResponse)

        else -> error("Unexpected route: ${it.route}")
      }
    }
    fixture.graph.authRepository.session =
      Session("tester", "access", null, null, accountType = AccountType.STUDENT)

    val table = fixture.graph.ownScheduleRepository.refreshSchedules(null).single()

    assertEquals(2, table.snapshot.referenceWeek)
    assertEquals(Week.EVEN, table.week)
    assertEquals(
      "getGroupSheduleTable?groupId=42&semesterWeekId=72",
      fixture.requests.last().route
    )
  }

  @Test
  fun foregroundKeepsDisplayedLessonsUntilLifecycleBoundary() {
    val choice = Choice(42, "ПИ-251", ScheduleKind.GROUP)
    val saved = TimeTable(choice, json(groupResponse), Week.ODD, personal = true)
    val fresh =
      TimeTable(
        choice,
        json(groupResponse.replace("Математика", "Физика")),
        Week.ODD,
        personal = true
      )
    val student = AccountIdentity("student", AccountType.STUDENT)
    val opening = ScheduleDisplay(hasSession = true).withAccount(student)
    assertEquals(
      fresh,
      opening.afterSynchronization(listOf(fresh), screenStarted = true).schedule
    )

    val visible = opening.withSavedSchedules(listOf(saved))
    assertEquals(visible, visible.afterSynchronization(listOf(fresh), screenStarted = true))
    val stopped = visible.afterSynchronization(listOf(fresh), screenStarted = false)
    assertEquals(fresh, stopped.schedule)
    assertEquals(stopped, visible.withSavedSchedules(listOf(fresh)))

    val resolved = visible.afterSynchronization(
      listOf(fresh),
      screenStarted = true,
      owner = student
    )
    assertEquals(AccountType.STUDENT, resolved.account?.role)
    assertEquals(saved, resolved.schedule)
  }

  @Test
  fun searchLoadsDirectoriesOnlyWhenOpenedAndKeepsAllEntries() = runBlocking {
    val fixture = Fixture { request ->
      when (request.route) {
        "teacherList" -> request.reply(
          200,
          """{"teacherList":[
                    {"prepId":17,"fio":"Иванов Иван Иванович"}
                ]}"""
        )

        "facultyList" -> request.reply(
          200,
          """{"result":[
                    {"Id":8,"Faculty":"Институт цифры"}
                ]}"""
        )

        "groupList?facultyId=8" -> request.reply(
          200,
          """{"result":[
                    {"Id":42,"GroupName":"ПИ-251"}
                ]}"""
        )

        else -> error("Unexpected route: ${request.route}")
      }
    }
    val vmScope = CoroutineScope(
      kotlinx.coroutines.SupervisorJob() + coroutineContext.minusKey(kotlinx.coroutines.Job),
    )
    val searchGraph = scheduleRepositoryTestGraph(api = fixture.api)
    searchGraph.authRepository.session =
      Session("tester", "access", null, null, accountType = AccountType.STUDENT)
    val viewModel = SearchViewModel(
      directoryRepository = searchGraph.directoryRepository,
      authRepository = searchGraph.authRepository,
      network = NetworkCoordinator(),
      networkStatus = StaticNetworkStatusProvider(ScheduleConnection(online = true)),
      coroutineScope = vmScope,
    )
    try {
      assertTrue(fixture.requests.isEmpty())

      viewModel.openSearch()
      viewModel.requests.activeRequests().forEach { it.join() }
      kotlinx.coroutines.withTimeout(5_000L) {
        viewModel.uiState.first { state ->
          state.directoryLoading.isEmpty() &&
            Catalog.TEACHERS in state.directories &&
            Catalog.GROUPS in state.directories
        }
      }

      assertEquals(3, fixture.requests.size)
      assertEquals(
        setOf("teacherList", "facultyList", "groupList?facultyId=8"),
        fixture.requests.map { it.route }.toSet(),
      )
      assertEquals(
        listOf("Иванов Иван Иванович"),
        viewModel.uiState.value.directories[Catalog.TEACHERS]?.map { it.choice.name },
      )
      assertEquals(
        listOf("ПИ-251"),
        viewModel.uiState.value.directories[Catalog.GROUPS]?.map { it.choice.name },
      )

      viewModel.closeSearch()
      viewModel.openSearch()
      viewModel.requests.activeRequests().forEach { it.join() }
      assertEquals(3, fixture.requests.size)
    } finally {
      vmScope.cancel()
    }
  }

  @Test
  fun dateStripUsesWeekdayNumbersParityAndTeachingPeriodsAfterCacheRestore() {
    val monday = mondayOf(kemerovoDay(1_795_654_800_000L))
    val table = TimeTable(
      Choice(42, "ПИ-251", ScheduleKind.GROUP),
      json(groupResponse),
      Week.ODD,
      referenceDay = monday + 3,
      referenceWeek = 3,
      semesterWeeks = listOf(2, 3, 4, 5)
    )
    val restored = decodeScheduleCache(
      Json.encodeToString(listOf(table.snapshot))
    ).values.single()
    assertEquals(emptyList<Lesson>(), restored.lessonsOn(monday + 3))
    assertEquals(
      listOf("Математика", "Информатика"),
      restored.lessonsOn(monday)?.map(Lesson::subject)
    )
    assertEquals(listOf("Математика"), restored.lessonsOn(monday + 7)?.map(Lesson::subject))
    assertEquals(
      listOf("Математика", "Информатика"),
      restored.lessonsOn(monday + 14)?.map(Lesson::subject)
    )
    assertNull(restored.lessonsOn(monday + 21))

    val outsideLessonPeriod = TimeTable(
      table.choice,
      table.snapshot.body,
      Week.ODD,
      referenceDay = monday,
      referenceWeek = 1
    )
    assertEquals(
      listOf("Математика"),
      outsideLessonPeriod.lessonsOn(monday)?.map(Lesson::subject)
    )
  }

  @Test
  fun teacherSearchMatchesMultipleNameParts() {
    val teacher = Choice(17, "Семёнов Артём Викторович", ScheduleKind.TEACHER)
    val other = Choice(18, "Семёнов Олег Иванович", ScheduleKind.TEACHER)
    val choices = listOf(other, teacher)
    assertEquals(listOf(teacher), choices.filter { it.matchesNameQuery(" арТЕМ  семенов ") })
    assertEquals(listOf(teacher), choices.filter { it.matchesNameQuery("Семенов А. В.") })
    assertEquals(2, choices.count { it.matchesNameQuery("  ") })
  }

  @Test
  fun teacherNameMatchingNormalizesWhitespaceAndFindsUniqueChoice() {
    val teacher = Choice(17, "Семёнов Артём Викторович", ScheduleKind.TEACHER)
    val other = Choice(18, "Семёнов Олег Иванович", ScheduleKind.TEACHER)
    assertTrue("  семёнов   артём викторович ".matchesTeacher(teacher.name))
    assertFalse("Семёнов Артём".matchesTeacher(teacher.name))
    assertEquals(teacher, listOf(other, teacher).findTeacher(" Семёнов  Артём Викторович "))
    assertNull(
      listOf(teacher, Choice(19, "Семёнов Артём Викторович", ScheduleKind.TEACHER))
        .findTeacher(teacher.name)
    )
  }

  @Test
  fun employeeSignsInAndOpensPersonalScheduleWithCalendarAndOfflineCache() = runBlocking {
    val fixture = Fixture {
      when (it.route) {
        EiosApi.MOBILE_LOGIN_PATH -> it.reply(200, """{"accessToken":"access"}""")

        "/api/security/users" -> it.reply(
          200,
          """{
                    "userType":"Сотрудник","lastName":"Иванов","firstName":"Иван","middleName":"Иванович"
                }"""
        )

        "teacherList" -> it.reply(
          200,
          """{"teacherList":[
                    {"prepId":17,"fio":"Иванов Иван Иванович"},{"prepId":18,"fio":"Петров Пётр Петрович"}
                ]}"""
        )

        "currentDayInfo" -> it.reply(
          200,
          """{"currentDay":{"weekType":"нечётная","weekNum":3}}"""
        )

        "prepSheduleTable?prepId=17" -> it.reply(
          200,
          teacherResponse.replace(
            "\"groupName\":\"ПИ-251\"",
            "\"groupName\":\"ПИ-251\",\"auditoryName\":\"301\""
          )
        )

        else -> error("Unexpected route: ${it.route}")
      }
    }
    val signedIn = checkNotNull(fixture.graph.authRepository.login("employee", "password"))
    fixture.graph.authRepository.session = signedIn
    val employee = checkNotNull(fixture.graph.authRepository.currentAccount())
    val tables = fixture.graph.ownScheduleRepository.refreshSchedules(
      Choice(18, "Петров Пётр Петрович", ScheduleKind.TEACHER)
    )
      .map { table ->
        TimeTable(table.snapshot.copy(semesterWeeks = listOf(3, 4)), table.days)
      }
    val screen = ScheduleDisplay(hasSession = true)
      .withAccount(employee)
      .withSavedSchedules(tables)

    assertEquals(AccountType.TEACHER, employee.role)
    assertEquals(ScheduleSection.OWN, screen.section)
    val personal = checkNotNull(screen.visibleSchedule)
    assertEquals(17, personal.choice.id)
    assertTrue(personal.snapshot.personal)
    assertEquals(
      listOf(
        EiosApi.MOBILE_LOGIN_PATH,
        "/api/security/users",
        "teacherList",
        "currentDayInfo",
        "prepSheduleTable?prepId=17"
      ),
      fixture.requests.map { it.route }
    )
    val monday = mondayOf(checkNotNull(personal.snapshot.referenceDay))
    val lessons = checkNotNull(personal.lessonsOn(monday))
    assertEquals(listOf("ПИ-251", "ПИ-252"), lessons.map(Lesson::details))
    assertEquals(listOf("Информатика", "Информатика"), lessons.map(Lesson::subject))
    assertEquals("301", lessons.first().room)
    assertEquals(emptyList<Lesson>(), personal.lessonsOn(monday + 1))
    assertEquals(emptyList<Lesson>(), personal.lessonsOn(monday + 7))
    assertNull(personal.lessonsOn(monday + 14))

    val cache = decodeScheduleCache(
      Json.encodeToString(tables.map(TimeTable::snapshot))
    ).values.toList()
    val reopened = ScheduleDisplay(hasSession = true)
      .withAccount(employee)
      .withSavedSchedules(cache)
    assertEquals(personal.snapshot, reopened.visibleSchedule?.snapshot)
    val fresh = personal.snapshot.copy(
      body = json(teacherResponse.replace("Информатика", "Физика"))
    ).table()
    assertEquals(
      reopened,
      reopened.afterSynchronization(listOf(fresh), screenStarted = true, owner = employee)
    )
    assertEquals(
      fresh,
      reopened.afterSynchronization(
        listOf(fresh),
        screenStarted = false,
        owner = employee
      ).visibleSchedule
    )
  }

  @Test
  fun legacySessionResolvesTeacherRoleInBackgroundAndLoadsOnlyTheirSchedule() = runBlocking {
    val fixture = Fixture {
      when (it.route) {
        "/api/security/users" -> it.reply(
          200,
          """{
                    "userType":" Сотрудник ","lastName":"Иванов","firstName":"Иван","middleName":"Иванович"
                }"""
        )

        "teacherList" -> it.reply(
          200,
          """{"teacherList":[
                    {"prepId":17,"fio":"Иванов  Иван Иванович"},{"prepId":18,"fio":"Петров Пётр Петрович"}
                ]}"""
        )

        "currentDayInfo" -> it.reply(200, """{"currentDay":{"weekType":"нечётная"}}""")

        "prepSheduleTable?prepId=17" -> it.reply(200, teacherResponse)

        else -> error("Unexpected route: ${it.route}")
      }
    }
    fixture.graph.authRepository.session = Session("tester", "legacy", null, null)
    val schedule = fixture.graph.ownScheduleRepository.refreshSchedules(
      Choice(18, "Петров Пётр Петрович", ScheduleKind.TEACHER)
    ).single()
    assertEquals(
      listOf(
        "/api/security/users",
        "teacherList",
        "currentDayInfo",
        "prepSheduleTable?prepId=17"
      ),
      fixture.requests.map { it.route }
    )
    assertEquals("legacy", fixture.requests.first().header("x-access-token"))
    assertEquals(AccountType.TEACHER, fixture.savedSessions.single().role)
    assertEquals(17, schedule.choice.id)
    assertTrue(schedule.snapshot.personal)
  }

  @Test
  fun employeeWithoutNameKeepsTeacherRoleAndUnknownProfileHasNoRole() = runBlocking {
    var userType = "сотрудник"
    val fixture = Fixture {
      when (it.route) {
        EiosApi.MOBILE_LOGIN_PATH -> it.reply(200, """{"accessToken":"access"}""")
        "/api/security/users" -> it.reply(200, """{"userType":"$userType"}""")
        else -> error("Unexpected route: ${it.route}")
      }
    }
    val employee = fixture.graph.authRepository.login("tester", "password")!!
    assertEquals(AccountType.TEACHER, employee.role)
    assertNull(employee.teacherName)
    fixture.graph.authRepository.session = employee
    assertTrue(fixture.graph.ownScheduleRepository.refreshSchedules(null).isEmpty())
    assertEquals(2, fixture.requests.size)
    userType = "неизвестный тип"
    assertNull(fixture.graph.authRepository.login("tester", "password")?.role)
  }

  @Test
  fun legacySessionRecognizesStudentFromAuthenticatedOwnGroups() = runBlocking {
    var hasGroup = false
    val fixture = Fixture {
      when (it.route) {
        "/api/security/users" -> it.reply(501, "{}")

        // Unavailable endpoint without an API-wide overload.
        "currentGroupList" -> it.reply(
          200,
          if (hasGroup) {
"""{"currentGroupList":[{"groupId":42,"groupName":"ПИ-251"}]}"""
          } else {
"""{"currentGroupList":[]}"""
          }
        )

        "currentDayInfo" -> it.reply(200, """{"currentDay":{"weekNum":2}}""")

        "weekList" -> it.reply(200, """{"result":[{"Id":72,"Num":2}]}""")

        "getGroupSheduleTable?groupId=42&semesterWeekId=72" -> it.reply(200, groupResponse)

        else -> error("Unexpected route: ${it.route}")
      }
    }
    fixture.graph.authRepository.session = Session("tester", "access", null, null)
    assertTrue(fixture.graph.ownScheduleRepository.refreshSchedules(null).isEmpty())
    assertNull(fixture.graph.authRepository.session?.role)
    hasGroup = true
    assertEquals(
      42,
      fixture.graph.ownScheduleRepository.refreshSchedules(null).single().choice.id
    )
    assertEquals(AccountType.STUDENT, fixture.savedSessions.single().role)
  }

  @Test
  fun synchronizationContinuesAndPersistsPersonalScheduleWhenLegacyRoleIsRecognized() =
    runBlocking {
      val fixture = Fixture {
        when (it.route) {
          "/api/security/users" -> it.reply(501, "{}")

          // Unavailable endpoint without an API-wide overload.
          "currentGroupList" -> it.reply(
            200,
            """{"currentGroupList":[{"groupId":42,"groupName":"ПИ-251"}]}"""
          )

          "currentDayInfo" -> it.reply(200, """{"currentDay":{"weekNum":2}}""")

          "weekList" -> it.reply(200, """{"result":[{"Id":72,"Num":2}]}""")

          "getGroupSheduleTable?groupId=42&semesterWeekId=72" -> it.reply(200, groupResponse)

          else -> error("Unexpected route: ${it.route}")
        }
      }
      val legacy = Session("tester", "access", null, null)
      assertFalse(legacy.matchesScheduleAccount(null))
      assertFalse(legacy.matchesScheduleAccount(Session("other", "access", null, null)))
      assertFalse(
        legacy.matchesScheduleAccount(
          Session("tester", "access", null, null, accountType = AccountType.TEACHER)
        )
      )
      fixture.graph.authRepository.session = legacy
      val owner = checkNotNull(fixture.graph.authRepository.currentAccount())
      var persisted = emptyList<TimeTable>()

      val result = fixture.graph.ownScheduleRepository.synchronizeSchedules(
        cached = emptyList(),
        stillCurrent = {
          owner.matchesScheduleAccount(fixture.graph.authRepository.currentAccount())
        },
        persist = { fresh, stillCurrent ->
          fixture.graph.cacheStore.saveSchedules(fresh, stillCurrent).also { saved ->
            if (saved.isNotEmpty()) {
              persisted = saved
            }
          }
        }
      )

      assertEquals(AccountType.STUDENT, fixture.graph.authRepository.session?.role)
      assertEquals(listOf(42), result.personal.map { it.choice.id })
      assertEquals(listOf(42), persisted.map { it.choice.id })
      assertTrue(persisted.single().snapshot.personal)
    }

  @Test
  fun roleKeepsPersonalScheduleSeparateFromBrowsedAndLegacyCaches() {
    val group =
      TimeTable(
        Choice(42, "ПИ-251", ScheduleKind.GROUP),
        json(groupResponse),
        Week.ODD,
        personal = true
      )
    val oldGroup =
      TimeTable(Choice(43, "ПИ-252", ScheduleKind.GROUP), json(groupResponse), Week.ODD)
    val teacher =
      TimeTable(
        Choice(17, "Иванов Иван", ScheduleKind.TEACHER),
        json(teacherResponse),
        Week.ODD,
        personal = true
      )
    val otherTeacher =
      TimeTable(
        Choice(18, "Петров Пётр", ScheduleKind.TEACHER),
        json(teacherResponse),
        Week.ODD
      )
    val cache = listOf(otherTeacher, teacher, oldGroup, group)
    val student = AccountIdentity("student", AccountType.STUDENT)
    val employee = AccountIdentity("employee", AccountType.TEACHER, "Иванов Иван")

    val ownTab = ScheduleDisplay(hasSession = true)
      .withAccount(student)
      .withSavedSchedules(cache)
    assertEquals(group, ownTab.schedule)
    assertEquals(listOf(group), ownTab.personalSchedules)
    val employeeScreen = ownTab.afterSynchronization(
      cache,
      screenStarted = true,
      owner = employee
    )
    assertEquals(teacher, employeeScreen.visibleSchedule)
    assertEquals(listOf(teacher), employeeScreen.personalSchedules)
    assertNull(
      employeeScreen.withSavedSchedules(listOf(otherTeacher, oldGroup)).visibleSchedule
    )

    for (table in listOf(otherTeacher, oldGroup)) {
      assertEquals(teacher, employeeScreen.visibleSchedule)
      val visit = ScheduleVisit(1, null, table.choice)
      val detail = employeeScreen.copy(scheduleVisit = visit).withSavedSchedules(cache)
      assertEquals(table, detail.visibleSchedule)
      assertEquals(listOf(teacher), detail.personalSchedules)
    }
  }

  @Test
  fun profileKeepsScheduleVisitAndSearchWhileCachedTablesUpdate() {
    val group =
      TimeTable(
        Choice(42, "ПИ-251", ScheduleKind.GROUP),
        json(groupResponse),
        Week.ODD,
        personal = true
      )
    val teacher =
      TimeTable(
        Choice(18, "Петров Пётр", ScheduleKind.TEACHER),
        json(teacherResponse),
        Week.ODD
      )
    val visit = ScheduleVisit(1, 20_796, teacher.choice)
    val profile = ScheduleDisplay(
      section = ScheduleSection.PROFILE,
      schedule = teacher,
      scheduleVisit = visit,
    ).withSavedSchedules(listOf(group, teacher))

    assertNull(profile.visibleSchedule)
    val returned = profile.copy(section = ScheduleSection.OWN)
    assertEquals(teacher, returned.visibleSchedule)
    assertEquals(visit, returned.scheduleVisit)
    val own = profile.copy(scheduleVisit = null, schedule = group)
    assertEquals(group, own.withSavedSchedules(listOf(group, teacher)).schedule)
  }

  @Test
  fun navigationSectionChangesPreserveCurrentScheduleVisitAndSelection() {
    val table = TimeTable(
      ScheduleSnapshot(
        id = 42,
        name = "ПИ-251",
        kind = ScheduleKind.GROUP,
        week = Week.ODD,
        body = json(groupResponse),
        savedAt = ""
      ),
      emptyList()
    )
    val visit = ScheduleVisit(7, 20_796, table.choice)
    val state = ScheduleDisplay(
      hasSession = true,
      schedule = table,
      scheduleVisit = visit,
    )

    val profile = state.withNavigationSection(ScheduleSection.PROFILE)
    val settingsBack = profile.withNavigationSection(ScheduleSection.PROFILE)
    val schedule = settingsBack.withNavigationSection(ScheduleSection.OWN)

    for (current in listOf(profile, settingsBack, schedule)) {
      assertEquals(table, current.schedule)
      assertEquals(table.choice, current.openedSchedule)
      assertEquals(visit, current.scheduleVisit)
    }
    assertEquals(ScheduleSection.OWN, schedule.section)
  }

  @Test
  fun selectedDayUpdatesOnlyMatchingVisitIdentity() {
    val source = ScheduleVisit(3, 20_796, Choice(42, "A", ScheduleKind.GROUP))
    val detail = ScheduleVisit(4, 20_803, source.choice)
    val sourceState = ScheduleDisplay(scheduleVisit = source)
    val selectedSource = sourceState.withScheduleVisitDay(source.id, 20_810)
    val detailState = selectedSource.copy(scheduleVisit = detail)

    assertEquals(source.id, selectedSource.scheduleVisit?.id)
    assertEquals(20_810, selectedSource.scheduleVisit?.selectedDay)
    assertEquals(detail.id, detailState.withScheduleVisitDay(source.id, 20_817).scheduleVisit?.id)
    assertEquals(
      20_803,
      detailState.withScheduleVisitDay(source.id, 20_817).scheduleVisit?.selectedDay,
    )
  }

  @Test
  fun searchQueryAndCategorySurviveVisibilityAndScheduleNavigationChanges() = runBlocking {
    val fixture = Fixture { request ->
      when (request.route) {
        "teacherList" -> request.reply(200, """{"teacherList":[]}""")
        "facultyList" -> request.reply(200, """{"result":[]}""")
        else -> request.reply(200, """{"result":[]}""")
      }
    }
    val vmScope = CoroutineScope(
      kotlinx.coroutines.SupervisorJob() + coroutineContext.minusKey(kotlinx.coroutines.Job),
    )
    val searchGraph = scheduleRepositoryTestGraph(api = fixture.api)
    searchGraph.authRepository.session =
      Session("tester", "access", null, null, accountType = AccountType.STUDENT)
    val viewModel = SearchViewModel(
      directoryRepository = searchGraph.directoryRepository,
      authRepository = searchGraph.authRepository,
      network = NetworkCoordinator(),
      networkStatus = StaticNetworkStatusProvider(ScheduleConnection(online = true)),
      coroutineScope = vmScope,
    )
    try {
      viewModel.openSearch()
      viewModel.updateQuery("ПИ-251")
      viewModel.updateCategory(ScheduleSearchCategory.GROUPS)
      viewModel.requests.activeRequests().forEach { it.join() }

      viewModel.closeSearch()
      val selected = ScheduleDisplay(hasSession = true).copy(
        scheduleVisit = ScheduleVisit(7, 20_796, Choice(42, "ПИ-251", ScheduleKind.GROUP)),
      )
      val profile = selected.withNavigationSection(ScheduleSection.PROFILE)
      val returned = profile.withNavigationSection(ScheduleSection.OWN)
      viewModel.openSearch()
      viewModel.requests.activeRequests().forEach { it.join() }
      kotlinx.coroutines.withTimeout(5_000L) {
        viewModel.uiState.first { state ->
          state.visible &&
            state.query == "ПИ-251" &&
            state.category == ScheduleSearchCategory.GROUPS
        }
      }

      assertEquals("ПИ-251", viewModel.uiState.value.query)
      assertEquals(ScheduleSearchCategory.GROUPS, viewModel.uiState.value.category)
      assertEquals(42, returned.openedSchedule?.id)
      assertEquals(7L, returned.scheduleVisit?.id)

      viewModel.resetSearch()
      kotlinx.coroutines.withTimeout(5_000L) {
        viewModel.uiState.first { state ->
          state.query == "" && state.category == ScheduleSearchCategory.TEACHERS
        }
      }
      assertEquals("", viewModel.uiState.value.query)
      assertEquals(ScheduleSearchCategory.TEACHERS, viewModel.uiState.value.category)
    } finally {
      vmScope.cancel()
    }
  }

  @Test
  fun directorySearchListsTeachersFirstAndGroupsOnlyStudyGroupsByInstitute() {
    val teacher =
      ScheduleDirectoryEntry(
        Choice(1, "Пирогова Мария", ScheduleKind.TEACHER),
        faculty = "Институт цифры"
      )
    val noInstitute = ScheduleDirectoryEntry(Choice(2, "Зотов Артём", ScheduleKind.TEACHER))
    val group =
      ScheduleDirectoryEntry(
        Choice(1, "ПИ-251", ScheduleKind.GROUP),
        faculty = "Институт цифры"
      )
    val directories = mapOf(
      Catalog.GROUPS to listOf(group),
      Catalog.TEACHERS to listOf(teacher, noInstitute)
    )

    val teachers = directoryMatches(directories, ScheduleSearchCategory.TEACHERS, "")
    assertEquals(listOf(Catalog.TEACHERS), teachers.map { it.catalog })
    assertEquals(listOf(teacher, noInstitute), teachers.single().flat)
    assertTrue(teachers.single().institutes.isEmpty())
    val matchingTeachers = directoryMatches(directories, ScheduleSearchCategory.TEACHERS, "Пи")
    assertEquals(listOf(teacher), matchingTeachers.single().flat)
    assertEquals(
      listOf(teacher),
      directoryMatches(directories, ScheduleSearchCategory.TEACHERS, "пирогова").single().flat
    )

    assertTrue(
      directoryMatches(directories, ScheduleSearchCategory.GROUPS, "пирогова").isEmpty()
    )
    val groups = directoryMatches(directories, ScheduleSearchCategory.GROUPS, "пи 251")
    assertEquals(listOf(Catalog.GROUPS), groups.map { it.catalog })
    assertEquals(listOf(group), groups.single().institutes["Институт цифры"])
    assertTrue(groups.single().flat.isEmpty())
  }

  @Test
  fun cacheRestoresRawBodyParityAndRecencyAcrossRestarts() {
    val group =
      TimeTable(
        Choice(42, "ПИ-251", ScheduleKind.GROUP),
        json(groupResponse),
        Week.ODD,
        "2026-11-26T12:00:00.000"
      )
    val room =
      TimeTable(
        Choice(23, "105", ScheduleKind.ROOM),
        json(roomResponse),
        Week.EVEN,
        "2026-11-26T18:00:00.000"
      )
    val saved = Json.encodeToString(listOf(group.snapshot, room.snapshot))
    val restored = decodeScheduleCache(saved).values.toList()
    assertEquals(listOf(room.snapshot, group.snapshot), restored.map { it.snapshot })
    assertEquals(group.days, restored.last().days)
    assertEquals(room.days, restored.first().days)
  }

  @Test
  fun browserMatrixCacheRestoresFullScheduleAndCalendarAnchor() {
    val monday = mondayOf(21004)
    val body =
      json(
        """
            {"success":true,"groupName":"ПИ-251","weekTypeList":[],
             "weekDayList":[{"DayNum":1,"DayName":"Понедельник"},{"DayNum":2,"DayName":"Вторник"}],
             "coupleList":[{"Num":1,"Description":"08:30–10:00"},{"Num":2,"Description":"10:10–11:40"}],
             "table":[
               [{"coupleAll":[
                    {"DiscName":"Программирование (п/г 1)","PrepName":"Иванов","AuditoryName":"201",
                     "lessonType":"Практика","minWeekNum":2,"maxWeekNum":15},
                    {"DiscName":"Программирование (п/г 2)","PrepName":"Петров","AuditoryName":"202",
                     "lessonType":"Практика","minWeekNum":4,"maxWeekNum":6}
                ],"coupleEven":[{"DiscName":"Физика","PrepName":"Сидоров","AuditoryName":"301",
                    "lessonType":"Лекция","minWeekNum":2,"maxWeekNum":10}],"coupleOdd":[]},
                {"coupleAll":[],"coupleEven":[],"coupleOdd":[]}],
               [{"coupleAll":[],"coupleEven":[],"coupleOdd":[]},
                {"coupleAll":[],"coupleEven":[],"coupleOdd":[{"DiscName":"История","PrepName":"Орлов",
                    "AuditoryName":"105","lessonType":"Семинар","minWeekNum":1,"maxWeekNum":15}]}]
             ]}
        """.trimIndent()
      )
    val snapshot = ScheduleSnapshot(
      id = 42,
      name = "ПИ-251",
      kind = ScheduleKind.GROUP,
      week = Week.ODD,
      body = body,
      savedAt = "2026-12-20T10:00:00.000",
      personal = true,
      referenceDay = monday,
      referenceWeek = 3,
      firstDay = monday,
      lastDay = monday + 6,
      storedPeriodKey = "browser:$monday",
      receivedAt = 123L
    )
    val original = snapshot.table()
    val saved = original.snapshotForPersonalCache()
    val restored = decodeScheduleCache(Json.encodeToString(listOf(saved))).values.single()

    assertEquals(saved, restored.snapshot)
    assertEquals(body, restored.snapshot.body)
    assertEquals(Week.ODD, restored.snapshot.week)
    assertEquals(monday, restored.snapshot.referenceDay)
    assertEquals(3, restored.snapshot.referenceWeek)
    assertEquals(monday, restored.snapshot.firstDay)
    assertEquals(monday + 6, restored.snapshot.lastDay)
    assertEquals("browser:$monday", restored.snapshot.periodKey)
    assertEquals(emptyList<Int>(), restored.snapshot.semesterWeeks)
    assertEquals(original.days, restored.days)
    assertEquals(
      listOf(Week.BOTH, Week.BOTH, Week.EVEN, Week.ODD),
      restored.days.flatMap { it.lessons }.map { it.week }
    )
    assertEquals(
      listOf(
        WeekRange.Bounded(2, 15),
        WeekRange.Bounded(4, 6),
        WeekRange.Bounded(2, 10),
        WeekRange.Bounded(1, 15),
      ),
      restored.days.flatMap { it.lessons }.map { it.weeks },
    )
    assertEquals(
      listOf("Программирование (п/г 1)"),
      restored.lessonsOn(monday)!!.map { it.subject }
    )
    assertEquals(
      listOf("Программирование (п/г 1)", "Программирование (п/г 2)", "Физика"),
      restored.dayInPeriod(monday, selectedWeek = 4)!!.lessons.map { it.subject }
    )
    assertEquals(listOf("История"), restored.lessonsOn(monday + 1)!!.map { it.subject })
    assertNull(restored.lessonsOn(monday + 7))
    assertEquals(
      ObservedAcademicWeek(monday, 3, Week.ODD),
      restored.academicWeekOn(monday, null, emptyMap())
    )
  }

  @Test
  fun legacyBrowserMatrixCacheWithoutCalendarMetadataStillDecodes() {
    val body =
      json(
        """
            {"success":true,"groupName":"ПИ-251","weekTypeList":[],
             "weekDayList":[{"DayNum":1,"DayName":"Понедельник"}],
             "coupleList":[{"Num":1,"Description":"08:30–10:00"}],
             "table":[[{"coupleAll":[{"DiscName":"История","PrepName":"Орлов",
                "AuditoryName":"105","lessonType":"Семинар","minWeekNum":1,"maxWeekNum":15}],
                "coupleEven":[],"coupleOdd":[]}]]}
        """.trimIndent()
      )
    val legacy = """[{"id":42,"name":"ПИ-251","kind":"group","week":"odd","body":$body,
            "savedAt":"2026-11-02T10:00:00.000","personal":true}]"""
    val restored = decodeScheduleCache(legacy).values.single()

    assertEquals(body, restored.snapshot.body)
    assertEquals(Week.ODD, restored.snapshot.week)
    assertNull(restored.snapshot.referenceDay)
    assertNull(restored.snapshot.referenceWeek)
    assertNull(restored.snapshot.firstDay)
    assertNull(restored.snapshot.lastDay)
    assertTrue(restored.snapshot.semesterWeeks.isEmpty())
    assertEquals(
      listOf("История" to WeekRange.Bounded(1, 15)),
      restored.days.single().lessons.map { lesson -> lesson.subject to lesson.weeks },
    )
    // Without a known academic week number, a bounded lesson is not reported as confirmed.
    assertNull(restored.lessonsOn(21004 - 7 * 35))
  }

  @Test
  fun redirectRulesUseGetAfter303AndDoNotForwardCredentialsToAnotherHost() = runBlocking {
    val fixture = Fixture {
      when (it.route) {
        EiosApi.MOBILE_LOGIN_PATH -> it.reply(303, "", "/confirmed")
        "/confirmed" -> it.reply(200, """{"accessToken":"access"}""")
        "/api/security/users" -> it.reply(200, "{}")
        else -> it.reply(302, "", "https://other.example/schedule")
      }
    }
    fixture.graph.authRepository.session =
      fixture.graph.authRepository.login("tester", "password")
    val redirected = fixture.requests.single { it.route == "/confirmed" }
    assertEquals("GET", redirected.method)
    assertNull(redirected.body)
    assertEquals(
      "ЭИОС перенаправила запрос на небезопасный адрес.",
      runCatching {
        fixture.graph.studyRepository.loadOwnGroups()
      }.exceptionOrNull()?.message
    )
    assertEquals(
      listOf(
        EiosApi.MOBILE_LOGIN_PATH,
        "/confirmed",
        "/api/security/users",
        "currentGroupList"
      ),
      fixture.requests.map { it.route }
    )
  }

  @Test
  fun rejectedCodeAndNetworkFailureUseReferenceMessages() = runBlocking {
    var failLogin = false
    val fixture = Fixture {
      when (it.route) {
        EiosApi.MOBILE_LOGIN_PATH -> if (failLogin) {
          throw IOException()
        } else {
          it.reply(200, """{"twoFactorAuthEnabled":true}""")
        }

        "/api/auth-by-code" -> it.reply(401, """{"message":"private-server-response"}""")

        else -> throw IOException()
      }
    }
    assertNull(fixture.graph.authRepository.login("tester", "fixture-password"))
    assertEquals(
      "ЭИОС не подтвердила код входа (HTTP 401).",
      runCatching {
        fixture.graph.authRepository.confirm("tester", "012345")
      }.exceptionOrNull()?.message
    )
    failLogin = true
    assertEquals(
      "ЭИОС временно недоступна.",
      runCatching {
        fixture.graph.authRepository.login("tester", "password")
      }.exceptionOrNull()?.message
    )
    assertNull(fixture.graph.authRepository.session)
  }

  @Test
  fun fixtureRequestLogPreservesAllEntriesUnderConcurrentDirectoryRequests() = runBlocking {
    val concurrentEntered = CountDownLatch(2)
    val handlerThreads = ConcurrentHashMap.newKeySet<String>()
    val concurrentFixture = Fixture { request ->
      when (request.route) {
        "teacherList" -> {
          handlerThreads += Thread.currentThread().name
          concurrentEntered.countDown()
          assertTrue(concurrentEntered.await(5, TimeUnit.SECONDS))
          request.reply(
            200,
            """{"teacherList":[{"prepId":17,"fio":"Иванов Иван Иванович"}]}""",
          )
        }

        "facultyList" -> {
          handlerThreads += Thread.currentThread().name
          concurrentEntered.countDown()
          assertTrue(concurrentEntered.await(5, TimeUnit.SECONDS))
          request.reply(
            200,
            """{"result":[{"Id":8,"Faculty":"Институт цифры"}]}""",
          )
        }

        "groupList?facultyId=8" -> request.reply(
          200,
          """{"result":[{"Id":42,"GroupName":"ПИ-251"}]}""",
        )

        else -> error("Unexpected route: ${request.route}")
      }
    }
    concurrentFixture.graph.authRepository.session =
      Session("tester", "access", null, null, accountType = AccountType.STUDENT)
    coroutineScope {
      val teachers = async(Dispatchers.IO) {
        concurrentFixture.graph.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS)
      }
      val groups = async(Dispatchers.IO) {
        concurrentFixture.graph.directoryRepository.loadScheduleDirectory(Catalog.GROUPS)
      }
      awaitAll(teachers, groups)
    }
    assertEquals(2, handlerThreads.size)
    assertEquals(3, concurrentFixture.requests.size)
    assertEquals(
      setOf("teacherList", "facultyList", "groupList?facultyId=8"),
      concurrentFixture.requests.map { it.route }.toSet(),
    )
  }

  private inner class Fixture(respond: (Request) -> Response) {
    val requests = CopyOnWriteArrayList<Request>()
    val savedSessions = CopyOnWriteArrayList<Session>()
    val api = testApi { request ->
      requests += request
      respond(request)
    }
    val clock = TestTimeSource()
    val graph = scheduleRepositoryTestGraph(
      api,
      authClock = clock,
      saveSession = { session -> savedSessions.add(session) }
    )
  }

  companion object {
    private val Request.route: String
      get() = url.encodedPath.removePrefix("/api/schedule/integration/") +
        (url.encodedQuery.takeIf { it.isNotEmpty() }?.let { "?$it" } ?: "")

    private fun Request.json() = json(checkNotNull(body).decodeToString())

    private fun json(source: String) = Json.decodeFromString<JsonObject>(source)

    private val groupResponse = """
            {"success":true,"result":{
                "WeekList":[{"DayNum":1,"DayName":"Понедельник"}],
                "CoupleList":[{"Num":1,"Description":"08:30–10:00"}],
                "Table":{"weekDay1":{
                    "coupleAll1":[{"DiscName":"Математика","lessonType":"Лекция","AuditoryName":"105"}],
                    "coupleOdd1":[{"DiscName":"Информатика","minWeekNum":3,"maxWeekNum":8}],
                    "coupleEven1":[]
                }}
            }}
    """.trimIndent()

    private val teacherResponse = """
            {"success":true,"result":{"prepScheduleTable":[{
                "weekDay":{"DayNum":1,"DayName":"Понедельник"},
                "ceilList":[{"couple":{"Num":1,"Description":"08:30–10:00"},"ceil":{
                    "uneven":[
                        {"discName":"Информатика","groupName":"ПИ-251","startWeekNum":1,"endWeekNum":16},
                        {"discName":"Информатика","groupName":"ПИ-252","startWeekNum":1,"endWeekNum":16}
                    ],
                    "even":[]
                }}]
            }]}}
    """.trimIndent()

    private val roomResponse = """
            {"success":true,
             "weekDayList":[{"DayNum":2,"DayName":"Вторник"},{"DayNum":1,"DayName":"Понедельник"}],
             "coupleList":[{"Num":2,"Description":"10:10–11:40"},{"Num":1,"Description":"08:30–10:00"}],
             "table":[
                [{"coupleAll":[{"discName":"Математика"}],"coupleEven":[{"discName":"Физика"}]},{}],
                [{"coupleAll":null},{"coupleOdd":[{"discName":"Информатика","groupName":"ПИ-251",
                    "startWeekNum":3,"endWeekNum":8}]}]
             ]}
    """.trimIndent()
  }
}
