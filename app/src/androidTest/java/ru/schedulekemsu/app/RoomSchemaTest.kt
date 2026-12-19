package ru.schedulekemsu.app

import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import ru.schedulekemsu.app.room.AcademicPeriodEntity
import ru.schedulekemsu.app.room.AcademicWeekEntity
import ru.schedulekemsu.app.room.DepartmentEntity
import ru.schedulekemsu.app.room.DirectoryEntryEntity
import ru.schedulekemsu.app.room.DirectoryRefreshEntity
import ru.schedulekemsu.app.room.InstituteEntity
import ru.schedulekemsu.app.room.LessonEntity
import ru.schedulekemsu.app.room.ObservedPeriodEntity
import ru.schedulekemsu.app.room.ObservedWeekEntity
import ru.schedulekemsu.app.room.ProgramEntity
import ru.schedulekemsu.app.room.ScheduleDayEntity
import ru.schedulekemsu.app.room.ScheduleEntity
import ru.schedulekemsu.app.room.ScheduleFailureEntity
import ru.schedulekemsu.app.room.ScheduleLessonEntity
import ru.schedulekemsu.app.room.StudyGroupEntity
import ru.schedulekemsu.app.room.SubgroupEntity
import ru.schedulekemsu.app.room.SyncProgressEntity
import ru.schedulekemsu.app.room.TeacherEntity
import ru.schedulekemsu.app.room.UniversityRoomDatabase

internal class RoomSchemaTest {
    private lateinit var room: UniversityRoomDatabase
    private val db get() = room.openHelper.writableDatabase

    @Before fun create() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "ru.schedulekemsu.app.storagecheck")
        room = UniversityRoomDatabase.inMemory(context)
    }

    @After fun close() {
        if (::room.isInitialized) room.close()
    }

    private fun seed() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        assets.open("storage/v7-data.sql").bufferedReader().use { reader ->
            reader.readText().split(';').map(String::trim).filter(String::isNotEmpty).forEach { db.execSQL(it) }
        }
    }

    private fun SupportSQLiteDatabase.rows(sql: String) = query(sql).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add((0 until cursor.columnCount).map { cursor.getString(it) })
        }
    }

    private fun rejects(sql: String, reason: String) {
        try {
            db.execSQL(sql)
            fail("Accepted $sql")
        } catch (error: SQLiteConstraintException) {
            assertTrue("$sql: ${error.message}", error.message.orEmpty().contains(reason, ignoreCase = true))
        }
    }

    @Test fun freshDatabaseHasVersionChecksAndOneSyncRow() {
        assertEquals(8, db.version)
        assertEquals("1", db.rows("PRAGMA foreign_keys").single().single())
        assertEquals("12", db.rows("SELECT count(*) FROM sqlite_master WHERE type='trigger' AND name LIKE 'check_%'")
            .single().single())
        assertEquals(listOf(listOf("1", null, null, null, null)), db.rows("SELECT * FROM university_sync_state"))
    }

    @Test fun allFrozenRowsRoundTripThroughFreshRoomTables() {
        seed()
        SQLiteDatabase.create(null).use { old ->
            old.setForeignKeyConstraintsEnabled(true)
            old.loadAsset("v7-schema")
            old.loadAsset("v7-data")
            val tables = "SELECT name FROM sqlite_master WHERE type='table' " +
                "AND name NOT IN ('android_metadata','room_master_table') AND name NOT LIKE 'sqlite_%' ORDER BY name"
            val expected = old.rows(tables)
            assertEquals(19, expected.size)
            assertEquals(expected, db.rows(tables))
            for ((table) in expected) {
                val query = "SELECT * FROM `$table` ORDER BY rowid"
                assertEquals(table, old.rows(query), db.rows(query))
            }
        }
        assertTrue(db.rows("PRAGMA foreign_key_check").isEmpty())
        assertEquals("ok", db.rows("PRAGMA integrity_check").single().single())
    }

    @Test fun checksRejectInvalidInsertsAndUpdatesButAllowUnknowns() {
        seed()
        db.execSQL("INSERT INTO entity VALUES('TEACHER',13,'T','t'),('GROUP',13,'G','g')")
        for (sql in listOf(
            "INSERT INTO study_group(id,kind) VALUES(13,'TEACHER')",
            "INSERT INTO study_group(id,course) VALUES(13,0)",
            "INSERT INTO teacher(id,kind) VALUES(13,'GROUP')",
            "INSERT INTO academic_period(key,first_day,last_day) VALUES('bad',2,1)",
            "INSERT INTO observed_academic_week VALUES(1,0,NULL)",
            "INSERT INTO observed_academic_week VALUES(1,NULL,'BOTH')",
            "INSERT INTO observed_academic_period VALUES(2,'other',1,1,2)",
            "INSERT INTO university_sync_state(id) VALUES(2)",
            "UPDATE study_group SET kind='TEACHER' WHERE id=11",
            "UPDATE study_group SET course=-1",
            "UPDATE teacher SET kind='GROUP' WHERE id=11",
            "UPDATE academic_period SET last_day=0",
            "UPDATE observed_academic_week SET number=0",
            "UPDATE observed_academic_week SET parity='BOTH'",
            "UPDATE observed_academic_period SET id=2",
            "UPDATE university_sync_state SET id=2"
        )) rejects(sql, "CHECK failed")
        db.execSQL("INSERT INTO study_group(id) VALUES(13)")
        db.execSQL("INSERT INTO teacher(id) VALUES(13)")
        db.execSQL("INSERT INTO academic_period(key,first_day) VALUES('partial',1)")
        db.execSQL("INSERT INTO observed_academic_week VALUES(1,NULL,NULL)")
        assertEquals("GROUP", db.rows("SELECT kind FROM study_group WHERE id=13").single().single())
        assertEquals("TEACHER", db.rows("SELECT kind FROM teacher WHERE id=13").single().single())
    }

    @Test fun compositeConstraintsAndCascadeProtectOtherOwners() {
        seed()
        rejects("UPDATE lesson SET subgroup_id=52 WHERE id=64", "FOREIGN KEY")
        rejects("UPDATE schedule SET slice='201' WHERE id=3", "UNIQUE")
        rejects("UPDATE schedule_lesson SET position=0 WHERE schedule_id=2 AND position=1", "UNIQUE")
        db.execSQL("DELETE FROM schedule WHERE id=2")
        assertTrue(db.rows("SELECT * FROM schedule_day WHERE schedule_id=2").isEmpty())
        assertTrue(db.rows("SELECT * FROM schedule_lesson WHERE schedule_id=2").isEmpty())
        assertEquals("4", db.rows("SELECT schedule_id FROM schedule_lesson WHERE lesson_id=62").single().single())
        rejects("DELETE FROM lesson WHERE id=62", "FOREIGN KEY")
    }

    @Test fun writeRelatedRowsThroughDaosWithoutSqlSeed() = runBlocking {
        val directory = room.directory()
        val calendar = room.calendar()
        val schedules = room.schedules()
        val localId = 4_000_000_000L
        val period = AcademicPeriodEntity("semester:3", 3, MONDAY, MONDAY + 6)
        val header = ScheduleEntity(
            localId, "GROUP", 1, period.key, "301", "ODD", MONDAY, 1, 301,
            4_100_000_000L, "2027-07-05T10:00:00.000"
        )
        val lesson = LessonEntity(
            localId, null, 2, "09:45–11:20", "BOTH", "Практика", null, null, 1, 1, 1, 1, localId
        )
        val link = ScheduleLessonEntity(
            localId, 1, 0, localId, "п/г 1", null, null, null, """{"type":"wholeGroup"}"""
        )
        room.withTransaction {
            directory.saveInstitute(InstituteEntity(1, "Институт"))
            directory.insertProgram(ProgramEntity(localId, null, "Программа", 1))
            directory.insertDepartment(DepartmentEntity(localId, null, "Кафедра", 1))
            directory.saveEntry(DirectoryEntryEntity("GROUP", 1, "Группа", "группа"))
            directory.saveEntry(DirectoryEntryEntity("TEACHER", 1, "Лектор", "лектор"))
            directory.saveGroup(StudyGroupEntity(1, instituteId = 1, programId = localId, course = 1, studyForm = null))
            directory.saveTeacher(TeacherEntity(1, departmentId = localId))
            directory.insertSubgroup(SubgroupEntity(localId, 1, 10, "Первая"))
            calendar.insertPeriod(period)
            calendar.insertWeeks(listOf(AcademicWeekEntity(period.key, 1, 301)))
            calendar.saveActivePeriod(ObservedPeriodEntity(1, period.key, MONDAY, MONDAY, MONDAY + 6))
            room.sync().saveFailure(ScheduleFailureEntity("TEACHER", 1, period.key, ""))
            assertTrue(schedules.saveSlice(header, listOf(ScheduleDayEntity(localId, 1, "Пн")),
                listOf(lesson), listOf(link)))
        }
        assertEquals(period, calendar.period(period.key))
        assertEquals(period.key, calendar.activePeriod()?.periodKey)
        assertEquals(header, schedules.history("GROUP", 1).single())
        assertEquals(lesson, schedules.lesson(localId))
        assertEquals(link, schedules.entries(localId).single())
        assertEquals("TEACHER", room.sync().failures(period.key).single().kind)
    }

    @Test fun directoryUpdatesKeepChildrenAndDistinctKinds() = runBlocking {
        seed()
        val dao = room.directory()
        dao.saveEntry(DirectoryEntryEntity("GROUP", 11, "Группа", "группа"))
        assertEquals("Группа", dao.groups(1).single().name)
        assertEquals("Лектор Альфа", dao.entries("TEACHER").first { it.id == 11 }.name)
        assertEquals("Институт Альфа", dao.institute(1)?.name)
        assertEquals(3, room.schedules().history("GROUP", 11).size)
    }

    @Test fun calendarAndSyncRetainNullsAndLongTimes() = runBlocking {
        seed()
        val calendar = room.calendar()
        assertEquals(PERIOD, calendar.activePeriod()?.periodKey)
        assertEquals(listOf(201, 202, 203, 204), calendar.weeks(PERIOD).map { it.eiosId })
        assertNull(calendar.weeks("semester:1").last().eiosId)
        calendar.saveObservation(ObservedWeekEntity(MONDAY, 3, "ODD"))
        assertEquals(3, calendar.observations().first().number)
        assertNull(calendar.observations().last().parity)
        val sync = room.sync()
        assertEquals("203", sync.failures(PERIOD).single().slice)
        assertNull(sync.progress(PERIOD).last().result)
        sync.saveProgress(SyncProgressEntity(PERIOD, "teachers", "done"))
        assertEquals(2, sync.progress(PERIOD).count { it.result == "done" })
        sync.markDirectory(DirectoryRefreshEntity("GROUPS", 4_000_000_000L))
        assertEquals(4_000_000_000L, sync.directoryUpdatedAt("GROUPS"))
        assertEquals(1, sync.updateState(sync.state().copy(startedAt = null)))
        assertNull(sync.state().startedAt)
    }

    @Test fun weeklyHistoryPreservesEmptyDaysPositionsAndSharedLessons() = runBlocking {
        seed()
        val dao = room.schedules()
        assertEquals(listOf("202", "201", "101"), dao.history("GROUP", 11).map { it.slice })
        assertEquals("", dao.history("TEACHER", 11).single().slice)
        assertEquals(listOf(1, 2), dao.days(2).map { it.weekday })
        assertEquals(listOf(1, 1, 1), dao.entries(2).map { it.weekday })
        assertEquals(listOf(66L, 66L), dao.entries(5).map { it.lessonId })
        assertEquals(dao.entries(4).single().lessonId, dao.entries(2).first().lessonId)
        assertEquals(51L, dao.lesson(64)?.subgroupId)
        assertEquals(2, dao.lesson(62)?.lastWeek)
    }

    @Test fun olderSliceIsIgnoredAndEqualOrNewerReplacesOnlyItsOwnDays() = runBlocking {
        seed()
        val dao = room.schedules()
        val current = dao.history("GROUP", 11).first()
        val days = listOf(ScheduleDayEntity(current.id, 3, "Ср"))
        assertFalse(dao.saveSlice(current.copy(receivedAt = 299), days, emptyList(), emptyList()))
        assertEquals(1, dao.entries(current.id).size)
        assertTrue(dao.saveSlice(current, days, emptyList(), emptyList()))
        assertEquals(days, dao.days(current.id))
        assertTrue(dao.entries(current.id).isEmpty())
        assertTrue(dao.saveSlice(current.copy(receivedAt = 301), emptyList(), emptyList(), emptyList()))
        assertEquals(listOf(301L, 200L, 100L), dao.history("GROUP", 11).map { it.receivedAt })
        assertEquals(65L, dao.entries(6).single().lessonId)
    }

    @Test fun failedSliceRestoresDeletedDaysAndLinks() = runBlocking {
        seed()
        val dao = room.schedules()
        val current = dao.history("GROUP", 11).first()
        val days = dao.days(current.id)
        val links = dao.entries(current.id)
        try {
            dao.saveSlice(current.copy(receivedAt = 400), days + days, emptyList(), emptyList())
            fail("Duplicate day accepted")
        } catch (_: SQLiteConstraintException) {
            assertEquals(current, dao.history("GROUP", 11).first())
            assertEquals(days, dao.days(current.id))
            assertEquals(links, dao.entries(current.id))
        }
    }

    @Test fun enclosingTransactionRollsBackMultipleDaos() = runBlocking {
        seed()
        val original = room.schedules().history("GROUP", 11).first()
        try {
            room.withTransaction {
                room.sync().markDirectory(DirectoryRefreshEntity("GROUPS", 9999))
                check(room.schedules().saveSlice(original, emptyList(), emptyList(), emptyList()))
                error("abort batch")
            }
        } catch (failure: IllegalStateException) {
            assertEquals("abort batch", failure.message)
        }
        assertEquals(1000L, room.sync().directoryUpdatedAt("GROUPS"))
        assertEquals(1, room.schedules().entries(original.id).size)
    }
}
