package ru.schedulekemsu.app

import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import org.junit.Assert.*
import org.junit.Test

internal class UniversityScheduleDbTest : StorageFixture() {
    private fun seeded(): UniversityScheduleDb {
        createV7(context.getDatabasePath(UNIVERSITY_SCHEDULE_DB))
        return database()
    }

    private fun SQLiteDatabase.definition() = rows(
        """SELECT type,name,tbl_name,sql FROM sqlite_master
           WHERE name NOT LIKE 'sqlite_%' AND name != 'android_metadata' ORDER BY type,name"""
    ).map { row -> row.map { it?.replace(Regex("\\s+"), " ") } }

    @Test fun newDatabaseMatchesFrozenTablesIndicesAndConstraints() {
        val db = database().writableDatabase
        assertEquals(7, db.version)
        assertEquals("1", db.scalar("PRAGMA foreign_keys"))
        assertEquals("1", db.scalar("SELECT id FROM university_sync_state"))
        val file = context.getDatabasePath("frozen-v7.db")
        createV7(file)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { frozen ->
            val expected = frozen.definition()
            assertEquals(19, expected.count { it.first() == "table" })
            assertEquals(4, expected.count { it.first() == "index" })
            assertEquals(expected, db.definition())
            assertEquals("ok", frozen.scalar("PRAGMA integrity_check"))
            assertTrue(frozen.rows("PRAGMA foreign_key_check").isEmpty())
        }
    }

    @Test fun v6UpgradeAddsRefreshTableWithoutLosingSchedules() {
        val old = seeded().writableDatabase
        old.execSQL("DROP TABLE directory_refresh")
        old.version = 6
        closeStores()
        val upgraded = database()
        assertEquals(7, upgraded.readableDatabase.version)
        assertNull(upgraded.directoryUpdatedAt(Catalog.GROUPS))
        assertEquals(3, upgraded.schedule(group)!!.lessonsOn(MONDAY)!!.size)
        assertEquals("900", upgraded.readableDatabase.scalar("SELECT last_completed_at FROM university_sync_state"))
    }

    @Test fun reconstructedV1ThroughV5RetainExistingLessonsOnUpgrade() {
        // Reverse the additive steps of onUpgrade. These are synthetic inputs, not archived APKs.
        val file = context.getDatabasePath(UNIVERSITY_SCHEDULE_DB)
        val columns = "schedule_id,weekday,position,lesson_id,details,teacher_name,group_name,period_type"
        for (version in 1..5) {
            createV7(file)
            val before = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                val added = mapOf("university_sync_progress" to 2, "university_sync_state" to 3,
                    "observed_academic_period" to 4, "university_schedule_failure" to 4,
                    "observed_academic_week" to 6, "directory_refresh" to 7)
                for ((name, since) in added) if (version < since) db.execSQL("DROP TABLE $name")
                if (version < 5) {
                    val ddl = db.scalar("SELECT sql FROM sqlite_master WHERE name='schedule_lesson'")!!
                    db.execSQL("ALTER TABLE schedule_lesson RENAME TO previous_links")
                    db.execSQL(ddl.replace(", audience TEXT", ""))
                    db.execSQL("INSERT INTO schedule_lesson SELECT $columns FROM previous_links")
                    db.execSQL("DROP TABLE previous_links")
                    db.execSQL("CREATE INDEX schedule_lesson_entry ON schedule_lesson(lesson_id)")
                }
                db.version = version
                db.rows("SELECT $columns FROM schedule_lesson ORDER BY 1,2,3")
            }
            val helper = database()
            val migrated = helper.readableDatabase
            assertEquals(7, migrated.version)
            assertEquals(before, migrated.rows("SELECT $columns FROM schedule_lesson ORDER BY 1,2,3"))
            assertEquals("1", migrated.scalar("SELECT id FROM university_sync_state"))
            assertEquals(if (version < 5) "0" else "2", migrated.scalar("SELECT count(audience) FROM schedule_lesson"))
            assertEquals(3, helper.schedule(group)!!.lessonsOn(MONDAY)!!.size)
            assertTrue(migrated.rows("PRAGMA foreign_key_check").isEmpty())
            closeStores()
            check(context.deleteDatabase(UNIVERSITY_SCHEDULE_DB))
        }
    }

    @Test fun catalogsRoundTripPartialUpdatesAndSearch() {
        val db = database()
        fun entry(choice: Choice) = CatalogEntry(choice, null, null)
        db.saveCatalog(Catalog.FACULTIES, null, listOf(entry(Choice(1, "Институт", null))))
        val item = CatalogEntry(group, "Модели", "Очная", course = 2, programId = 41)
        db.saveCatalog(Catalog.GROUPS, 1, listOf(item, item))
        val renamed = group.copy(name = "ТЕСТ-21")
        db.saveCatalog(Catalog.GROUPS, 1, listOf(entry(renamed)))
        val instructor = entry(teacher).copy(department = UniversityDepartment(31, "Системы", 1))
        db.saveCatalog(Catalog.TEACHERS, null, listOf(instructor, instructor))
        closeStores()
        val opened = database()
        assertEquals(listOf(renamed), opened.choices(Catalog.GROUPS, "тест 21", 1))
        assertTrue(opened.choices(Catalog.GROUPS, "11", 1).isEmpty())
        assertTrue(opened.choices(Catalog.GROUPS, faculty = 2).isEmpty())
        assertEquals(listOf(teacher), opened.choices(Catalog.TEACHERS, "альф л"))
        assertEquals("Институт", opened.instituteName(group.id, null))
        assertEquals("Системы", opened.directory(ScheduleKind.TEACHER).single().department)
        val result = opened.directory(ScheduleKind.GROUP).single()
        assertEquals("Модели", result.program)
        assertEquals("Очная", result.studyForm)
        assertEquals(2, result.course)
    }

    @Test fun readsArchiveSlicesEmptyDaysAndMissingCoverage() {
        val db = seeded()
        val table = db.schedule(group)!!
        val active = db.activePeriod()
        assertEquals(PERIOD, active!!.key)
        assertEquals(setOf(1, 2), table.weekTables.keys)
        assertEquals("semester:1", table.previousPeriods.single().snapshot.periodKey)
        assertEquals("Архив", table.lessonsOn(MONDAY - 28, active)!!.single().subject)
        assertEquals(listOf("Модели", "Практика, п/г 3", "Семинар"),
            table.lessonsOn(MONDAY, active)!!.map { it.subject })
        assertEquals(emptyList<Lesson>(), table.lessonsOn(MONDAY + 1, active))
        assertEquals("Системы", table.lessonsOn(MONDAY + 7, active)!!.single().subject)
        assertNull(table.lessonsOn(MONDAY + 14, active))
        assertEquals(listOf(2), db.schedule(group, 2)!!.weekTables.getValue(1).days.map { it.number })
        val other = db.schedule(group.copy(id = 12))!!
        assertEquals(listOf("Проект", "Проект"), other.lessonsOn(MONDAY)!!.map { it.subject })
    }

    @Test fun teacherParityAndRangeAreIndependentOfGroupWithSameId() {
        val db = seeded()
        val odd = db.schedule(teacher)!!
        assertEquals("Модели", odd.lessonsOn(MONDAY)!!.single().subject)
        assertTrue(odd.lessonsOn(MONDAY + 7)!!.isEmpty())
        assertTrue(odd.lessonsOn(MONDAY + 14)!!.isEmpty())
        val even = db.schedule(teacher.copy(id = 12))!!
        assertEquals("Системы", even.lessonsOn(MONDAY + 7)!!.single().subject)
        assertTrue(even.lessonsOn(MONDAY + 21)!!.isEmpty())
    }

    @Test fun persistsStructuredLegacyAndTextSubgroupsInOrder() {
        val db = seeded()
        val table = db.schedule(group)!!
        val monday = table.lessonsOn(MONDAY)!!
        assertEquals(LessonAudience.WholeGroup, monday[0].audience)
        assertEquals(LessonAudience.Subgroups(mapOf(Int.MIN_VALUE + 3 to "Подгруппа 3")), monday[1].audience)
        assertEquals(LessonAudience.Subgroups(mapOf(101 to "Левая")), monday[2].audience)
        assertEquals("Вторая", table.subgroupNamesById[102])
        db.saveSchedules(table.weekTables.values.toList())
        closeStores()
        val restored = database().schedule(group)!!
        assertEquals(monday, restored.lessonsOn(MONDAY))
        assertEquals(table.subgroupNamesById, restored.subgroupNamesById)
    }

    @Test fun freshSliceWinsAcrossReopenAndEqualTimestampReplaces() {
        val db = seeded()
        val first = db.schedule(group)!!.weekTables.getValue(1)
        fun revision(time: Long, subject: String): TimeTable {
            val lesson = first.days.first().lessons.first().copy(subject = subject)
            return TimeTable(first.snapshot.copy(receivedAt = time), listOf(ScheduleDay("Пн", listOf(lesson), 1)))
        }
        val fresh = revision(400, "Новая")
        db.saveSchedules(listOf(fresh, fresh, revision(399, "Старая")))
        closeStores()
        val reopened = database()
        val result = reopened.schedule(group)!!
        assertEquals(400L, result.snapshot.receivedAt)
        assertEquals("Новая", result.lessonsOn(MONDAY)!!.single().subject)
        assertEquals(2, result.weekTables.size)
        assertEquals(1, result.previousPeriods.size)
        assertEquals("6", reopened.readableDatabase.scalar("SELECT count(*) FROM schedule"))
        assertEquals("1", reopened.readableDatabase.scalar("SELECT count(*) FROM lesson WHERE subject='Новая'"))
        assertEquals("Модели", reopened.schedule(teacher)!!.lessonsOn(MONDAY)!!.single().subject)
        assertEquals("0", reopened.readableDatabase.scalar("SELECT count(*) FROM lesson WHERE id IN (63,64)"))
        reopened.saveSchedules(listOf(revision(400, "Равная")))
        assertEquals("Равная", reopened.schedule(group)!!.lessonsOn(MONDAY)!!.single().subject)
    }

    @Test fun sharedLessonSurvivesOnlyUntilLastReferenceIsReplaced() {
        val db = seeded()
        val source = db.schedule(group)!!.weekTables.getValue(1)
        val lecturer = db.schedule(teacher)!!
        db.saveSchedules(listOf(source, lecturer))
        val sql = db.readableDatabase
        assertEquals("1", sql.scalar("SELECT COUNT(*) FROM lesson WHERE subject='Модели'"))
        assertEquals("2", sql.scalar("""SELECT count(*) FROM schedule_lesson s
            JOIN lesson l ON l.id=s.lesson_id WHERE l.subject='Модели'"""))
        db.saveSchedules(listOf(TimeTable(source.snapshot, emptyList())))
        assertEquals("Модели", db.schedule(teacher)!!.lessonsOn(MONDAY)!!.single().subject)
        db.saveSchedules(listOf(TimeTable(lecturer.snapshot, emptyList())))
        assertEquals("0", sql.scalar("SELECT count(*) FROM lesson WHERE subject='Модели'"))
    }

    @Test fun invalidBatchRollsBackAndPrivateTablesAreRejected() {
        val db = seeded()
        val source = db.schedule(teacher)!!
        val first = TimeTable(source.snapshot.copy(receivedAt = 500), emptyList())
        val duplicate = TimeTable(source.snapshot.copy(receivedAt = 600), source.days + source.days)
        assertThrows(SQLiteConstraintException::class.java) { db.saveSchedules(listOf(first, duplicate)) }
        assertThrows(IllegalArgumentException::class.java) {
            db.saveSchedules(listOf(TimeTable(source.snapshot.copy(personal = true), source.days)))
        }
        assertEquals(250L, db.schedule(teacher)!!.snapshot.receivedAt)
        assertEquals(source.days, db.schedule(teacher)!!.days)
        assertTrue(db.readableDatabase.rows("PRAGMA foreign_key_check").isEmpty())
    }

    @Test fun periodBoundaryDoesNotRegressAndObservationsSurviveRestart() {
        val db = seeded()
        val original = db.activePeriod()!!
        assertEquals(original, db.observePeriod(AcademicPeriod("older", 1, 10, 5)))
        val next = AcademicPeriod("next", MONDAY, MONDAY + 35, MONDAY + 14)
        val bounded = db.observePeriod(next)
        assertEquals(MONDAY + 8, bounded.firstDay)
        val observation = ObservedAcademicWeek(MONDAY + 14, 1, Week.ODD)
        db.saveObservedWeek(observation)
        db.saveObservedWeek(observation)
        closeStores()
        val opened = database()
        assertEquals(bounded, opened.activePeriod())
        assertEquals(observation, opened.observedWeeks()[MONDAY + 14])
        assertEquals(4, opened.observedWeeks().size)
        assertEquals(MONDAY + 7, opened.schedule(group)!!.snapshot.lastDay)
    }

    @Test fun refreshMarkersAndSelectiveClearSurviveReopen() {
        val db = seeded()
        db.markDirectoryUpdated(Catalog.GROUPS, 5000)
        closeStores()
        val reopened = database()
        assertEquals(5000L, reopened.directoryUpdatedAt(Catalog.GROUPS))
        assertEquals(2000L, reopened.directoryUpdatedAt(Catalog.TEACHERS))
        val state = "SELECT last_completed_at,run_key,period_key,started_at FROM university_sync_state"
        assertEquals(listOf("900","run-1",PERIOD,"1100"), reopened.readableDatabase.rows(state).single())
        reopened.clearCachedData()
        closeStores()
        val cleared = database().readableDatabase
        assertEquals(listOf("900",null,null,null), cleared.rows(state).single())
        val tables = cleared.rows("""SELECT name FROM sqlite_master WHERE type='table'
            AND name NOT LIKE 'sqlite_%' AND name NOT IN ('android_metadata','university_sync_state')""")
        assertEquals(18, tables.size)
        for ((name) in tables) assertEquals(name, "0", cleared.scalar("SELECT count(*) FROM $name"))
        assertTrue(cleared.rows("PRAGMA foreign_key_check").isEmpty())
    }
}
