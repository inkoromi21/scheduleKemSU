package ru.schedulekemsu.app

import android.database.sqlite.SQLiteConstraintException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test
import ru.schedulekemsu.app.room.RoomUniversityStorage
import ru.schedulekemsu.app.room.UniversityRoomDatabase
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class RoomScheduleCacheTest : StorageFixture() {
    private val name = "frozen-v7.db"
    private lateinit var old: UniversityScheduleDb
    private lateinit var db: UniversityRoomDatabase
    private lateinit var room: UniversityStorage

    private fun compare(seed: Boolean, block: () -> Unit) {
        if (seed) {
            createV7(context.getDatabasePath(UNIVERSITY_SCHEDULE_DB))
            createV7(context.getDatabasePath(name))
        }
        old = database()
        db = if (seed) UniversityRoomDatabase.existing(context, name) else UniversityRoomDatabase.inMemory(context)
        room = RoomUniversityStorage(db)
        try {
            assertEquals(8, db.openHelper.writableDatabase.version)
            block()
            assertEquals(listOf(listOf("ok")), rows("PRAGMA integrity_check"))
            assertTrue(rows("PRAGMA foreign_key_check").isEmpty())
        } finally {
            room.close()
            closeStores()
        }
    }

    private fun both(block: () -> Unit) {
        compare(false, block)
        resetStorage()
        compare(true, block)
    }

    private fun reopen() {
        room.close()
        assertFalse(db.isOpen)
        closeStores()
        old = database()
        db = UniversityRoomDatabase.existing(context, name)
        room = RoomUniversityStorage(db)
    }

    private fun rows(sql: String) = db.openHelper.writableDatabase.query(sql).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add((0 until cursor.columnCount).map { cursor.getString(it) })
        }
    }

    private fun compareTables() {
        val sqlite = old.readableDatabase
        val tables = sqlite.rows("""SELECT name FROM sqlite_master WHERE type='table'
            AND name NOT GLOB 'sqlite_*' AND name != 'android_metadata'""")
        assertEquals(19, tables.size)
        for ((table) in tables) {
            val keys = sqlite.rows("PRAGMA table_info($table)").filter { it[5] != "0" }
                .sortedBy { it[5]!!.toInt() }.joinToString { "`${it[1]}`" }
            val sql = "SELECT * FROM $table ORDER BY $keys"
            assertEquals(table, sqlite.rows(sql), rows(sql))
        }
    }

    private fun equivalent(expected: TimeTable?, actual: TimeTable?) {
        assertEquals(expected?.snapshot, actual?.snapshot)
        if (expected == null || actual == null) return
        assertEquals(expected.days, actual.days)
        assertEquals(expected.subgroupNamesById, actual.subgroupNamesById)
        assertEquals(expected.weekTables.keys, actual.weekTables.keys)
        expected.weekTables.forEach { (number, week) -> equivalent(week, actual.weekTables[number]) }
        assertEquals(expected.previousPeriods.size, actual.previousPeriods.size)
        expected.previousPeriods.zip(actual.previousPeriods).forEach { (a, b) -> equivalent(a, b) }
    }

    private fun compareRead(choice: Choice) {
        val expected = old.schedule(choice)
        val actual = room.schedule(choice)
        equivalent(expected, actual)
        for (day in listOf(1, 2, 7)) equivalent(old.schedule(choice, day), room.schedule(choice, day))
        for (offset in listOf(-28, 0, 1, 7, 14, 21, 28)) {
            assertEquals(expected?.lessonsOn(MONDAY + offset, old.activePeriod()),
                actual?.lessonsOn(MONDAY + offset, room.activePeriod()))
        }
    }

    private fun save(vararg tables: TimeTable) {
        old.saveSchedules(tables.toList())
        room.saveSchedules(tables.toList())
    }

  private fun lesson(subject: String) = Lesson(
    number = 1,
    time = "08:00–09:35",
    week = Week.ODD,
    subject = subject,
    room = "А-11",
    details = "описание",
    weeks = WeekRange.Bounded(1, 3),
    lessonType = "лекция",
    teacherName = teacher.name,
    groupName = group.name,
    periodType = "основной",
    audience = LessonAudience.WholeGroup,
  )

    private fun table(
        owner: Choice = group, time: Long = 500, subject: String = "Предмет", week: Int? = 1,
        lessons: List<Lesson> = listOf(lesson(subject))
    ): TimeTable {
        val snapshot = ScheduleSnapshot(owner.id, owner.name, requireNotNull(owner.kind), Week.ODD,
            JsonObject(emptyMap()), "2027-07-05T10:00:00.000", referenceDay = MONDAY, referenceWeek = 1,
            semesterWeeks = listOf(1, 2, 3, 4), weekIds = mapOf(1 to 201, 2 to 202, 3 to 203, 4 to 204),
            sourceWeekId = week?.plus(200), receivedAt = time, semesterId = 2,
            firstDay = MONDAY, lastDay = MONDAY + 27)
        return TimeTable(snapshot, listOf(ScheduleDay("Пн", lessons, 1), ScheduleDay("Вт", emptyList(), 2)))
    }

    @Test fun migratedHistoryLegacySubgroupsAndPartialReads() = compare(true) {
        for (choice in listOf(group, teacher, group.copy(id = 12), teacher.copy(id = 12))) compareRead(choice)
        val active = requireNotNull(room.schedule(group))
        assertEquals("Левая", active.subgroupNamesById[101])
        assertEquals("Вторая", active.subgroupNamesById[102])
        assertEquals("Подгруппа 3", active.subgroupNamesById[Int.MIN_VALUE + 3])
        save(*active.weekTables.values.toTypedArray())
        reopen()
        compareRead(group)
        compareTables()
    }

    @Test fun missingEmptyDayAndEmptyScheduleRemainDistinct() = both {
        val owner = group.copy(id = 99)
        assertNull(room.schedule(owner))
        val data = table(owner, lessons = emptyList())
        save(data)
        compareRead(owner)
        assertEquals(emptyList<Lesson>(), room.schedule(owner)?.lessonsOn(MONDAY))
        assertEquals(emptyList<Lesson>(), room.schedule(owner)?.lessonsOn(MONDAY + 2))
        assertNull(room.schedule(owner)?.lessonsOn(MONDAY + 7))
        save(TimeTable(data.snapshot, emptyList()))
        assertTrue(room.schedule(owner)!!.days.isEmpty())
        compareRead(owner)
        compareTables()
    }

    @Test fun weeklySlicesArchiveAndFailureMarkers() = both {
        save(table(week = 2), table(time = 800, week = 1))
        compareRead(group)
        val rowsBefore = rows("SELECT * FROM university_schedule_failure")
        save(table(week = 3, time = 600))
        if (rowsBefore.isNotEmpty()) assertTrue(rows("SELECT * FROM university_schedule_failure").isEmpty())
        compareRead(group)
        compareTables()
    }

    @Test fun staleCannotRenameOwnerOrChangeBoundsAndEqualTimeReplaces() = both {
        val fresh = table(time = 4_000_000_000L)
        val stale = fresh.snapshot.copy(name = "Старое", receivedAt = 499, lastDay = MONDAY + 2)
        save(fresh, TimeTable(stale, emptyList()))
        compareRead(group)
        assertEquals(group.name, room.schedule(group)!!.choice.name)
        assertEquals(MONDAY + 27, room.schedule(group)!!.snapshot.lastDay)
        save(table(time = 4_000_000_000L, subject = "Равная"))
        assertEquals("Равная", room.schedule(group)!!.days.first().lessons.single().subject)
        compareTables()
    }

    @Test fun parallelLessonsAndSubgroupAudienceKeepPositions() = both {
        val repeated = lesson("Параллельная")
        val split = repeated.copy(audience = LessonAudience.Subgroups(mapOf(18 to "Вторая")))
        val text = repeated.copy(subject = "Практика, п/г 3", audience = LessonAudience.Unknown)
        save(table(teacher, week = null), table(lessons = listOf(repeated, repeated, split, text)))
        compareRead(group)
        assertEquals(4, room.schedule(group)!!.days.first().lessons.size)
        assertEquals("3", rows("SELECT count(*) FROM lesson WHERE subject='Параллельная'").single().single())
        compareTables()
    }

    @Test fun sharedLessonLivesUntilItsFinalLinkIsGone() = both {
        val g = table()
        val t = table(teacher, week = null)
        save(t, g, t)
        compareRead(teacher)
        compareRead(group)
        val sql = "SELECT count(*) FROM lesson WHERE subject='Предмет'"
        assertEquals("1", rows(sql).single().single())
        save(TimeTable(g.snapshot, emptyList()))
        assertEquals("1", rows(sql).single().single())
        compareRead(teacher)
        save(TimeTable(t.snapshot, emptyList()))
        assertEquals("0", rows(sql).single().single())
        compareTables()
    }

    @Test fun ambiguousParticipantsAndUndatedDataAreNotMerged() = both {
        save(table(teacher, week = null), table(teacher.copy(id = 97), week = null))
        val regular = table()
        val noDate = regular.snapshot.copy(weekIds = emptyMap(), semesterId = null, referenceDay = null,
            referenceWeek = null, firstDay = null, lastDay = null, sourceWeekId = null)
        save(regular, TimeTable(noDate, regular.days))
        compareRead(group)
        val links = rows("""SELECT l.merge_key FROM lesson l JOIN schedule_lesson sl ON sl.lesson_id=l.id
            JOIN schedule s ON s.id=sl.schedule_id WHERE s.kind='GROUP' AND l.subject='Предмет'""")
        assertEquals(listOf(listOf(null), listOf(null)), links)
        compareTables()
    }

    @Test fun invalidBatchAndPersonalSnapshotsCannotLeak() = both {
        val fresh = table()
        val invalid = table(teacher)
        for (storage in listOf<UniversityStorage>(old, room)) {
            assertThrows(SQLiteConstraintException::class.java) {
                storage.saveSchedules(listOf(fresh, TimeTable(invalid.snapshot, invalid.days + invalid.days)))
            }
            assertThrows(IllegalArgumentException::class.java) {
                storage.saveSchedules(listOf(fresh, TimeTable(invalid.snapshot.copy(personal = true), invalid.days)))
            }
            assertThrows(IllegalArgumentException::class.java) {
                storage.saveSchedules(listOf(fresh, TimeTable(invalid.snapshot.copy(receivedAt = null), invalid.days)))
            }
        }
        assertTrue(rows("SELECT * FROM lesson WHERE subject='Предмет'").isEmpty())
        compareTables()
    }

    @Test fun fileSizeSelectiveClearAndReopen() = compare(true) {
        save(table())
        val path = context.getDatabasePath(name).path
        val bytes = listOf("", "-wal", "-shm", "-journal").sumOf { File(path + it).length() }
        assertTrue(bytes > 0)
        assertEquals(bytes, room.cacheSizeBytes())
        old.clearCachedData()
        room.clearCachedData()
        reopen()
        compareTables()
        assertEquals(listOf("1", "900", null, null, null), rows("SELECT * FROM university_sync_state").single())
        assertNull(room.schedule(group))
        save(table())
        compareRead(group)
    }

    @Test fun clearFailureRestoresDeletedHistoryAndSyncState() = compare(true) {
        val sql = db.openHelper.writableDatabase
        sql.execSQL("""CREATE TRIGGER reject_clear BEFORE DELETE ON directory_refresh
            BEGIN SELECT RAISE(ABORT, 'injected failure'); END""")
        try {
            assertThrows(SQLiteConstraintException::class.java) { room.clearCachedData() }
        } finally {
            sql.execSQL("DROP TRIGGER reject_clear")
        }
        compareTables()
        compareRead(group)
    }

    @Test fun largeBatchAndOrphanCleanupBeyondOneChunk() = both {
        val owners = (1000..1819).map { group.copy(id = it, name = "Г-$it") } +
            (2000..2849).map { teacher.copy(id = it, name = "Лектор $it") }
        val tables = owners.map { owner ->
            table(owner, week = if (owner.kind == ScheduleKind.GROUP) 1 else null,
                lessons = (1..4).map { lesson("Предмет $it").copy(number = it) })
        }
        old.saveSchedules(tables)
        room.saveSchedules(tables)
        compareRead(owners.first())
        compareRead(owners.last())
        save(table(lessons = (1..405).map { lesson("Большая пачка $it") }))
        save(table(time = 501))
        assertTrue(rows("SELECT id FROM lesson WHERE subject LIKE 'Большая пачка %'").isEmpty())
        compareTables()
    }

    @Test fun onlyAcceptedSliceClearsItsOwnFailure() = both {
        save(table(time = 800))
        val sql = """INSERT INTO university_schedule_failure(kind,owner_id,period_key,slice)
            VALUES('GROUP',11,'$PERIOD','201'),('TEACHER',11,'$PERIOD','201')"""
        old.writableDatabase.execSQL(sql)
        db.openHelper.writableDatabase.execSQL(sql)
        val select = "SELECT kind FROM university_schedule_failure WHERE slice='201' ORDER BY kind"
        save(table(time = 799))
        assertEquals(listOf(listOf("GROUP"), listOf("TEACHER")), rows(select))
        compareTables()
        save(table(time = 800))
        assertEquals(listOf(listOf("TEACHER")), rows(select))
        compareTables()
    }

    @Test fun semesterOnlyRoomTimetablePreservesParityAndWeekRanges() = both {
        val owner = Choice(55, "А-55", ScheduleKind.ROOM)
        val base = table(owner, week = null, lessons = listOf(
      lesson("Нечётная"),
      lesson("Чётная").copy(week = Week.EVEN, weeks = WeekRange.Bounded(2, 2)),
      lesson("Общая").copy(week = Week.BOTH, weeks = WeekRange.AllWeeks),
        ))
        save(TimeTable(base.snapshot.copy(weekIds = emptyMap(), semesterId = 44), base.days))
        compareRead(owner)
        val loaded = room.schedule(owner)!!
        assertEquals("semester:44", loaded.snapshot.periodKey)
        assertEquals(listOf("Нечётная", "Общая"), loaded.lessonsOn(MONDAY)!!.map { it.subject })
        assertEquals(listOf("Чётная", "Общая"), loaded.lessonsOn(MONDAY + 7)!!.map { it.subject })
        assertEquals(listOf("Общая"), loaded.lessonsOn(MONDAY + 21)!!.map { it.subject })
        compareTables()
    }

    @Test fun browserKeysAndCalendarKeysRoundTripWithoutReinterpretation() = both {
        val base = table(group.copy(id = 77), week = null)
        val browser = base.snapshot.copy(storedPeriodKey = "browser:$MONDAY", semesterId = null,
            weekIds = emptyMap(), semesterWeeks = emptyList(), lastDay = MONDAY + 6)
        val previous = browser.copy(storedPeriodKey = null, referenceDay = MONDAY - 7,
            firstDay = MONDAY - 7, lastDay = MONDAY - 1, receivedAt = 90)
        save(TimeTable(previous, base.days), TimeTable(browser, base.days))
        compareRead(base.choice)
        val result = room.schedule(base.choice)!!
        assertEquals("browser:$MONDAY", result.snapshot.storedPeriodKey)
        assertEquals(previous.periodKey, result.previousPeriods.single().snapshot.periodKey)
        assertEquals("Предмет", result.lessonsOn(MONDAY, room.activePeriod())!!.single().subject)
        compareTables()
    }

    @Test fun browserMatrixRoundTripKeepsParityRangesAndCalendarAnchor() = both {
        val owner = group.copy(id = 78)
        val body = Json.parseToJsonElement("""
            {"success":true,"groupName":"${owner.name}","weekTypeList":[],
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
        """).jsonObject
        val snapshot = ScheduleSnapshot(
            owner.id, owner.name, ScheduleKind.GROUP, Week.ODD, body,
            "2027-07-05T10:00:00.000", referenceDay = MONDAY, referenceWeek = 3,
            receivedAt = 500, firstDay = MONDAY, lastDay = MONDAY + 6,
            storedPeriodKey = "browser:$MONDAY"
        )
        val source = snapshot.table()
        save(source)
        compareRead(owner)
        val restored = room.schedule(owner)!!
        assertEquals("browser:$MONDAY", restored.snapshot.storedPeriodKey)
        assertEquals(MONDAY, restored.snapshot.referenceDay)
        assertEquals(3, restored.snapshot.referenceWeek)
        assertEquals(Week.ODD, restored.snapshot.week)
        assertEquals(MONDAY, restored.snapshot.firstDay)
        assertEquals(MONDAY + 6, restored.snapshot.lastDay)
        assertTrue(restored.snapshot.semesterWeeks.isEmpty())
        assertEquals(source.days, restored.days)
        assertEquals(listOf(Week.BOTH, Week.BOTH, Week.EVEN, Week.ODD),
            restored.days.flatMap { it.lessons }.map { it.week })
    assertEquals(
      listOf(
        WeekRange.Bounded(2, 15),
        WeekRange.Bounded(4, 6),
        WeekRange.Bounded(2, 10),
        WeekRange.Bounded(1, 15),
      ),
      restored.days.flatMap { it.lessons }.map { it.weeks },
    )
        assertEquals(listOf("Программирование (п/г 1)"),
            restored.lessonsOn(MONDAY, room.activePeriod())!!.map { it.subject })
        assertEquals(listOf("История"),
            restored.lessonsOn(MONDAY + 1, room.activePeriod())!!.map { it.subject })
        assertNull(restored.lessonsOn(MONDAY + 7, room.activePeriod()))
        assertEquals(ObservedAcademicWeek(MONDAY, 3, Week.ODD),
            restored.academicWeekOn(MONDAY, null, emptyMap()))
        compareTables()
    }

    // Reading the first lesson happens after the replacement header and days are written.
    private class Pause : AbstractList<Lesson>() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        override val size = 1
        override fun get(index: Int): Lesson {
            entered.countDown()
            try {
                check(release.await(20, TimeUnit.SECONDS))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return Lesson(1, "08:00", Week.BOTH, "После записи")
        }
    }

    private fun <T> duringWrite(action: () -> T): T {
        val pause = Pause()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val writer = pool.submit { room.saveSchedules(listOf(table(time = 800, lessons = pause))) }
            assertTrue(pause.entered.await(20, TimeUnit.SECONDS))
            val started = CountDownLatch(1)
            val other = pool.submit<T> {
                started.countDown()
                action()
            }
            assertTrue(started.await(20, TimeUnit.SECONDS))
            assertFalse(writer.isDone)
            pause.release.countDown()
            writer.get(20, TimeUnit.SECONDS)
            return other.get(20, TimeUnit.SECONDS)
        } finally {
            pause.release.countDown()
            pool.shutdownNow()
            check(pool.awaitTermination(20, TimeUnit.SECONDS))
        }
    }

    @Test fun readerSeesCommittedSnapshotWithAllItsLessons() = both {
        room.saveSchedules(listOf(table()))
        val read = duringWrite { room.schedule(group)!! }
        assertEquals(800L, read.snapshot.receivedAt)
        assertEquals("После записи", read.days.first().lessons.single().subject)
        assertTrue(read.days.last().lessons.isEmpty())
    }

    @Test fun staleConcurrentWriterCannotReplaceFreshData() = both {
        duringWrite { room.saveSchedules(listOf(table(time = 799, subject = "Старый ответ"))) }
        assertEquals(800L, room.schedule(group)!!.snapshot.receivedAt)
        assertEquals("После записи", room.schedule(group)!!.days.first().lessons.single().subject)
        assertTrue(rows("SELECT * FROM lesson WHERE subject='Старый ответ'").isEmpty())
    }

    @Test fun concurrentBatchKeepsIndependentOwnersAndWeeks() = both {
        duringWrite { room.saveSchedules(listOf(table(time = 801, week = 2), table(teacher, week = null))) }
        val result = room.schedule(group)!!
        assertEquals(800L, result.weekTables.getValue(1).snapshot.receivedAt)
        assertEquals(801L, result.weekTables.getValue(2).snapshot.receivedAt)
        assertEquals(500L, room.schedule(teacher)!!.snapshot.receivedAt)
    }

    @Test fun clearDuringWriteRemovesTheWholeBatch() = both {
        duringWrite { room.clearCachedData() }
        old.clearCachedData()
        compareTables()
        assertNull(room.schedule(group))
    }

    @Test fun cancellingInterruptibleWorkerRestoresPreviousBatch() = both {
        val pause = Pause()
        runBlocking {
            val writer = launch(Dispatchers.IO) {
                runInterruptible {
                    room.saveSchedules(listOf(table(teacher, week = null), table(lessons = pause)))
                }
            }
            try {
                assertTrue(pause.entered.await(20, TimeUnit.SECONDS))
                writer.cancelAndJoin()
                assertTrue(writer.isCancelled)
            } finally {
                pause.release.countDown()
            }
        }
        compareTables()
        compareRead(group)
        compareRead(teacher)
    }

    @Test fun injectedStorageKeepsPersonalDataOutOfRoomAndIndependentOfCalendar() = compare(true) {
        val store = accountStore { room }
        val login = "fixture-room"
        val profile = UserProfile(AccountType.STUDENT, "Профиль для теста")
        val body = Json.parseToJsonElement("""
            {"result":{"WeekList":[{"DayNum":1,"DayName":"Пн"}],
            "CoupleList":[{"Num":1,"Description":"08:00–09:35"}],
            "Table":{"weekDay1":{"coupleAll1":[{"DiscName":"Только личное"}]}}}}
        """).jsonObject
        val personal = table().snapshot.copy(body = body, personal = true).table()
        runBlocking {
            store.saveSession(Session(login, null, null, null, accountType = AccountType.STUDENT))
            store.saveProfile(login, profile)
            store.setSelectedSubgroup(login, group.id, 101)
            store.saveSchedules(login, listOf(personal, table()))
            assertTrue(rows("SELECT * FROM lesson WHERE subject='Только личное'").isEmpty())
            db.openHelper.writableDatabase.execSQL("DROP TABLE observed_academic_period")
            assertNull(store.cachedCalendar().period)
            assertEquals(profile, store.readProfile(login))
            assertEquals(body, store.readSchedules(login).single().snapshot.body)
            assertEquals(101, store.selectedSubgroups(login)[group.id])
            store.clearAccount()
            assertFalse(File(context.noBackupFilesDir, "account-schedules.bin").exists())
            assertEquals("Предмет", store.universitySchedule(group)!!.days.first().lessons.single().subject)
        }
    }
}
