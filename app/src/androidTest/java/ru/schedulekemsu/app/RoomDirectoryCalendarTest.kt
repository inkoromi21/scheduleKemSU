package ru.schedulekemsu.app

import android.database.sqlite.SQLiteConstraintException
import androidx.room.withTransaction
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test
import ru.schedulekemsu.app.room.RoomUniversityStorage
import ru.schedulekemsu.app.room.UniversityRoomDatabase

internal class RoomDirectoryCalendarTest : StorageFixture() {
    private val name = "frozen-v7.db"
    private lateinit var old: UniversityScheduleDb
    private lateinit var db: UniversityRoomDatabase
    private lateinit var room: RoomUniversityStorage

    private fun compare(seed: Boolean, block: suspend () -> Unit) {
        if (seed) {
            createV7(context.getDatabasePath(UNIVERSITY_SCHEDULE_DB))
            createV7(context.getDatabasePath(name))
        }
        old = database()
        db = if (seed) UniversityRoomDatabase.existing(context, name) else UniversityRoomDatabase.inMemory(context)
        try {
            room = RoomUniversityStorage(db)
            runBlocking { block() }
            assertTables("PRAGMA foreign_key_check")
        } finally {
            db.close()
            closeStores()
        }
    }

    private fun both(block: suspend () -> Unit) {
        compare(false, block)
        resetStorage()
        compare(true, block)
    }

    private fun assertTables(vararg tables: String) {
        for (table in tables) {
            // REPLACE in v7 can move a row. Compare every column by logical PK, including composite keys.
            val sql = if (table.startsWith("PRAGMA")) table else {
                val key = old.readableDatabase.rows("PRAGMA table_info($table)")
                    .filter { it[5] != "0" }.sortedBy { it[5]!!.toInt() }.joinToString { "`${it[1]}`" }
                "SELECT * FROM $table ORDER BY $key"
            }
            val actual = db.openHelper.writableDatabase.query(sql).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add((0 until cursor.columnCount).map { cursor.getString(it) })
                }
            }
            assertEquals(table, old.readableDatabase.rows(sql), actual)
            if (table.startsWith("PRAGMA")) assertTrue(actual.isEmpty())
        }
    }

    private fun entry(id: Int, name: String, kind: ScheduleKind? = ScheduleKind.GROUP) =
        CatalogEntry(Choice(id, name, kind), null, null)

    private suspend fun save(catalog: Catalog, faculty: Int?, vararg entries: CatalogEntry) {
        old.saveCatalog(catalog, faculty, entries.toList())
        room.saveCatalog(catalog, faculty, entries.toList())
    }

    private suspend fun directories() {
        for (kind in listOf(ScheduleKind.GROUP, ScheduleKind.TEACHER)) {
            assertEquals(old.directory(kind), room.directory(kind))
        }
        for (catalog in Catalog.entries.filterNot { it == Catalog.OWN }) {
            assertEquals(old.choices(catalog), room.choices(catalog))
        }
        assertTables("entity", "institute", "study_group", "program", "teacher", "department", "subgroup")
    }

    @Test fun queriesSortingFacultyFallbackAndEqualNames() = both {
        save(Catalog.FACULTIES, null, entry(71, "  Институт Я ", null), entry(72, " ", null))
        save(Catalog.GROUPS, 71, entry(99, " ТЕСТ  21 "), entry(80, "тест 21"), entry(75, "Я-1"))
        save(Catalog.GROUPS, 72, entry(88, "Тест-21"))
        save(Catalog.ROOMS, null, entry(99, "А-21", ScheduleKind.ROOM))
        save(Catalog.TEACHERS, null, entry(99, "Лектор Тест", ScheduleKind.TEACHER))
        for (faculty in listOf(null, 71, 72, 999)) {
            assertEquals(old.instituteName(99, faculty), room.instituteName(99, faculty))
            for (query in listOf("", "теСТ 21", "тест-21", "21", "%", "лект", "нет")) {
                for (catalog in Catalog.entries.filterNot { it == Catalog.OWN }) {
                    assertEquals(old.choices(catalog, query, faculty), room.choices(catalog, query, faculty))
                }
            }
        }
        directories()
    }

    @Test fun partialUpdatesKeepHistoryAndMissingRows() = both {
        val first = entry(11, "Г-11").copy(programName = "Информатика", course = 2, studyForm = "Очная")
        save(Catalog.GROUPS, 1, first, first, entry(91, "Г-91"))
        save(Catalog.GROUPS, 1, first.copy(programId = 777))
        save(Catalog.GROUPS, null, entry(11, "Новое имя"))
        save(Catalog.GROUPS, 1)
        directories()
        val updated = room.directory(ScheduleKind.GROUP).single { it.choice.id == 11 }
        assertEquals("Информатика", updated.program)
        assertEquals(2, updated.course)
        assertEquals("Очная", updated.studyForm)
        assertTrue(room.choices(Catalog.GROUPS).any { it.id == 91 })
        assertTables("schedule", "schedule_day", "schedule_lesson", "lesson")
    }

    @Test fun ambiguousProgramsAndDepartmentsWithAndWithoutExternalId() = both {
        val p = entry(41, "Г-41").copy(programName = "Одно имя")
        save(Catalog.GROUPS, 2, p.copy(programId = 811), p.copy(programId = 812),
            p.copy(choice = Choice(43, "Г-43", ScheduleKind.GROUP)))
        assertNull(room.directory(ScheduleKind.GROUP).single { it.choice.id == 43 }.program)
        val t = entry(11, "Тест", ScheduleKind.TEACHER)
        val noId = t.copy(department = UniversityDepartment(null, "Без ID", 7))
        save(Catalog.TEACHERS, null, noId, noId)
        directories()
        val known = t.copy(department = UniversityDepartment(555, "Данные", 7))
        save(Catalog.TEACHERS, null, known, known, t.copy(department = UniversityDepartment(555, "Системы", null)), t)
        directories()
        assertTables("schedule", "schedule_lesson")
    }

    @Test fun failedBatchRollsBackAndDoesNotAdvanceRefresh() = both {
        val before = room.directoryUpdatedAt(Catalog.GROUPS)
        save(Catalog.GROUPS, 5, entry(75, "Ранее"))
        assertEquals(before, room.directoryUpdatedAt(Catalog.GROUPS))
        val batch = listOf(entry(75, "Изменено"), entry(95, "Новая").copy(programName = "Тест", course = 0))
        expectFailure<SQLiteConstraintException> { old.saveCatalog(Catalog.GROUPS, 6, batch) }
        expectFailure<SQLiteConstraintException> { room.saveCatalog(Catalog.GROUPS, 6, batch) }
        assertEquals(before, room.directoryUpdatedAt(Catalog.GROUPS))
        assertEquals("Ранее", room.choices(Catalog.GROUPS).single { it.id == 75 }.name)
        directories()
        assertTables("directory_refresh", "university_sync_state", "university_sync_progress")
    }

    private suspend inline fun <reified E : Exception> expectFailure(block: () -> Unit) {
        try {
            block()
            fail("Expected ${E::class.simpleName}")
        } catch (e: Exception) {
            if (e !is E) throw e
        }
    }

    @Test fun invalidRequestsAreRejected() = both {
        expectFailure<IllegalArgumentException> { old.choices(Catalog.OWN) }
        expectFailure<IllegalArgumentException> { room.choices(Catalog.OWN) }
        expectFailure<IllegalArgumentException> { old.saveCatalog(Catalog.OWN, null, emptyList()) }
        expectFailure<IllegalArgumentException> { room.saveCatalog(Catalog.OWN, null, emptyList()) }
        expectFailure<IllegalArgumentException> { old.directory(ScheduleKind.ROOM) }
        expectFailure<IllegalArgumentException> { room.directory(ScheduleKind.ROOM) }
        directories()
    }

    @Test fun observationsAndInvalidParity() = both {
        for (week in listOf(ObservedAcademicWeek(MONDAY, 3, Week.ODD),
            ObservedAcademicWeek(MONDAY, null, null), ObservedAcademicWeek(MONDAY + 7, 4, Week.EVEN))) {
            old.saveObservedWeek(week)
            room.saveObservedWeek(week)
            assertEquals(old.observedWeeks(), room.observedWeeks())
        }
        val invalid = ObservedAcademicWeek(MONDAY, 1, Week.BOTH)
        expectFailure<SQLiteConstraintException> { old.saveObservedWeek(invalid) }
        expectFailure<SQLiteConstraintException> { room.saveObservedWeek(invalid) }
        assertTables("observed_academic_week")
    }

    private suspend fun observe(period: AcademicPeriod) {
        assertEquals(old.observePeriod(period), room.observePeriod(period))
        assertEquals(old.activePeriod(), room.activePeriod())
        assertTables("observed_academic_period", "academic_period")
    }

    @Test fun periodBoundariesAndLateObservations() = both {
        assertEquals(old.activePeriod(), room.activePeriod())
        observe(AcademicPeriod(PERIOD, MONDAY, MONDAY + 40, MONDAY + 8))
        observe(AcademicPeriod(PERIOD, MONDAY - 10, MONDAY + 35, MONDAY + 9))
        observe(AcademicPeriod("next", MONDAY, MONDAY + 99, MONDAY + 16))
        assertEquals(MONDAY + 10, room.activePeriod()?.firstDay)
        observe(AcademicPeriod(PERIOD, MONDAY, MONDAY + 35, MONDAY + 11))
        assertEquals("next", room.activePeriod()?.key)
    }

    private fun snapshot() = ScheduleSnapshot(91, "Г-91", ScheduleKind.GROUP, Week.ODD, JsonObject(emptyMap()),
        "2027-07-05", referenceDay = MONDAY - 7, semesterWeeks = listOf(1, 2, 2), receivedAt = 100L,
        semesterId = 91, firstDay = MONDAY - 14, lastDay = MONDAY + 15, storedPeriodKey = "semester:91")

    private suspend fun merge(row: ScheduleSnapshot) {
        old.saveSchedules(listOf(TimeTable(row, emptyList())))
        room.mergeCalendar(row)
        assertTables("academic_period", "academic_week")
    }

    @Test fun archivedBoundsAndWeekIdentifiers() = both {
        observe(AcademicPeriod(PERIOD, MONDAY, MONDAY + 40, MONDAY + 8))
        val row = snapshot()
        merge(row)
        merge(row.copy(weekIds = mapOf(1 to 901, 3 to 903), semesterId = 999))
        merge(row.copy(weekIds = mapOf(1 to 999), lastDay = MONDAY + 20))
        assertEquals(MONDAY - 1, db.calendar().period(row.periodKey)?.lastDay)
        assertEquals(listOf(901, null, 903), db.calendar().weeks(row.periodKey).map { it.eiosId })
    }

    @Test fun conflictingWeekIdRollsBackPeriodAndWeeks() = both {
        val row = snapshot().copy(weekIds = mapOf(1 to 901))
        merge(row)
        val invalid = row.copy(firstDay = MONDAY - 20, weekIds = mapOf(2 to 901))
        expectFailure<SQLiteConstraintException> { old.saveSchedules(listOf(TimeTable(invalid, emptyList()))) }
        expectFailure<SQLiteConstraintException> { room.mergeCalendar(invalid) }
        assertTables("academic_period", "academic_week")
        assertEquals(row.firstDay, db.calendar().period(row.periodKey)?.firstDay)
    }

    @Test fun nestedTransactionRollsBackDirectoryAndMarkerTogether() = both {
        expectFailure<IllegalStateException> {
            db.withTransaction {
                room.saveCatalog(Catalog.GROUPS, 9, listOf(entry(888, "Отмена")))
                room.markDirectoryUpdated(Catalog.GROUPS, 5000)
                error("rollback")
            }
        }
        directories()
        assertTables("directory_refresh")
    }

    @Test fun missingCalendarDoesNotInventAnActivePeriodOrBlockDirectoryReads() = compare(true) {
        old.writableDatabase.execSQL("DROP TABLE observed_academic_period")
        db.openHelper.writableDatabase.execSQL("DROP TABLE observed_academic_period")
        expectFailure<RuntimeException> { old.activePeriod() }
        expectFailure<RuntimeException> { room.activePeriod() }
        assertEquals(old.observedWeeks(), room.observedWeeks())
        directories()
    }

    @Test fun outerFailureRestoresArchivedBoundsAndObservation() = compare(true) {
        val before = room.activePeriod()
        expectFailure<IllegalStateException> {
            db.withTransaction {
                room.observePeriod(AcademicPeriod("next", MONDAY + 14, MONDAY + 60, MONDAY + 16))
                assertEquals(MONDAY + 13, db.calendar().period(PERIOD)?.lastDay)
                error("rollback")
            }
        }
        assertEquals(before, room.activePeriod())
        assertTables("academic_period", "observed_academic_period")
    }

    @Test fun committedDataAndRefreshSurviveReopen() = compare(true) {
        save(Catalog.GROUPS, 1, entry(77, "Г-77"))
        observe(AcademicPeriod("new", MONDAY + 14, MONDAY + 50, MONDAY + 16))
        for (time in listOf(5_000_000_000L, 4_999_999_999L)) {
            old.markDirectoryUpdated(Catalog.GROUPS, time)
            room.markDirectoryUpdated(Catalog.GROUPS, time)
        }
        db.close()
        closeStores()
        old = database()
        db = UniversityRoomDatabase.existing(context, name)
        room = RoomUniversityStorage(db)
        directories()
        assertEquals(old.activePeriod(), room.activePeriod())
        assertEquals(old.observedWeeks(), room.observedWeeks())
        assertEquals(4_999_999_999L, room.directoryUpdatedAt(Catalog.GROUPS))
        assertTables("directory_refresh", "university_sync_state", "university_sync_progress", "university_schedule_failure")
    }

    @Test fun bulkCatalogRefreshPreservesKeysAndLinks() = both {
        repeat(2) { pass ->
            val groups = (1000..1809).map {
                entry(it, "Группа $it-$pass").copy(course = 2, programId = it % 10, programName = "П-${it % 10}")
            }
            val teachers = (1000..1839).map {
                entry(it, "Преподаватель $it-$pass", ScheduleKind.TEACHER)
                    .copy(department = UniversityDepartment(it % 20, "К-${it % 20}", 9))
            }
            for ((catalog, entries) in listOf(Catalog.GROUPS to groups, Catalog.TEACHERS to teachers)) {
                old.saveCatalog(catalog, 9, entries)
                room.saveCatalog(catalog, 9, entries)
            }
            directories()
            assertEquals(810, room.choices(Catalog.GROUPS, faculty = 9).size)
            assertEquals(840, room.directory(ScheduleKind.TEACHER).count { it.choice.id >= 1000 })
            assertTables("schedule", "schedule_lesson", "lesson")
        }
    }
}
