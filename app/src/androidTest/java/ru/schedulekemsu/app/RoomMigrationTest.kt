package ru.schedulekemsu.app

import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import ru.schedulekemsu.app.room.Migration7To8
import ru.schedulekemsu.app.room.UniversityRoomDatabase

private typealias Rows = List<List<String?>>

internal class RoomMigrationTest : StorageFixture() {
    private val name = "frozen-v7.db"
    private val file get() = context.getDatabasePath(name)
    private val tables = """
        SELECT name FROM sqlite_master WHERE type='table' AND name NOT GLOB 'sqlite_*'
        AND name NOT IN ('android_metadata','room_master_table') ORDER BY name
    """
    private val definitions = "SELECT type,name,sql FROM sqlite_master ORDER BY type,name"
    private val triggers = "SELECT name,sql FROM sqlite_master WHERE type='trigger' ORDER BY name"

    private fun <T> raw(action: (SQLiteDatabase) -> T): T =
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use(action)

    private fun <T> open(migration: Migration = Migration7To8, action: (UniversityRoomDatabase) -> T): T {
        val room = UniversityRoomDatabase.existing(context, name, migration)
        return try {
            val db = room.openHelper.writableDatabase
            assertEquals(8, db.version)
            assertEquals("1", db.rows("PRAGMA foreign_keys").single().single())
            assertEquals("ok", db.rows("PRAGMA integrity_check").single().single())
            assertTrue(db.rows("PRAGMA foreign_key_check").isEmpty())
            action(room)
        } finally {
            room.close()
        }
    }

    private fun SupportSQLiteDatabase.rows(sql: String): Rows = query(sql).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add((0 until cursor.columnCount).map { cursor.getString(it) })
        }
    }

    // Use logical keys rather than physical insertion order. Include storage classes as well as values.
    private fun snapshot(query: (String) -> Rows): Map<String, Rows> {
        val names = query(tables).map { it.single()!! }
        assertEquals(19, names.size)
        return names.associateWith { table ->
            val columns = query("PRAGMA table_info($table)")
            val key = columns.filter { it[5] != "0" }.sortedBy { it[5]!!.toInt() }.joinToString { "`${it[1]}`" }
            val types = columns.joinToString { "typeof(`${it[1]}`)" }
            query("SELECT *, $types FROM $table ORDER BY $key")
        }
    }

    private fun original() = raw { db ->
        assertEquals(7, db.version)
        snapshot(db::rows)
    }

    private fun migrated() = open { room ->
        val db = room.openHelper.writableDatabase
        snapshot { db.rows(it) }
    }

    @Test fun all63RowsAndStorageClassesSurviveMigrationAndReopen() {
        createV7(file)
        val before = original()
        assertEquals(63, before.values.sumOf { it.size })
        assertEquals(before, migrated())
        assertEquals(before, migrated())
        raw { assertEquals(8, it.version) }
    }

    @Test fun emptyHelperDatabaseKeepsOnlyInitialState() {
        assertEquals(7, database().writableDatabase.version)
        closeStores()
        context.getDatabasePath(UNIVERSITY_SCHEDULE_DB).copyTo(file)
        val before = original()
        assertEquals(1, before.values.sumOf { it.size })
        assertEquals(before, migrated())
    }

    @Test fun actualHelperWritesPreserveLongTimesAndDirectory() {
        val helper = database()
        helper.writableDatabase.loadAsset("v7-data")
        helper.markDirectoryUpdated(Catalog.GROUPS, 4_100_000_000L)
        helper.saveCatalog(Catalog.FACULTIES, null, listOf(CatalogEntry(Choice(33, "Институт 33", null), null, null)))
        closeStores()
        context.getDatabasePath(UNIVERSITY_SCHEDULE_DB).copyTo(file)
        assertEquals(original(), migrated())
        open { room ->
            runBlocking {
                assertEquals(4_100_000_000L, room.sync().directoryUpdatedAt("GROUPS"))
                assertEquals("Институт 33", room.directory().institute(33)?.name)
            }
        }
    }

    @Test fun historyCalendarLinksAndSyncAreReadableThroughRoom() {
        createV7(file)
        open { room ->
            runBlocking {
                val schedules = room.schedules()
                val history = schedules.history("GROUP", 11)
                assertEquals(listOf(300L, 200L, 100L), history.map { it.receivedAt })
                assertEquals(listOf("202", "201", "101"), history.map { it.slice })
                assertEquals("semester:1", history.last().periodKey)
                assertEquals("Архив", schedules.lesson(61)?.subject)
                assertEquals(listOf(1, 2), schedules.days(2).map { it.weekday })
                assertEquals(listOf(0, 1, 2), schedules.entries(2).map { it.position })
                assertEquals(listOf(66L, 66L), schedules.entries(5).map { it.lessonId })
                assertEquals("", schedules.history("TEACHER", 11).single().slice)
                assertEquals(PERIOD, room.calendar().activePeriod()?.periodKey)
                assertEquals(listOf(201, 202, 203, 204), room.calendar().weeks(PERIOD).map { it.eiosId })
                assertEquals(listOf("ODD", "EVEN", null), room.calendar().observations().map { it.parity })
                assertEquals("ТЕСТ-11", room.directory().groups(1).single().name)
                assertEquals("run-1", room.sync().state().runKey)
                assertEquals(900L, room.sync().state().lastCompletedAt)
                assertEquals("203", room.sync().failures(PERIOD).single().slice)
                assertEquals(listOf("done", null), room.sync().progress(PERIOD).map { it.result })
            }
        }
    }

    @Test fun freshAndMigratedSchemaMatchIncludingIndexOrderAndTriggers() {
        createV7(file)
        val fresh = UniversityRoomDatabase.inMemory(context)
        try {
            val expected = fresh.openHelper.writableDatabase
            open { room ->
                val actual = room.openHelper.writableDatabase
                assertEquals(expected.rows(tables), actual.rows(tables))
                assertEquals(expected.rows(triggers), actual.rows(triggers))
                var explicit = 0
                for ((table) in expected.rows(tables)) {
                    for (pragma in listOf("table_info", "foreign_key_list")) {
                        val query = "PRAGMA $pragma($table)"
                        assertEquals(query, expected.rows(query), actual.rows(query))
                    }
                    fun indices(db: SupportSQLiteDatabase) =
                        db.rows("PRAGMA index_list($table)").map { it.drop(1) }.sortedBy { it.first() }
                    val indices = indices(actual)
                    assertEquals(table, indices(expected), indices)
                    for (index in indices) {
                        val sql = "PRAGMA index_xinfo(`${index.first()}`)"
                        assertEquals(sql, expected.rows(sql), actual.rows(sql))
                        if (index[2] == "c") explicit++
                    }
                }
                assertEquals(20, explicit)
            }
        } finally {
            fresh.close()
        }
    }

    private fun rejects(sql: String, execute: (String) -> Unit) {
        try {
            execute(sql)
            fail("Accepted $sql")
        } catch (_: SQLiteConstraintException) {
            // Expected on both SQLiteOpenHelper and the framework driver used by Room.
        }
    }

    @Test fun allChecksRejectInsertsAndUpdatesBeforeAndAfterUpgradeAndReopen() {
        createV7(file)
        val invalid = listOf(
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
        )
        raw { db ->
            db.setForeignKeyConstraintsEnabled(true)
            db.execSQL("INSERT INTO entity VALUES('TEACHER',13,'T','t'),('GROUP',13,'G','g')")
            invalid.forEach { rejects(it, db::execSQL) }
        }
        val before = original()
        repeat(2) {
            open { room ->
                val db = room.openHelper.writableDatabase
                assertEquals(12, db.rows(triggers).size)
                invalid.forEach { rejects(it, db::execSQL) }
                assertEquals(before, snapshot { db.rows(it) })
            }
        }
    }

    @Test fun compositeKeysAndCascadeKeepSharedLesson() {
        createV7(file)
        open { room ->
            val db = room.openHelper.writableDatabase
            rejects("UPDATE lesson SET subgroup_id=52 WHERE id=64", db::execSQL)
            rejects("UPDATE schedule SET slice='201' WHERE id=3", db::execSQL)
            rejects("UPDATE schedule_lesson SET position=0 WHERE schedule_id=2 AND position=1", db::execSQL)
            db.execSQL("DELETE FROM schedule WHERE id=2")
            for (table in listOf("schedule_day", "schedule_lesson")) {
                assertTrue(db.rows("SELECT * FROM $table WHERE schedule_id=2").isEmpty())
            }
            assertEquals("4", db.rows("SELECT schedule_id FROM schedule_lesson WHERE lesson_id=62").single().single())
            rejects("DELETE FROM lesson WHERE id=62", db::execSQL)
        }
    }

    private fun assertRollback(migration: Migration = Migration7To8) {
        val before = original()
        val schema = raw { it.rows(definitions) }
        try {
            open(migration) { fail("Unexpected successful migration") }
        } catch (_: RuntimeException) {
            assertTrue(file.isFile)
            assertEquals(before, original())
            assertEquals(schema, raw { it.rows(definitions) })
        }
    }

    @Test fun failureAfterDroppingOldTablesRollsBackSchemaVersionAndData() {
        createV7(file)
        var reached = false
        assertRollback(object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                Migration7To8.migrate(db)
                assertTrue(db.inTransaction())
                assertEquals(12, db.rows(triggers).size)
                reached = true
                error("injected failure")
            }
        })
        assertTrue(reached)
        assertEquals(original(), migrated())
    }

    @Test fun roomValidationFailureAlsoRollsBackTheCompletedCopy() {
        createV7(file)
        var removed = false
        assertRollback(object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                Migration7To8.migrate(db)
                db.execSQL("DROP INDEX schedule_received")
                removed = true
            }
        })
        assertTrue(removed)
        assertEquals(original(), migrated())
    }

    @Test fun brokenForeignKeyIsNotSilentlyLost() {
        createV7(file)
        raw { it.execSQL("UPDATE lesson SET subgroup_id=52 WHERE id=64") }
        assertRollback()
    }

    @Test fun nullableLegacyKeysAndOverflowPreventUnsafeConversion() {
        for (sql in listOf(
            "INSERT INTO academic_period(key) VALUES(NULL)",
            "INSERT INTO directory_refresh VALUES(NULL, 1)",
            "UPDATE study_group SET course=4294967297"
        )) {
            createV7(file)
            raw { it.execSQL(sql) }
            assertRollback()
            check(context.deleteDatabase(name))
        }
    }

    @Test fun unknownColumnIsNotDiscarded() {
        createV7(file)
        raw { it.execSQL("ALTER TABLE lesson ADD COLUMN extra TEXT DEFAULT 'keep'") }
        assertRollback()
    }

    @Test fun missingFileCannotBeReplacedWithAnEmptyDatabase() {
        assertThrows(IllegalStateException::class.java) { open {} }
        assertFalse(file.exists())
        assertThrows(IllegalArgumentException::class.java) {
            UniversityRoomDatabase.existing(context, UNIVERSITY_SCHEDULE_DB)
        }
    }

    @Test fun unversionedFileIsNotInitializedOverExistingData() {
        createV7(file)
        val before = original()
        raw { it.version = 0 }
        try {
            open { fail("Unexpected creation over an unversioned database") }
        } catch (_: RuntimeException) {
            raw {
                assertEquals(0, it.version)
                assertEquals(before, snapshot(it::rows))
            }
        }
    }

    @Test fun roomIdentityAloneCannotHideMissingTriggerOnReopen() {
        createV7(file)
        val before = migrated()
        raw { it.execSQL("DROP TRIGGER check_study_group_INSERT") }
        try {
            open { fail("Opened database without a required trigger") }
        } catch (_: RuntimeException) {
            raw {
                assertEquals(8, it.version)
                assertEquals(before, snapshot(it::rows))
                assertEquals(11, it.rows(triggers).size)
            }
        }
    }

    // Reverse the known additive upgrades, then use two independent files for each upgrade path.
    private fun reconstruct(version: Int) {
        createV7(file)
        raw { db ->
            val added = mapOf("university_sync_progress" to 2, "university_sync_state" to 3,
                "observed_academic_period" to 4, "university_schedule_failure" to 4,
                "observed_academic_week" to 6, "directory_refresh" to 7)
            for ((table, since) in added) if (version < since) db.execSQL("DROP TABLE $table")
            if (version < 5) {
                val ddl = db.scalar("SELECT sql FROM sqlite_master WHERE name='schedule_lesson'")!!
                db.execSQL("ALTER TABLE schedule_lesson RENAME TO old_links")
                db.execSQL(ddl.replace(", audience TEXT", ""))
                db.execSQL("""INSERT INTO schedule_lesson SELECT schedule_id,weekday,position,lesson_id,
                    details,teacher_name,group_name,period_type FROM old_links""")
                db.execSQL("DROP TABLE old_links")
                db.execSQL("CREATE INDEX schedule_lesson_entry ON schedule_lesson(lesson_id)")
            }
            db.version = version
        }
    }

    @Test fun v1ThroughV6MatchTheLegacyHelpersUpgradeForEveryColumn() {
        for (version in 1..6) {
            reconstruct(version)
            file.copyTo(context.getDatabasePath(UNIVERSITY_SCHEDULE_DB))
            val legacy = database().writableDatabase
            assertEquals(7, legacy.version)
            val expected = snapshot(legacy::rows)
            closeStores()
            assertEquals("v$version", expected, migrated())
            check(context.deleteDatabase(UNIVERSITY_SCHEDULE_DB))
            check(context.deleteDatabase(name))
        }
    }

    @Test fun failureAtLastStepRollsTheWholePathBackToV1() {
        reconstruct(1)
        val before = raw { it.rows(definitions) }
        var reached = false
        try {
            open(object : Migration(7, 8) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    Migration7To8.migrate(db)
                    reached = true
                    error("injected failure")
                }
            }) { fail("Unexpected successful migration") }
        } catch (_: RuntimeException) {
            assertTrue(reached)
            raw {
                assertEquals(1, it.version)
                assertEquals(before, it.rows(definitions))
                assertEquals("9", it.scalar("SELECT count(*) FROM schedule_lesson"))
            }
        }
    }

    @Test fun largeDatasetPreservesEverySliceDayAndPosition() {
        createV7(file)
        raw { db ->
            db.execSQL("""WITH RECURSIVE n(i) AS (SELECT 10 UNION ALL SELECT i+1 FROM n WHERE i<3009)
                INSERT INTO schedule(id,kind,owner_id,period_key,slice,received_at,saved_at)
                SELECT i,'GROUP',11,'semester:1',CAST(i AS TEXT),4100000000+i,'synthetic' FROM n WHERE i!=101""")
            db.execSQL("INSERT INTO schedule_day SELECT id,1,'Пн' FROM schedule WHERE id>=10")
            db.execSQL("""INSERT INTO schedule_lesson(schedule_id,weekday,position,lesson_id,details)
                SELECT id,1,0,62,'synthetic' FROM schedule WHERE id>=10""")
        }
        val before = original()
        assertEquals(9060, before.values.sumOf { it.size })
        assertEquals(before, migrated())
    }
}
