package ru.schedulekemsu.app.domain.calendar

import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.AcademicPeriod
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.FakeNetworkClock
import ru.schedulekemsu.app.Lesson
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.ObservedAcademicWeek
import ru.schedulekemsu.app.ScheduleDay
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleSnapshot
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.Week
import ru.schedulekemsu.app.WeekRange
import ru.schedulekemsu.app.academicPeriod
import ru.schedulekemsu.app.dayDataOn
import ru.schedulekemsu.app.lessonsOn
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.presentation.schedule.ScheduleDayActions
import ru.schedulekemsu.app.presentation.schedule.ScheduleDayRequest
import ru.schedulekemsu.app.presentation.schedule.ScheduleDayUiState
import ru.schedulekemsu.app.presentation.schedule.ScheduleDisplay
import ru.schedulekemsu.app.presentation.schedule.ScheduleVisit
import ru.schedulekemsu.app.presentation.schedule.loading.ScheduleLoadState
import ru.schedulekemsu.app.presentation.schedule.operation.OwnedJobRegistry
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleOperations
import ru.schedulekemsu.app.reply
import ru.schedulekemsu.app.scheduleRepositoryTestGraph

internal class ScheduleDateQueryTest : EiosApiTestSupport() {
  private fun json(source: String): JsonObject = Json.decodeFromString(source)

  private fun epochDay(year: Int, month: Int, dayOfMonth: Int): Int =
    LocalDate.of(year, month, dayOfMonth).toEpochDay().toInt()

  private fun browserSixDayBody(
    mondayCell: String = DEFAULT_MONDAY_CELL,
    tuesdayCell: String = EMPTY_CELL,
    wednesdayCell: String = DEFAULT_WEDNESDAY_CELL,
    thursdayCell: String = EMPTY_CELL,
    fridayCell: String = EMPTY_CELL,
    saturdayCell: String = EMPTY_CELL,
  ): JsonObject = json(
    """
    {
      "success": true,
      "groupName": "ПИ-251",
      "weekTypeList": [],
      "weekDayList": [
        {"DayNum": 1, "DayName": "Понедельник"},
        {"DayNum": 2, "DayName": "Вторник"},
        {"DayNum": 3, "DayName": "Среда"},
        {"DayNum": 4, "DayName": "Четверг"},
        {"DayNum": 5, "DayName": "Пятница"},
        {"DayNum": 6, "DayName": "Суббота"}
      ],
      "coupleList": [{"Num": 1, "Description": "08:30–10:00"}],
      "table": [[
        $mondayCell,
        $tuesdayCell,
        $wednesdayCell,
        $thursdayCell,
        $fridayCell,
        $saturdayCell
      ]]
    }
    """.trimIndent(),
  )

  private fun browserSnapshot(
    body: JsonObject = browserSixDayBody(),
    referenceDay: Int,
    referenceWeek: Int? = 1,
    week: Week? = Week.ODD,
    semesterId: Int? = null,
    personal: Boolean = true,
    receivedAt: Long? = 1_000L,
  ): ScheduleSnapshot = ScheduleSnapshot(
    id = 42,
    name = "ПИ-251",
    kind = ScheduleKind.GROUP,
    week = week,
    body = body,
    savedAt = "2026-09-07T10:00:00.000",
    personal = personal,
    referenceDay = referenceDay,
    referenceWeek = referenceWeek,
    receivedAt = receivedAt,
    firstDay = mondayOf(referenceDay),
    lastDay = mondayOf(referenceDay) + 6,
    storedPeriodKey = "browser:${mondayOf(referenceDay)}",
    semesterId = semesterId,
  )

  private fun semesterSetup(
    startMonday: Int,
    weekCount: Int,
    semesterKey: String = "semester:1",
    semesterId: Int? = 1,
    body: JsonObject = browserSixDayBody(),
    personal: Boolean = true,
    receivedAt: Long? = 1_000L,
  ): Pair<TimeTable, LocalAcademicCalendar> {
    val weeks = (1..weekCount).toList()
    val period = checkNotNull(academicPeriod(semesterKey, startMonday, 1, weeks))
    val anchor = ObservedAcademicWeek(startMonday, 1, Week.ODD)
    val calendar = LocalAcademicCalendar(period, mapOf(startMonday to anchor))
    val table = browserSnapshot(
      body = body,
      referenceDay = startMonday,
      referenceWeek = 1,
      week = Week.ODD,
      semesterId = semesterId,
      personal = personal,
      receivedAt = receivedAt,
    ).table()
    return table to calendar
  }

  @Test
  fun singleDayAndWeekQueryStayConsistentAcrossEveryDay() {
    val startMonday = epochDay(2026, 8, 31)
    val (table, calendar) = semesterSetup(startMonday, weekCount = 17)
    val week2Wednesday = startMonday + 9

    val singleDay = ScheduleDateQuery.daySchedule(table, week2Wednesday, calendar)
    assertTrue(singleDay is DayScheduleResult.Covered)
    val coveredDay = singleDay as DayScheduleResult.Covered
    assertEquals(2, coveredDay.weekNumber)
    assertEquals(Week.EVEN, coveredDay.parity)
    assertEquals(listOf("Физика"), coveredDay.lessons.map(Lesson::subject))

    val weekResult = ScheduleDateQuery.weekSchedule(table, week2Wednesday, calendar)
    assertTrue(weekResult.isValidRange)
    assertTrue(weekResult.isFullyCovered)
    assertEquals(7, weekResult.days.size)
    assertEquals(startMonday + 7, weekResult.fromDay)
    assertEquals(startMonday + 13, weekResult.toDay)
    assertEquals((startMonday + 7..startMonday + 13).toList(), weekResult.days.map { it.day })

    for (dayResult in weekResult.days) {
      assertEquals(dayResult, ScheduleDateQuery.daySchedule(table, dayResult.day, calendar))
      val covered = dayResult as DayScheduleResult.Covered
      assertEquals(covered.data, table.dayDataOn(dayResult.day, calendar))
      assertEquals(covered.lessons, table.lessonsOn(dayResult.day, calendar))
    }

    // Tuesday and Sunday have no classes on week 2 -> confirmed empty days.
    val tuesday = weekResult.days[1] as DayScheduleResult.Covered
    val sunday = weekResult.days[6] as DayScheduleResult.Covered
    assertTrue(tuesday.isEmpty)
    assertTrue(sunday.isEmpty)
  }

  @Test
  fun monthLengths28293031AndYearAndLeapTransitionsAreChronological() {
    // 2026-11 (30 days), 2026-12 (31 days), and transition into 2027-01.
    val autumnMonday = epochDay(2026, 8, 31)
    val (autumnTable, autumnCalendar) = semesterSetup(autumnMonday, weekCount = 20)

    val nov30 = ScheduleDateQuery.rangeSchedule(
      autumnTable,
      epochDay(2026, 11, 1),
      epochDay(2026, 11, 30),
      autumnCalendar,
    )
    assertTrue(nov30.isFullyCovered)
    assertEquals(30, nov30.days.size)

    val dec31 = ScheduleDateQuery.rangeSchedule(
      autumnTable,
      epochDay(2026, 12, 1),
      epochDay(2026, 12, 31),
      autumnCalendar,
    )
    assertTrue(dec31.isFullyCovered)
    assertEquals(31, dec31.days.size)

    // Year transition: 2026-12-28 (Monday, week 18 EVEN) -> 2027-01-04 (Monday, week 19 ODD).
    val yearCrossing = ScheduleDateQuery.rangeSchedule(
      autumnTable,
      epochDay(2026, 12, 28),
      epochDay(2027, 1, 4),
      autumnCalendar,
    )
    assertTrue(yearCrossing.isFullyCovered)
    assertEquals(8, yearCrossing.days.size)
    assertEquals(18, (yearCrossing.days.first() as DayScheduleResult.Covered).weekNumber)
    assertEquals(Week.EVEN, (yearCrossing.days.first() as DayScheduleResult.Covered).parity)
    assertEquals(19, (yearCrossing.days.last() as DayScheduleResult.Covered).weekNumber)
    assertEquals(Week.ODD, (yearCrossing.days.last() as DayScheduleResult.Covered).parity)

    // Non-leap February 2027 (28 days).
    val spring2027Monday = epochDay(2027, 2, 1)
    val (spring2027Table, spring2027Calendar) = semesterSetup(spring2027Monday, weekCount = 16)
    val feb28 = ScheduleDateQuery.rangeSchedule(
      spring2027Table,
      epochDay(2027, 2, 1),
      epochDay(2027, 2, 28),
      spring2027Calendar,
    )
    assertTrue(feb28.isFullyCovered)
    assertEquals(28, feb28.days.size)

    // Leap February 2028 (29 days) + transition Feb 28 -> Feb 29 -> Mar 1.
    val spring2028Monday = epochDay(2028, 1, 31)
    val (spring2028Table, spring2028Calendar) = semesterSetup(spring2028Monday, weekCount = 16)
    val feb29 = ScheduleDateQuery.rangeSchedule(
      spring2028Table,
      epochDay(2028, 2, 1),
      epochDay(2028, 2, 29),
      spring2028Calendar,
    )
    assertTrue(feb29.isFullyCovered)
    assertEquals(29, feb29.days.size)

    val leapTransition = ScheduleDateQuery.rangeSchedule(
      spring2028Table,
      epochDay(2028, 2, 28),
      epochDay(2028, 3, 1),
      spring2028Calendar,
    )
    assertTrue(leapTransition.isFullyCovered)
    assertEquals(3, leapTransition.days.size)
    // 2028-02-28 is Monday of week 5 (ODD), 2028-02-29 is Tuesday, 2028-03-01 is Wednesday.
    val feb28Day = leapTransition.days[0] as DayScheduleResult.Covered
    val feb29Day = leapTransition.days[1] as DayScheduleResult.Covered
    val mar1Day = leapTransition.days[2] as DayScheduleResult.Covered
    assertEquals(5, feb28Day.weekNumber)
    assertEquals(Week.ODD, feb28Day.parity)
    assertEquals(listOf("Математика", "История"), feb28Day.lessons.map(Lesson::subject))
    assertEquals(5, feb29Day.weekNumber)
    assertTrue(feb29Day.isEmpty)
    assertEquals(5, mar1Day.weekNumber)
    assertEquals(emptyList<String>(), mar1Day.lessons.map(Lesson::subject))
  }

  @Test
  fun semesterBoundariesSemesterSwitchInterSemesterGapAndPartialWeek() {
    val sem1Monday = epochDay(2026, 8, 31)
    val sem1LastDay = sem1Monday + 13
    val sem2Monday = epochDay(2026, 9, 28)
    val sem2Period = AcademicPeriod("semester:2", sem2Monday, sem2Monday + 27, sem2Monday)

    val sem1Archive = TimeTable(
      ScheduleSnapshot(
        id = 42,
        name = "ПИ-251",
        kind = ScheduleKind.GROUP,
        week = Week.ODD,
        body = JsonObject(emptyMap()),
        savedAt = "2026-08-31T08:00:00.000",
        personal = false,
        referenceDay = sem1Monday,
        referenceWeek = 1,
        semesterWeeks = listOf(1, 2),
        receivedAt = 100L,
        semesterId = 1,
        firstDay = sem1Monday,
        lastDay = sem1LastDay,
        storedPeriodKey = "semester:1",
      ),
      listOf(
        ScheduleDay(
          "Понедельник",
          listOf(
            Lesson(
              1,
              "08:30–10:00",
              Week.BOTH,
              "Архивный курс",
              weeks = WeekRange.Bounded(1, 2),
            ),
          ),
          1,
        ),
      ),
    )

    val sem2Current = browserSnapshot(
      referenceDay = sem2Monday,
      referenceWeek = 1,
      week = Week.ODD,
      semesterId = 2,
      receivedAt = 200L,
    ).table().withPreviousPeriods(listOf(sem1Archive))

    val calendar = LocalAcademicCalendar(
      period = sem2Period,
      observedWeeks = mapOf(sem2Monday to ObservedAcademicWeek(sem2Monday, 1, Week.ODD)),
    )

    // Query across: archived sem1 last Monday -> inter-semester gap -> sem2 first week.
    val span = ScheduleDateQuery.rangeSchedule(
      sem2Current,
      sem1Monday + 7,
      sem2Monday + 2,
      calendar,
    )
    assertTrue(span.isValidRange)
    assertFalse(span.isFullyCovered)

    // Archived semester 1 Monday (week 2) is covered from previousPeriods.
    val sem1Week2Monday = span.days.first() as DayScheduleResult.Covered
    assertEquals(listOf("Архивный курс"), sem1Week2Monday.lessons.map(Lesson::subject))

    // Inter-semester gap days (sem1LastDay + 1 until sem2Monday) are strictly Uncovered.
    val gapDays = span.days.filter { it.day in (sem1LastDay + 1) until sem2Monday }
    assertEquals(14, gapDays.size)
    assertTrue(
      gapDays.all { result ->
        result is DayScheduleResult.Uncovered &&
          result.reason == ScheduleUncoveredReason.OUTSIDE_COVERAGE
      },
    )

    // Semester 2 Monday is covered by the new matrix.
    val sem2Day1 = span.days.first { it.day == sem2Monday } as DayScheduleResult.Covered
    assertEquals(1, sem2Day1.weekNumber)
    assertEquals(listOf("Математика", "История"), sem2Day1.lessons.map(Lesson::subject))

    // Incompatible semester browser matrix (semesterId=1 queried under semester:2) is Uncovered.
    val sem1BrowserOnly = browserSnapshot(
      referenceDay = sem2Monday,
      referenceWeek = 1,
      week = Week.ODD,
      semesterId = 1,
    ).table()
    val incompatible = ScheduleDateQuery.daySchedule(sem1BrowserOnly, sem2Monday, calendar)
    assertEquals(
      DayScheduleResult.Uncovered(sem2Monday, ScheduleUncoveredReason.INCOMPATIBLE_CALENDAR),
      incompatible,
    )

    // Partially covered week: period starts on Wednesday -> Mon/Tue Uncovered, Wed..Sun Covered.
    val partialPeriod = AcademicPeriod(
      key = "semester:2",
      firstDay = sem2Monday + 2,
      lastDay = sem2Monday + 27,
      observedDay = sem2Monday + 2,
    )
    val partialCalendar = LocalAcademicCalendar(
      period = partialPeriod,
      observedWeeks = mapOf(sem2Monday + 2 to ObservedAcademicWeek(sem2Monday + 2, 1, Week.ODD)),
    )
    val partialTable = browserSnapshot(
      referenceDay = sem2Monday + 2,
      referenceWeek = 1,
      week = Week.ODD,
      semesterId = 2,
      receivedAt = 250L,
    ).table()
    val partialWeek = ScheduleDateQuery.weekSchedule(partialTable, sem2Monday, partialCalendar)
    assertEquals(2, partialWeek.uncoveredDays.size)
    assertEquals(5, partialWeek.coveredDays.size)
    assertTrue(
      partialWeek.uncoveredDays.all { it.reason == ScheduleUncoveredReason.OUTSIDE_COVERAGE },
    )
  }

  @Test
  fun unknownWeekCorruptedDataMissingColumnAndConflictingCalendarAreDistinguished() {
    val startMonday = epochDay(2026, 8, 31)

    // 1. Unknown week number: Bounded lesson -> Uncovered(INDETERMINATE_DATA), NOT active or empty.
    val unknownWeekTable = browserSnapshot(
      body = browserSixDayBody(
        mondayCell =
          """{"coupleAll":[{"DiscName":"Ограниченная","minWeekNum":1,"maxWeekNum":10}],""" +
            """"coupleOdd":[],"coupleEven":[]}""",
        tuesdayCell = """{"coupleAll":[{"DiscName":"Всегда"}],"coupleOdd":[],"coupleEven":[]}""",
        wednesdayCell = """{"coupleAll":[],"coupleOdd":[{"DiscName":"Только нечётная"}],""" +
          """"coupleEven":[]}""",
        thursdayCell = EMPTY_CELL,
      ),
      referenceDay = startMonday,
      referenceWeek = null,
      week = null,
    ).table()
    val noCalendar = LocalAcademicCalendar(null, emptyMap())

    assertEquals(
      DayScheduleResult.Uncovered(startMonday, ScheduleUncoveredReason.INDETERMINATE_DATA),
      ScheduleDateQuery.daySchedule(unknownWeekTable, startMonday, noCalendar),
    )
    val tuesdayAllWeeks = ScheduleDateQuery.daySchedule(
      unknownWeekTable,
      startMonday + 1,
      noCalendar,
    ) as DayScheduleResult.Covered
    assertEquals(listOf("Всегда"), tuesdayAllWeeks.lessons.map(Lesson::subject))

    assertEquals(
      DayScheduleResult.Uncovered(startMonday + 2, ScheduleUncoveredReason.INDETERMINATE_DATA),
      ScheduleDateQuery.daySchedule(unknownWeekTable, startMonday + 2, noCalendar),
    )
    val thursdayEmpty = ScheduleDateQuery.daySchedule(
      unknownWeekTable,
      startMonday + 3,
      noCalendar,
    ) as DayScheduleResult.Covered
    assertTrue(thursdayEmpty.isEmpty)

    // Next week without calendar anchor -> Uncovered(MISSING_CALENDAR_ANCHOR).
    assertEquals(
      DayScheduleResult.Uncovered(startMonday + 7, ScheduleUncoveredReason.MISSING_CALENDAR_ANCHOR),
      ScheduleDateQuery.daySchedule(unknownWeekTable, startMonday + 7, noCalendar),
    )

    // 2. Corrupted range: only invalid -> Uncovered(CORRUPTED_DATA);
    // valid + invalid -> Covered(hasCorruptedLessons = true).
    val (corruptedTable, calendar) = semesterSetup(
      startMonday = startMonday,
      weekCount = 16,
      body = browserSixDayBody(
        mondayCell = """{"coupleAll":[{"DiscName":"Сломанная","minWeekNum":10,"maxWeekNum":5}],""" +
          """"coupleOdd":[],"coupleEven":[]}""",
        tuesdayCell = """{"coupleAll":[{"DiscName":"Живая","minWeekNum":1,"maxWeekNum":16},""" +
          """{"DiscName":"Сломанная","minWeekNum":0,"maxWeekNum":16}],""" +
          """"coupleOdd":[],"coupleEven":[]}""",
        wednesdayCell = """{"coupleAll":[{"DiscName":"Завершённая","minWeekNum":1,""" +
          """"maxWeekNum":1}],"coupleOdd":[],"coupleEven":[]}""",
      ),
    )
    assertEquals(
      DayScheduleResult.Uncovered(startMonday, ScheduleUncoveredReason.CORRUPTED_DATA),
      ScheduleDateQuery.daySchedule(corruptedTable, startMonday, calendar),
    )
    val mixedDay = ScheduleDateQuery.daySchedule(
      corruptedTable,
      startMonday + 1,
      calendar,
    ) as DayScheduleResult.Covered
    assertEquals(listOf("Живая"), mixedDay.lessons.map(Lesson::subject))
    assertTrue(mixedDay.hasCorruptedLessons)

    // Finished discipline on week 2 -> confirmed empty day (hasCorruptedLessons=false).
    val finishedDay = ScheduleDateQuery.daySchedule(
      corruptedTable,
      startMonday + 9,
      calendar,
    ) as DayScheduleResult.Covered
    assertTrue(finishedDay.isEmpty)
    assertFalse(finishedDay.hasCorruptedLessons)

    // 3. Missing teaching day column in partial browser matrix -> Uncovered(MISSING_SCHEDULE_DATA).
    val partialColumnsBody = json(
      """
      {
        "success": true,
        "groupName": "ПИ-251",
        "weekTypeList": [],
        "weekDayList": [{"DayNum": 1, "DayName": "Понедельник"}],
        "coupleList": [{"Num": 1, "Description": "08:30–10:00"}],
        "table": [[$DEFAULT_MONDAY_CELL]]
      }
      """.trimIndent(),
    )
    val (partialColumnsTable, partialCal) = semesterSetup(
      startMonday = startMonday,
      weekCount = 16,
      body = partialColumnsBody,
    )
    assertEquals(
      DayScheduleResult.Uncovered(startMonday + 1, ScheduleUncoveredReason.MISSING_SCHEDULE_DATA),
      ScheduleDateQuery.daySchedule(partialColumnsTable, startMonday + 1, partialCal),
    )

    // 4. Conflicting calendar observations -> Uncovered(CONFLICTING_CALENDAR).
    val conflictingCalendar = LocalAcademicCalendar(
      period = calendar.period,
      observedWeeks = mapOf(
        startMonday to ObservedAcademicWeek(startMonday, 1, Week.ODD),
        startMonday + 1 to ObservedAcademicWeek(startMonday + 1, 2, Week.EVEN),
      ),
    )
    assertEquals(
      DayScheduleResult.Uncovered(startMonday, ScheduleUncoveredReason.CONFLICTING_CALENDAR),
      ScheduleDateQuery.daySchedule(corruptedTable, startMonday, conflictingCalendar),
    )

    // 5. Null table -> Uncovered(NO_SCHEDULE).
    assertEquals(
      DayScheduleResult.Uncovered(startMonday, ScheduleUncoveredReason.NO_SCHEDULE),
      ScheduleDateQuery.daySchedule(null, startMonday, calendar),
    )
  }

  @Test
  fun reversedExcessiveAndExtremeRangesDoNotHangOrOverflow() {
    val startMonday = epochDay(2026, 8, 31)
    val (table, calendar) = semesterSetup(startMonday, weekCount = 16)

    val reversed = ScheduleDateQuery.rangeSchedule(table, startMonday + 5, startMonday, calendar)
    assertFalse(reversed.isValidRange)
    assertTrue(reversed.isEmpty)
    assertFalse(reversed.isFullyCovered)

    val tooLarge = ScheduleDateQuery.rangeSchedule(
      table,
      startMonday,
      startMonday + ScheduleDateQuery.MAX_RANGE_DAYS,
      calendar,
    )
    assertFalse(tooLarge.isValidRange)
    assertTrue(tooLarge.isEmpty)

    val extremeOverflow = ScheduleDateQuery.rangeSchedule(
      table,
      Int.MIN_VALUE,
      Int.MAX_VALUE,
      calendar,
    )
    assertFalse(extremeOverflow.isValidRange)
    assertTrue(extremeOverflow.isEmpty)

    val extremeWeek = ScheduleDateQuery.weekSchedule(table, Int.MAX_VALUE, calendar)
    assertFalse(extremeWeek.isValidRange)
    assertTrue(extremeWeek.isEmpty)
  }

  @Test
  fun projectionSeparatesEmptyMissingAndSavedDataWithRefreshWarning() {
    val monday = epochDay(2026, 8, 31)
    val (table, calendar) = semesterSetup(monday, weekCount = 16)
    val key = table.choice.key
    val state = ScheduleDisplay(
      hasSession = true,
      schedule = table,
      academicPeriod = calendar.period,
      observedWeeks = calendar.observedWeeks,
      refreshErrors = setOf(key),
      refreshMessages = mapOf(key to "Ошибка обновления"),
    )
    val saved = ScheduleDayUiState(state, monday)
    assertEquals("Математика", saved.lessons.first().subject)
    assertEquals(1, saved.academicWeek?.number)
    assertEquals("Ошибка обновления", saved.refreshWarning)
    assertEquals(saved.refreshWarning, saved.status)
    assertEquals(null, saved.emptyWarning)
    assertTrue(saved.refreshFailed)
    assertFalse(saved.loading)
    val empty = ScheduleDayUiState(state, monday + 1)
    assertTrue(empty.result is DayScheduleResult.Covered)
    assertTrue(empty.lessons.isEmpty())
    assertEquals("В сохранённом расписании занятий нет.", empty.emptyWarning)
    assertFalse(empty.missing)
    assertFalse(empty.loading)
    assertFalse(empty.needsEnsure)
    val outside = ScheduleDayUiState(state, monday + 16 * 7)
    assertTrue(outside.afterSemester)
    assertFalse(outside.canRefresh)
    assertFalse(outside.needsEnsure)
    val absent = state.copy(schedule = null, scheduleVisit = ScheduleVisit(1, monday, table.choice))
    val missing = ScheduleDayUiState(absent, monday)
    val result = missing.result as DayScheduleResult.Uncovered
    assertEquals(ScheduleUncoveredReason.NO_SCHEDULE, result.reason)
    assertTrue(missing.missing)
    assertTrue(missing.needsEnsure)
    val request = ScheduleDayRequest(key, monday)
    val loading = ScheduleDayUiState(absent.copy(dayLoads = mapOf(key to request)), monday)
    assertTrue(loading.loading)
    assertFalse(loading.needsEnsure)
    val failed = ScheduleDayUiState(
      absent.copy(dayLoadFailures = setOf(request), dayMessages = mapOf(request to "Ошибка")),
      monday,
    )
    assertTrue(failed.canRefresh)
    assertFalse(failed.needsEnsure)
    assertFalse(failed.loading)
    assertEquals("Ошибка", failed.missingMessage)
  }

  @Test
  fun repositoryBrowsingInsideCoveredMatrixMakesZeroNetworkRequestsWhilePreservingTtl() =
    runBlocking {
      val paths = CopyOnWriteArrayList<String>()
      val startMonday = epochDay(2026, 8, 31)
      val clock = FakeNetworkClock(1_796_363_400_000L)
      val policy = NetworkPolicy(
        scheduleSyncInterval = 1.hours,
        relatedScheduleSyncInterval = 24.hours,
      )
      val api = testApi(browser = true) { request ->
        paths += request.url.encodedPath
        when (request.url.encodedPath) {
          "/api/schedule/integration/groupSchedule" ->
            request.reply(200, browserSixDayBody().toString())

          "/api/schedule/integration/currentDayInfo" -> request.reply(
            200,
            """{"success":true,"currentDay":{"weekNum":1,"weekType":"нечетная",""" +
              """"currentDate":"31.08.2026","currentDay":"Понедельник","currentDayNum":1,""" +
              """"startOfWeek":"31.08.2026","endOfWeek":"06.09.2026"}}""",
          )

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
      val graph = scheduleRepositoryTestGraph(api, policy = policy, clock = clock)
      val authRepository = graph.authRepository
      val repository = graph.externalScheduleRepository
      authRepository.session = Session(
        login = "student-1",
        access = "a",
        refresh = "r",
        teacherName = null,
        accountType = AccountType.STUDENT,
        cookies = listOf(
          "accessToken=a; Path=/; Secure; HttpOnly",
          "refreshToken=r; Path=/; Secure; HttpOnly",
        ),
      )

      val (cachedGroup, calendar) = semesterSetup(
        startMonday = startMonday,
        weekCount = 16,
        personal = false,
        receivedAt = clock.epochMillis(),
      )
      val groupChoice = Choice(42, "ПИ-251", ScheduleKind.GROUP)
      val account = checkNotNull(authRepository.currentAccount())
      val screen = MutableStateFlow(
        ScheduleDisplay(
          account = account,
          hasSession = true,
          schedule = cachedGroup,
          academicPeriod = calendar.period,
          observedWeeks = calendar.observedWeeks,
        ),
      )
      val operations = ScheduleOperations(OwnedJobRegistry(), authRepository::currentAccount) { 0L }
      operations.admit(account)
      val actions = ScheduleDayActions(
        scope = this,
        loads = ScheduleLoadState(screen, operations),
        authRepository = authRepository,
        cacheStore = graph.cacheStore,
        directoryRepository = graph.directoryRepository,
        externalScheduleRepository = repository,
        online = { true },
        accountStorageContextProvider = { EmptyCoroutineContext },
        retryInitialSchedule = { error("Unexpected initial synchronization") },
        warmOpenedSemester = { _, _ -> error("Unexpected warmup") },
        refreshCalendar = { _, current -> graph.cacheStore.refreshLocalCalendar(current) },
        navigate = { _, _ -> error("Unexpected navigation") },
        diagnosticLog = {},
      )

      // Navigating across 31 days (full month + multiple weeks) inside covered semester: 0 requests.
      val monthRange = ScheduleDateQuery.rangeSchedule(
        cachedGroup,
        epochDay(2026, 9, 1),
        epochDay(2026, 10, 1),
        calendar,
      )
      assertTrue(monthRange.isFullyCovered)
      for (dayResult in monthRange.days) {
        assertTrue(ScheduleDateQuery.isDayCovered(cachedGroup, dayResult.day, calendar))
        screen.value = screen.value.withSelectedDay(dayResult.day)
        val day = ScheduleDayUiState(screen.value, dayResult.day)
        assertFalse(day.needsEnsure)
        assertFalse(day.loading)
        assertEquals(dayResult, day.result)
        actions.ensureScheduleDay(groupChoice, dayResult.day)
        assertEquals(cachedGroup, screen.value.visibleSchedule)
        assertTrue(screen.value.dayLoads.isEmpty())
      }
      assertEquals(0, paths.size)

      // Fresh related schedule inside TTL does not trigger background open refresh.
      assertFalse(repository.shouldRefreshOnOpen(cachedGroup, startMonday + 7, calendar))

      // After TTL expires, coverage is still true, AND TTL refresh policy still triggers!
      clock.advanceBy(25.hours)
      assertTrue(ScheduleDateQuery.isDayCovered(cachedGroup, startMonday + 7, calendar))
      assertTrue(repository.shouldRefreshOnOpen(cachedGroup, startMonday + 7, calendar))
      assertEquals(0, paths.size)

      // Explicit DAY request beyond the cached matrix must reach the production loader.
      val uncoveredDay = startMonday + 16 * 7
      assertFalse(ScheduleDateQuery.isDayCovered(cachedGroup, uncoveredDay, calendar))
      screen.value = screen.value.withSelectedDay(uncoveredDay)
      assertFalse(repository.shouldRefreshOnOpen(cachedGroup, uncoveredDay, calendar))

      actions.ensureScheduleDay(groupChoice, uncoveredDay)
      assertTrue(groupChoice.key in screen.value.dayLoads)
      withTimeout(5_000) { screen.first { it.dayLoads.isEmpty() } }
      assertEquals(uncoveredDay, screen.value.selectedDay)
      assertEquals(
        listOf(
          "/api/schedule/integration/groupSchedule",
          "/api/schedule/integration/currentDayInfo",
        ),
        paths,
      )
    }

  private companion object {
    const val EMPTY_CELL = """{"coupleAll":[],"coupleOdd":[],"coupleEven":[]}"""
    const val DEFAULT_MONDAY_CELL =
      """{"coupleAll":[{"DiscName":"Математика","minWeekNum":1,"maxWeekNum":16}],""" +
        """"coupleOdd":[{"DiscName":"История","minWeekNum":1,"maxWeekNum":15}],""" +
        """"coupleEven":[]}"""
    const val DEFAULT_WEDNESDAY_CELL =
      """{"coupleAll":[],"coupleOdd":[],""" +
        """"coupleEven":[{"DiscName":"Физика","minWeekNum":2,"maxWeekNum":14}]}"""
  }
}
