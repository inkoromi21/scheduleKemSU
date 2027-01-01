package ru.schedulekemsu.app

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.domain.calendar.lessonsOn
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.room.RoomUniversityStorage
import ru.schedulekemsu.app.room.UniversityRoomDatabase

internal class WeekRangeStorageCompatibilityTest : StorageFixture() {
  private fun json(source: String): JsonObject = Json.decodeFromString(source)

  private fun browserBodyWithAllRangeKinds(): JsonObject = json(
    """
    {
      "success": true,
      "groupName": "${group.name}",
      "weekTypeList": [],
      "weekDayList": [
        {"DayNum": 1, "DayName": "Понедельник"},
        {"DayNum": 2, "DayName": "Вторник"}
      ],
      "coupleList": [{"Num": 1, "Description": "08:30–10:00"}],
      "table": [[
        {
          "coupleAll": [
            {"DiscName": "Без границ", "minWeekNum": null, "maxWeekNum": null},
            {"DiscName": "Диапазон 1..16", "minWeekNum": 1, "maxWeekNum": 16},
            {"DiscName": "Нулевая 0..16", "minWeekNum": 0, "maxWeekNum": 16},
            {"DiscName": "Обратный 10..5", "minWeekNum": 10, "maxWeekNum": 5},
            {"DiscName": "Одна граница 5..null", "minWeekNum": 5, "maxWeekNum": null}
          ],
          "coupleOdd": [],
          "coupleEven": []
        },
        {"coupleAll": [], "coupleOdd": [], "coupleEven": []}
      ]]
    }
    """.trimIndent(),
  )

  @Test
  fun roomAndLegacyDbRoundTripAllBoundedAndInvalidWeekRanges() {
    val roomDb = UniversityRoomDatabase.inMemory(context)
    val roomStorage = RoomUniversityStorage(roomDb)
    val legacyStorage = database()
    try {
      val snapshot = ScheduleSnapshot(
        id = group.id,
        name = group.name,
        kind = ScheduleKind.GROUP,
        week = Week.ODD,
        body = JsonObject(emptyMap()),
        savedAt = "2027-07-05T10:00:00.000",
        personal = false,
        referenceDay = MONDAY,
        referenceWeek = 3,
        receivedAt = 500L,
        firstDay = MONDAY,
        lastDay = MONDAY + 6,
        storedPeriodKey = "browser:$MONDAY",
      )
      val lessons = listOf(
        Lesson(1, "08:30–10:00", Week.BOTH, "Все недели", weeks = WeekRange.AllWeeks),
        Lesson(1, "08:30–10:00", Week.BOTH, "Семестр 1..16", weeks = WeekRange.Bounded(1, 16)),
        Lesson(1, "08:30–10:00", Week.BOTH, "Повреждённая", weeks = WeekRange.Invalid),
      )
      val table = TimeTable(
        snapshot,
        listOf(
          ScheduleDay("Понедельник", lessons, 1),
          ScheduleDay("Вторник", emptyList(), 2),
        ),
      )
      roomStorage.saveSchedules(listOf(table))
      legacyStorage.saveSchedules(listOf(table))

      val calendar = LocalAcademicCalendar(
        period = null,
        observedWeeks = mapOf(MONDAY to ObservedAcademicWeek(MONDAY, 3, Week.ODD)),
      )
      for (loaded in listOf(roomStorage.schedule(group), legacyStorage.schedule(group))) {
        val restored = requireNotNull(loaded)
        val bySubject = restored.days.first().lessons.associate { it.subject to it.weeks }
        assertEquals(WeekRange.AllWeeks, bySubject["Все недели"])
        assertEquals(WeekRange.Bounded(1, 16), bySubject["Семестр 1..16"])
        assertEquals(WeekRange.Invalid, bySubject["Повреждённая"])
        assertEquals(
          listOf("Все недели", "Семестр 1..16"),
          restored.lessonsOn(MONDAY, calendar)?.map(Lesson::subject),
        )
        assertEquals(emptyList<Lesson>(), restored.lessonsOn(MONDAY + 1, calendar))
      }
    } finally {
      roomStorage.close()
    }
  }

  @Test
  fun legacyRoomV8NullAndCorruptedRowsDecodeSafelyAndRefreshReplacesThem() {
    createV7(context.getDatabasePath(UNIVERSITY_SCHEDULE_DB))
    val roomDb = UniversityRoomDatabase.openApplication(context)
    val roomStorage = RoomUniversityStorage(roomDb)
    try {
      // Frozen v7-data.sql migrated to Room v8 has (NULL, NULL) and (1, 2) rows in week 1 slice.
      val migrated = requireNotNull(roomStorage.schedule(group))
      val migratedWeek1 = migrated.weekTables.getValue(1)
      val migratedBySubject = migratedWeek1.days.first().lessons.associate {
        it.subject to it.weeks
      }
      assertEquals(WeekRange.Bounded(1, 2), migratedBySubject["Модели"])
      assertEquals(WeekRange.AllWeeks, migratedBySubject["Практика, п/г 3"])

      // Simulate corrupted partial/reversed bounds left directly in SQLite lesson rows.
      val sql = roomDb.openHelper.writableDatabase
      sql.execSQL("UPDATE lesson SET first_week = 5, last_week = NULL WHERE id = 63")
      sql.execSQL("UPDATE lesson SET first_week = NULL, last_week = 5 WHERE id = 64")

      val corrupted = requireNotNull(roomStorage.schedule(group))
      val corruptedWeek1 = corrupted.weekTables.getValue(1)
      val corruptedBySubject = corruptedWeek1.days.first().lessons.associate {
        it.subject to it.weeks
      }
      assertEquals(WeekRange.Invalid, corruptedBySubject["Практика, п/г 3"])
      assertEquals(WeekRange.Invalid, corruptedBySubject["Семинар"])
      assertEquals(
        listOf("Модели"),
        corrupted.lessonsOn(MONDAY, roomStorage.activePeriod())?.map(Lesson::subject),
      )

      // Subsequent normal schedule save replaces stale/corrupted rows cleanly.
      val refreshed = ScheduleSnapshot(
        id = group.id,
        name = group.name,
        kind = ScheduleKind.GROUP,
        week = Week.ODD,
        body = browserBodyWithAllRangeKinds(),
        savedAt = "2027-07-05T12:00:00.000",
        personal = false,
        referenceDay = MONDAY,
        referenceWeek = 3,
        receivedAt = 1_000L,
        firstDay = MONDAY,
        lastDay = MONDAY + 6,
        storedPeriodKey = "browser:$MONDAY",
      ).table()
      roomStorage.saveSchedules(listOf(refreshed))

      val calendar = LocalAcademicCalendar(
        period = null,
        observedWeeks = mapOf(MONDAY to ObservedAcademicWeek(MONDAY, 3, Week.ODD)),
      )
      val afterRefresh = requireNotNull(roomStorage.schedule(group))
      assertEquals(
        listOf("Без границ", "Диапазон 1..16"),
        afterRefresh.lessonsOn(MONDAY, calendar)?.map(Lesson::subject),
      )
    } finally {
      roomStorage.close()
    }
  }

  @Test
  fun accountSchedulesBinPreservesWeekRangeSemanticsAndAccountIsolation(): Unit = runBlocking {
    val store = accountStore()
    val accountA = Session(
      login = "calendar-a",
      access = "a",
      refresh = "r",
      teacherName = null,
      accountType = AccountType.STUDENT,
    )
    store.saveSession(accountA)
    store.saveObservedAcademicWeek(ObservedAcademicWeek(MONDAY, 3, Week.ODD))

    val personalTable = ScheduleSnapshot(
      id = -11,
      name = group.name,
      kind = ScheduleKind.GROUP,
      week = Week.ODD,
      body = browserBodyWithAllRangeKinds(),
      savedAt = "2027-07-05T10:00:00.000",
      personal = true,
      referenceDay = MONDAY,
      referenceWeek = 3,
      receivedAt = 700L,
      firstDay = MONDAY,
      lastDay = MONDAY + 6,
      storedPeriodKey = "browser:$MONDAY",
    ).table()
    val sharedTable = personalTable.snapshot.copy(id = group.id, personal = false).table()
    store.saveSchedules(accountA.login, listOf(personalTable, sharedTable))
    closeStores()

    val reopened = accountStore()
    assertNotNull(reopened.readSession())
    val calendar = reopened.cachedCalendar()
    val restoredPersonal = reopened.readSchedules(accountA.login).single()
    val restoredShared = requireNotNull(reopened.universitySchedule(group))

    for (table in listOf(restoredPersonal, restoredShared)) {
      val bySubject = table.days.first().lessons.associate { it.subject to it.weeks }
      assertEquals(WeekRange.AllWeeks, bySubject["Без границ"])
      assertEquals(WeekRange.Bounded(1, 16), bySubject["Диапазон 1..16"])
      assertEquals(WeekRange.Invalid, bySubject["Нулевая 0..16"])
      assertEquals(WeekRange.Invalid, bySubject["Обратный 10..5"])
      assertEquals(WeekRange.Invalid, bySubject["Одна граница 5..null"])
      assertEquals(
        listOf("Без границ", "Диапазон 1..16"),
        table.lessonsOn(MONDAY, calendar)?.map(Lesson::subject),
      )
    }

    // Account isolation: switching account must not expose account-a personal schedules.
    reopened.clearAccount()
    reopened.saveSession(
      Session("calendar-b", null, null, null, accountType = AccountType.STUDENT),
    )
    assertTrue(reopened.readSchedules("calendar-b").isEmpty())
    assertNotNull(reopened.universitySchedule(group))
  }
}
