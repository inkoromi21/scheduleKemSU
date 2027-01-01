package ru.schedulekemsu.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.domain.calendar.lessonsOn
import ru.schedulekemsu.app.domain.model.AccountType

internal class BrowserScheduleStorageTest : StorageFixture() {
  private val clock = object : NetworkClock by SystemNetworkClock {
    override fun epochMillis() = MONDAY * 86_400_000L
  }

  @Test
  fun browserResponsesRoundTripThroughPrivateCacheAndRoom(): Unit = runBlocking {
    val store = accountStore()
    val account = Session(
      "fixture-a",
      "a",
      "r",
      null,
      accountType = AccountType.STUDENT,
      cookies = listOf("accessToken=a; Path=/; Secure", "refreshToken=r; Path=/; Secure")
    )
    store.saveSession(account)
    store.saveObservedAcademicWeek(ObservedAcademicWeek(MONDAY, 3, Week.ODD))
    val fail = java.util.concurrent.atomic.AtomicBoolean()
    val fixture = object : EiosApiTestSupport() {
      fun api() = testApi(browser = true) { request ->
        if (fail.get()) {
          return@testApi request.reply(503, "{}")
        }
        val subject = when (request.url.encodedPath.substringAfterLast('/')) {
          "shedule" -> "Личное"
          "groupSchedule" -> "Группа"
          "prepScheduleById" -> "Преподаватель"
          else -> error("Unexpected request")
        }
        request.reply(
          200,
          """{"success":true,"groupName":"Личная","weekTypeList":[],
                    "weekDayList":[{"DayNum":1,"DayName":"Пн"},{"DayNum":2,"DayName":"Вт"}],
                    "coupleList":[{"Num":1,"Description":"08:30–10:00"}],
                    "table":[[{"coupleAll":[{"discName":"$subject","groupName":"Группа",
                    "prepName":"Иванов","auditoryName":"101","lessonType":"Лекция",
                    "startWeekNum":1,"endWeekNum":5}],"coupleOdd":[],"coupleEven":[]},
                    {"coupleAll":[],"coupleOdd":[],"coupleEven":[]}]]}"""
        )
      }
    }
    try {
      val graph = scheduleRepositoryTestGraph(fixture.api(), local = store, clock = clock)
      graph.authRepository.session = account
      val own = graph.ownScheduleRepository.refreshSchedules(null).single()
      assertTrue(own.choice.id < 0)
      val tables = listOf(
        own,
        graph.externalScheduleRepository.loadRequestedSchedule(group, false, MONDAY),
        graph.externalScheduleRepository.loadRequestedSchedule(teacher, false, MONDAY)
      )
      val calendar = graph.calendarRepository.readLocalAcademicCalendar()
      val expected = listOf("Личное", "Группа", "Преподаватель")
      fun checkDays(saved: List<TimeTable>) {
        assertEquals(
          expected,
          saved.map {
            it.lessonsOn(MONDAY, calendar)?.single()?.subject
          }
        )
        saved.forEach {
          assertEquals(emptyList<Lesson>(), it.lessonsOn(MONDAY + 1, calendar))
          assertNull(it.lessonsOn(MONDAY + 2, calendar))
          assertNull(it.lessonsOn(MONDAY + 21, calendar))
        }
      }
      checkDays(graph.cacheStore.saveSchedules(tables))
      fail.set(true)
      val failure = runCatching {
        graph.externalScheduleRepository.loadRequestedSchedule(teacher, false, MONDAY)
      }.exceptionOrNull()
      assertTrue(failure is EiosError)
      assertEquals(
        "Преподаватель",
        graph.cacheStore.readUniversitySchedule(teacher)
          ?.lessonsOn(MONDAY, calendar)?.single()?.subject
      )
      closeStores()
      val offline = accountStore()
      offline.readSession()
      checkDays(
        listOf(
          offline.readSchedules(account.login).single(),
          checkNotNull(offline.universitySchedule(group)),
          checkNotNull(offline.universitySchedule(teacher))
        )
      )
      offline.clearAccount()
      offline.saveSession(
        Session("fixture-b", null, null, null, accountType = AccountType.STUDENT)
      )
      assertTrue(offline.readSchedules("fixture-b").isEmpty())
      assertNotNull(offline.universitySchedule(teacher))
    } finally {
      fixture.closeApis()
    }
  }
}
