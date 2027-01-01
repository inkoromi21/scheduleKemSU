package ru.schedulekemsu.app

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.domain.calendar.DayScheduleResult
import ru.schedulekemsu.app.domain.calendar.ScheduleDateQuery
import ru.schedulekemsu.app.domain.calendar.lessonsOn
import ru.schedulekemsu.app.domain.model.AccountType

/**
 * Verifies disk persistence of a partially downloaded semester through Room (I.3a.7–I.3a.8):
 * week 1 succeeds and persists before week 2 fails; reopening Room retains week 1 without
 * falsely marking week 2 or the full semester as covered.
 */
internal class PartialSemesterRoomPersistenceTest : StorageFixture() {
  private val clock = object : NetworkClock by SystemNetworkClock {
    override fun epochMillis(): Long = MONDAY * DAY_MILLIS
  }

  @Test
  fun partialSemesterPersistsAcrossRoomReopenAfterSubsequentNetworkFailure(): Unit = runBlocking {
    val failSecondWeek = AtomicBoolean(true)
    val requestedWeeks = CopyOnWriteArrayList<String>()
    val account = Session(
      login = "fixture-partial",
      access = "access-partial",
      refresh = "refresh-partial",
      teacherName = null,
      accountType = AccountType.STUDENT,
    )
    val fixture = object : EiosApiTestSupport() {
      fun api(): EiosApi = testApi(
        coordinator = NetworkCoordinator(NetworkPolicy(), clock, jitter = { 0 }),
      ) { request ->
        when (request.url.encodedPath) {
          "/api/schedule/integration/currentDayInfo" -> request.reply(200, CURRENT_DAY_INFO)

          "/api/schedule/integration/weekList" -> request.reply(200, TWO_WEEK_LIST)

          "/api/schedule/integration/getGroupSheduleTable" -> {
            val weekId = request.url.parameters["semesterWeekId"].orEmpty()
            requestedWeeks += weekId
            when {
              weekId == "201" -> request.reply(200, tableBody("Первая неделя"))
              weekId == "202" && failSecondWeek.get() -> request.reply(500, "{}")
              weekId == "202" -> request.reply(200, tableBody("Вторая неделя"))
              else -> error("Unexpected semesterWeekId: $weekId")
            }
          }

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
    }

    try {
      val initialStore = accountStore()
      initialStore.saveSession(account)
      val initialGraph = scheduleRepositoryTestGraph(
        api = fixture.api(),
        local = initialStore,
        clock = clock,
      )
      initialGraph.authRepository.session = account

      val failure = runCatching {
        initialGraph.externalScheduleRepository.loadOpenedSemester(
          choice = group,
          cached = null,
          preferredDay = MONDAY,
          stillCurrent = { true },
        )
      }.exceptionOrNull()
      assertTrue("Expected EiosError, got $failure", failure is EiosError)
      assertEquals(
        "Unexpected weeks before failure ($failure)",
        listOf("201", "202"),
        requestedWeeks.toList(),
      )

      // Close Room completely and reopen a fresh LocalData / Room handle.
      closeStores()
      val reopenedStore = accountStore()
      val reopenedGraph = scheduleRepositoryTestGraph(
        api = fixture.api(),
        local = reopenedStore,
        clock = clock,
      )
      reopenedGraph.authRepository.session = account

      val calendar = reopenedGraph.calendarRepository.readLocalAcademicCalendar()
      assertNotNull(calendar.period)
      assertEquals(1, calendar.observedWeeks[MONDAY]?.number)

      val restored = checkNotNull(reopenedGraph.cacheStore.readUniversitySchedule(group))
      assertEquals(setOf(1), restored.weekTables.keys)
      val weekOneDay = ScheduleDateQuery.daySchedule(restored, MONDAY, calendar)
      assertTrue(
        "Expected Covered for week 1, got $weekOneDay",
        weekOneDay is DayScheduleResult.Covered,
      )
      assertEquals(
        listOf("Первая неделя"),
        (weekOneDay as DayScheduleResult.Covered).lessons.map(Lesson::subject),
      )

      val weekTwoDay = ScheduleDateQuery.daySchedule(restored, MONDAY + DAYS_IN_WEEK, calendar)
      assertTrue(
        "Week 2 must stay Uncovered after partial failure, got $weekTwoDay",
        weekTwoDay is DayScheduleResult.Uncovered,
      )
      assertNull(restored.lessonsOn(MONDAY + DAYS_IN_WEEK, calendar))

      // Subsequent retry after recovery must only request the missing week (202).
      requestedWeeks.clear()
      failSecondWeek.set(false)
      val resumed = reopenedGraph.externalScheduleRepository.loadOpenedSemester(
        choice = group,
        cached = restored,
        preferredDay = MONDAY,
        stillCurrent = { true },
      )
      assertTrue(resumed.complete)
      assertEquals(listOf("202"), requestedWeeks.toList())
      val completed = reopenedGraph.cacheStore.persistSchedules(resumed.tables)
        .first { table -> table.choice.key == group.key }
      assertEquals(setOf(1, 2), completed.weekTables.keys)
      val recoveredWeekTwo =
        ScheduleDateQuery.daySchedule(completed, MONDAY + DAYS_IN_WEEK, calendar)
      assertTrue(recoveredWeekTwo is DayScheduleResult.Covered)
      assertEquals(
        listOf("Вторая неделя"),
        (recoveredWeekTwo as DayScheduleResult.Covered).lessons.map(Lesson::subject),
      )
    } finally {
      fixture.closeApis()
    }
  }

  private fun tableBody(subject: String): String = """{"success":true,"result":{""" +
    """"WeekList":[{"DayNum":1,"DayName":"Понедельник"}],""" +
    """"CoupleList":[{"Num":1,"Description":"08:30–10:00"}],""" +
    """"Table":{"weekDay1":{"coupleAll1":[{"DiscName":"$subject","AuditoryName":"105"}],""" +
    """"coupleOdd1":[],"coupleEven1":[]}}}}"""

  private companion object {
    const val DAY_MILLIS = 86_400_000L
    const val DAYS_IN_WEEK = 7
    const val CURRENT_DAY_INFO =
      """{"success":true,"currentDay":{"weekNum":1,"weekType":"нечетная"}}"""
    const val TWO_WEEK_LIST =
      """{"success":true,"result":[{"Id":201,"Num":1},{"Id":202,"Num":2}]}"""
  }
}
