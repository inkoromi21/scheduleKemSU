package ru.schedulekemsu.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.util.Locale

internal const val UNIVERSITY_SCHEDULE_DB = "university-schedules.db"

internal class UniversityScheduleDb(context: Context) :
    SQLiteOpenHelper(context, UNIVERSITY_SCHEDULE_DB, null, 6) {

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE institute (id INTEGER PRIMARY KEY, name TEXT)
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE department (
                local_id INTEGER PRIMARY KEY, eios_id INTEGER UNIQUE, name TEXT NOT NULL,
                institute_id INTEGER REFERENCES institute(id)
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE program (
                local_id INTEGER PRIMARY KEY, eios_id INTEGER UNIQUE, name TEXT NOT NULL,
                institute_id INTEGER REFERENCES institute(id)
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX program_name ON program(institute_id, name)")
        db.execSQL("""
            CREATE TABLE entity (
                kind TEXT NOT NULL, id INTEGER NOT NULL, name TEXT NOT NULL, name_key TEXT NOT NULL,
                PRIMARY KEY(kind, id)
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX entity_name ON entity(kind, name_key)")
        db.execSQL("""
            CREATE TABLE study_group (
                id INTEGER PRIMARY KEY, kind TEXT NOT NULL DEFAULT 'GROUP' CHECK(kind = 'GROUP'),
                institute_id INTEGER REFERENCES institute(id), program_id INTEGER REFERENCES program(local_id),
                course INTEGER CHECK(course > 0), study_form TEXT,
                FOREIGN KEY(kind, id) REFERENCES entity(kind, id)
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE teacher (
                id INTEGER PRIMARY KEY, kind TEXT NOT NULL DEFAULT 'TEACHER' CHECK(kind = 'TEACHER'),
                department_id INTEGER REFERENCES department(local_id),
                FOREIGN KEY(kind, id) REFERENCES entity(kind, id)
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE subgroup (
                local_id INTEGER PRIMARY KEY, group_id INTEGER NOT NULL REFERENCES study_group(id),
                eios_id INTEGER, name TEXT, UNIQUE(group_id, eios_id), UNIQUE(group_id, local_id)
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE academic_period (
                key TEXT PRIMARY KEY, semester_id INTEGER, first_day INTEGER, last_day INTEGER,
                CHECK(first_day <= last_day)
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE academic_week (
                period_key TEXT NOT NULL REFERENCES academic_period(key), number INTEGER NOT NULL,
                eios_id INTEGER, PRIMARY KEY(period_key, number), UNIQUE(period_key, eios_id)
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE schedule (
                id INTEGER PRIMARY KEY, kind TEXT NOT NULL, owner_id INTEGER NOT NULL,
                period_key TEXT NOT NULL REFERENCES academic_period(key), slice TEXT NOT NULL,
                parity TEXT, anchor_day INTEGER, anchor_week INTEGER, source_week_id INTEGER,
                received_at INTEGER NOT NULL, saved_at TEXT NOT NULL,
                FOREIGN KEY(kind, owner_id) REFERENCES entity(kind, id),
                UNIQUE(kind, owner_id, period_key, slice)
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX schedule_received ON schedule(kind, owner_id, received_at DESC)")
        db.execSQL("""
            CREATE TABLE schedule_day (
                schedule_id INTEGER NOT NULL REFERENCES schedule(id) ON DELETE CASCADE,
                weekday INTEGER NOT NULL, name TEXT NOT NULL, PRIMARY KEY(schedule_id, weekday)
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE lesson (
                id INTEGER PRIMARY KEY, merge_key TEXT UNIQUE,
                number INTEGER NOT NULL, time TEXT NOT NULL, parity TEXT NOT NULL,
                subject TEXT NOT NULL, room TEXT, lesson_type TEXT, first_week INTEGER, last_week INTEGER,
                group_id INTEGER REFERENCES study_group(id), teacher_id INTEGER REFERENCES teacher(id),
                subgroup_id INTEGER, FOREIGN KEY(group_id, subgroup_id) REFERENCES subgroup(group_id, local_id)
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE schedule_lesson (
                schedule_id INTEGER NOT NULL, weekday INTEGER NOT NULL, position INTEGER NOT NULL,
                lesson_id INTEGER NOT NULL REFERENCES lesson(id), details TEXT NOT NULL,
                teacher_name TEXT, group_name TEXT, period_type TEXT, audience TEXT,
                PRIMARY KEY(schedule_id, weekday, position),
                FOREIGN KEY(schedule_id, weekday) REFERENCES schedule_day(schedule_id, weekday) ON DELETE CASCADE
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX schedule_lesson_entry ON schedule_lesson(lesson_id)")
        createSyncProgress(db)
        createSyncState(db)
        createObservedPeriod(db)
        createObservedWeeks(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createSyncProgress(db)
        if (oldVersion < 3) createSyncState(db)
        if (oldVersion < 4) createObservedPeriod(db)
        if (oldVersion < 5) db.execSQL("ALTER TABLE schedule_lesson ADD COLUMN audience TEXT")
        if (oldVersion < 6) createObservedWeeks(db)
    }

    private fun createObservedWeeks(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE observed_academic_week (
                day INTEGER PRIMARY KEY, number INTEGER CHECK(number > 0),
                parity TEXT CHECK(parity IN ('EVEN', 'ODD'))
            )
        """.trimIndent())
    }

    fun saveObservedWeek(week: ObservedAcademicWeek) {
        val row = values("day" to week.day, "number" to week.number, "parity" to week.parity?.name)
        check(writableDatabase.insertWithOnConflict("observed_academic_week", null, row, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
    }

    fun observedWeeks(): Map<Int, ObservedAcademicWeek> =
        readableDatabase.rawQuery("SELECT day, number, parity FROM observed_academic_week", null).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) {
                    val day = cursor.getInt(0)
                    put(day, ObservedAcademicWeek(day, cursor.intOrNull(1), cursor.getString(2)?.let(Week::valueOf)))
                }
            }
        }

    private fun createObservedPeriod(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE observed_academic_period (
                id INTEGER PRIMARY KEY CHECK(id = 1), period_key TEXT NOT NULL,
                observed_day INTEGER NOT NULL, first_day INTEGER NOT NULL, last_day INTEGER NOT NULL
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE university_schedule_failure (
                kind TEXT NOT NULL, owner_id INTEGER NOT NULL, period_key TEXT NOT NULL, slice TEXT NOT NULL,
                PRIMARY KEY(kind, owner_id, period_key, slice)
            )
        """.trimIndent())
    }

    fun activePeriod(): AcademicPeriod? = readableDatabase.observedPeriod()

    private fun SQLiteDatabase.observedPeriod(): AcademicPeriod? = rawQuery("""
        SELECT period_key, first_day, last_day, observed_day FROM observed_academic_period WHERE id = 1
    """.trimIndent(), null).use {
        if (it.moveToFirst()) AcademicPeriod(it.getString(0), it.getInt(1), it.getInt(2), it.getInt(3)) else null
    }

    fun observePeriod(period: AcademicPeriod): AcademicPeriod = writableDatabase.inTransaction {
        val previous = observedPeriod()
        if (previous != null && period.observedDay < previous.observedDay) return@inTransaction previous
        val firstDay = when {
            previous == null -> period.firstDay
            previous.key == period.key -> previous.firstDay
            else -> maxOf(period.firstDay, previous.observedDay + 1).coerceAtMost(period.observedDay)
        }
        val bounded = period.copy(firstDay = firstDay)
        if (previous != null && previous.key != bounded.key) {
            val lastDay = bounded.firstDay - 1
            update("academic_period", values("last_day" to lastDay), """
                key = ? AND (last_day IS NULL OR last_day > ?) AND (first_day IS NULL OR first_day <= ?)
            """.trimIndent(), arrayOf(previous.key, lastDay.toString(), lastDay.toString()))
        }
        insertWithOnConflict("observed_academic_period", null, values(
            "id" to 1, "period_key" to bounded.key, "observed_day" to bounded.observedDay,
            "first_day" to bounded.firstDay, "last_day" to bounded.lastDay
        ), SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) }
        bounded
    }

    private fun createSyncProgress(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE university_sync_progress (
                period_key TEXT NOT NULL, task TEXT NOT NULL, result TEXT,
                PRIMARY KEY(period_key, task)
            )
        """.trimIndent())
    }

    private fun createSyncState(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE university_sync_state (
                id INTEGER PRIMARY KEY CHECK(id = 1), last_completed_at INTEGER,
                run_key TEXT, period_key TEXT, started_at INTEGER
            )
        """.trimIndent())
        db.execSQL("INSERT INTO university_sync_state(id) VALUES (1)")
    }

    fun syncDelayMillis(now: Long): Long = readableDatabase.rawQuery("""
        SELECT last_completed_at, run_key FROM university_sync_state WHERE id = 1
    """.trimIndent(), null).use {
        check(it.moveToFirst())
        if (it.isNull(0) || !it.isNull(1)) 0L
        else (it.getLong(0) + UNIVERSITY_SYNC_INTERVAL - now).coerceIn(0L, UNIVERSITY_SYNC_INTERVAL)
    }

    fun beginSync(period: String, now: Long): UniversitySyncRun = writableDatabase.inTransaction {
        val existing = rawQuery("""
            SELECT run_key, period_key, started_at FROM university_sync_state WHERE id = 1
        """.trimIndent(), null).use {
            if (it.moveToFirst() && !it.isNull(0) && it.getString(1) == period)
                UniversitySyncRun(it.getString(0), period, it.getLong(2))
            else null
        }
        if (existing != null) return@inTransaction existing

        val run = UniversitySyncRun(java.util.UUID.randomUUID().toString(), period, now)
        delete("university_sync_progress", null, null)
        update("university_sync_state", values("run_key" to run.key, "period_key" to period, "started_at" to now),
            "id = 1", null)
        run
    }

    fun finishSync(run: UniversitySyncRun, now: Long) {
        writableDatabase.inTransaction {
            val updated = update("university_sync_state", values(
                "last_completed_at" to now, "run_key" to null, "period_key" to null, "started_at" to null
            ), "id = 1 AND run_key = ?", arrayOf(run.key))
            check(updated == 1)
            delete("university_sync_progress", "period_key = ?", arrayOf(run.key))
        }
    }

    fun syncProgress(run: UniversitySyncRun): Map<String, String?> =
        readableDatabase.rawQuery(
            "SELECT task, result FROM university_sync_progress WHERE period_key = ?", arrayOf(run.key)
        ).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) put(cursor.getString(0), cursor.getString(1))
            }
        }

    private fun SQLiteDatabase.completeSyncTask(checkpoint: SyncCheckpoint, result: String? = null) {
        insertWithOnConflict("university_sync_progress", null,
            values("period_key" to checkpoint.run.key, "task" to checkpoint.task, "result" to result),
            SQLiteDatabase.CONFLICT_REPLACE)
            .also { check(it != -1L) }
    }

    fun recordUnavailableSchedule(choice: Choice, weekId: Int?, checkpoint: SyncCheckpoint) {
        writableDatabase.inTransaction {
            insertWithOnConflict("university_schedule_failure", null, values(
                "kind" to checkNotNull(choice.kind).name, "owner_id" to choice.id,
                "period_key" to checkpoint.run.period, "slice" to weekId?.toString().orEmpty()
            ), SQLiteDatabase.CONFLICT_IGNORE)
            completeSyncTask(checkpoint, "unavailable")
        }
    }

    fun scheduleRefreshFailed(choice: Choice): Boolean {
        val db = readableDatabase
        val period = db.observedPeriod()?.key ?: return false
        return db.id("""
            SELECT owner_id FROM university_schedule_failure
            WHERE kind = ? AND owner_id = ? AND period_key = ? LIMIT 1
        """.trimIndent(), checkNotNull(choice.kind).name, choice.id.toString(), period) != null
    }

    fun completeCachedSchedule(choice: Choice, weekId: Int?, checkpoint: SyncCheckpoint): Boolean =
        writableDatabase.inTransaction {
            val cached = id("""
                SELECT id FROM schedule WHERE kind = ? AND owner_id = ? AND period_key = ? AND slice = ?
                    AND received_at >= ?
            """.trimIndent(), checkNotNull(choice.kind).name, choice.id.toString(),
                checkpoint.run.period, weekId?.toString().orEmpty(), checkpoint.run.startedAt.toString()) != null
            if (cached) completeSyncTask(checkpoint)
            cached
        }

    fun saveCatalog(catalog: Catalog, faculty: Int?, entries: List<CatalogEntry>, checkpoint: SyncCheckpoint? = null) {
        require(catalog != Catalog.OWN)
        writableDatabase.inTransaction {
            for (entry in entries) {
                val choice = entry.choice
                if (catalog == Catalog.FACULTIES) {
                    upsert("institute", values("id" to choice.id, "name" to choice.name), "id = ?", choice.id.toString())
                    continue
                }
                saveEntity(choice)
                if (catalog == Catalog.GROUPS) {
                    if (faculty != null) ensureInstitute(faculty)
                    val program = entry.programName?.takeIf(String::isNotBlank)?.let { name ->
                        saveProgram(entry.programId, name, faculty)
                    }
                    val fields = values("id" to choice.id)
                    if (entry.studyForm != null) fields.put("study_form", entry.studyForm)
                    if (entry.course != null) fields.put("course", entry.course)
                    if (faculty != null) fields.put("institute_id", faculty)
                    if (program != null) fields.put("program_id", program)
                    upsert("study_group", fields, "id = ?", choice.id.toString())
                }
                if (catalog == Catalog.TEACHERS) entry.department?.let { department ->
                    val departmentId = saveDepartment(department)
                    update("teacher", values("department_id" to departmentId), "id = ?", arrayOf(choice.id.toString()))
                }
            }
            if (checkpoint != null) completeSyncTask(checkpoint, Json.encodeToString(
                entries.map(CatalogEntry::choice)
            ))
        }
    }

    private fun SQLiteDatabase.ensureInstitute(id: Int) {
        insertWithOnConflict("institute", null, values("id" to id), SQLiteDatabase.CONFLICT_IGNORE)
    }

    private fun SQLiteDatabase.saveProgram(eiosId: Int?, name: String, institute: Int?): Long? {
        if (eiosId == null && institute == null) return null
        val existingById = eiosId?.let { id("SELECT local_id FROM program WHERE eios_id = ?", it.toString()) }
        val existing = existingById ?: institute?.let {
            val filter = if (eiosId == null) "" else " AND eios_id IS NULL"
            rawQuery("SELECT local_id FROM program WHERE institute_id = ? AND name = ?$filter LIMIT 2",
                arrayOf(it.toString(), name)).use { cursor ->
                if (!cursor.moveToFirst()) null else cursor.getLong(0).also {
                    if (cursor.moveToNext()) return null
                }
            }
        }
        val fields = values("name" to name)
        if (eiosId != null) fields.put("eios_id", eiosId)
        if (institute != null) fields.put("institute_id", institute)
        if (existing == null) return insertOrThrow("program", null, fields)
        update("program", fields, "local_id = ?", arrayOf(existing.toString()))
        return existing
    }

    private fun SQLiteDatabase.saveDepartment(department: UniversityDepartment): Long {
        val (eiosId, name, institute) = department
        if (institute != null) ensureInstitute(institute)
        val existing = eiosId?.let { id("SELECT local_id FROM department WHERE eios_id = ?", it.toString()) }
            ?: id("SELECT local_id FROM department WHERE COALESCE(institute_id, 0) = ? AND name = ? AND eios_id IS NULL",
                (institute ?: 0).toString(), name)
        val fields = values("name" to name)
        if (eiosId != null) fields.put("eios_id", eiosId)
        if (institute != null) fields.put("institute_id", institute)
        if (existing == null) return insertOrThrow("department", null, fields)
        update("department", fields, "local_id = ?", arrayOf(existing.toString()))
        return existing
    }

    fun choices(catalog: Catalog, query: String = "", faculty: Int? = null): List<Choice> {
        require(catalog != Catalog.OWN)
        val kind = catalog.kind
        val sql = when {
            kind == null -> "SELECT id, name FROM institute WHERE name IS NOT NULL ORDER BY name"
            catalog == Catalog.GROUPS && faculty != null -> """
                SELECT e.id, e.name FROM entity e JOIN study_group g ON g.id = e.id
                WHERE e.kind = ? AND g.institute_id = ? ORDER BY e.name_key
            """.trimIndent()
            else -> "SELECT id, name FROM entity WHERE kind = ? ORDER BY name_key"
        }
        val args = listOfNotNull(kind?.name, faculty?.takeIf { catalog == Catalog.GROUPS }?.toString())
        return readableDatabase.rawQuery(sql, args.toTypedArray()).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val choice = Choice(cursor.getInt(0), cursor.getString(1), kind)
                    if (choice.matchesNameQuery(query)) add(choice)
                }
            }
        }
    }

    fun directory(kind: ScheduleKind): List<ScheduleDirectoryEntry> {
        require(kind == ScheduleKind.GROUP || kind == ScheduleKind.TEACHER)
        return readableDatabase.rawQuery("""
            SELECT e.id, e.name, i.name, p.name, g.study_form, d.name, g.course
            FROM entity e
            LEFT JOIN study_group g ON e.kind = 'GROUP' AND g.id = e.id
            LEFT JOIN teacher t ON e.kind = 'TEACHER' AND t.id = e.id
            LEFT JOIN department d ON d.local_id = t.department_id
            LEFT JOIN institute i ON i.id = COALESCE(g.institute_id, d.institute_id)
            LEFT JOIN program p ON p.local_id = g.program_id
            WHERE e.kind = ? ORDER BY e.name_key, e.id
        """.trimIndent(), arrayOf(kind.name)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(ScheduleDirectoryEntry(
                    Choice(cursor.getInt(0), cursor.getString(1), kind),
                    faculty = cursor.getString(2),
                    program = cursor.getString(3),
                    studyForm = cursor.getString(4),
                    department = cursor.getString(5),
                    course = if (cursor.isNull(6)) null else cursor.getInt(6)
                ))
            }
        }
    }

    fun hasScheduleDirectory(): Boolean =
        readableDatabase.id("SELECT id FROM entity WHERE kind IN ('GROUP', 'TEACHER') LIMIT 1") != null

    fun saveSchedules(tables: List<TimeTable>, checkpoint: SyncCheckpoint? = null) {
        require(tables.none { it.snapshot.personal })
        if (tables.isEmpty()) return
        writableDatabase.inTransaction {
            for (table in tables) saveTable(table)
            if (checkpoint != null) completeSyncTask(checkpoint)
        }
    }

    private fun SQLiteDatabase.saveTable(table: TimeTable) {
        val snapshot = table.snapshot
        val period = snapshot.periodKey
        val receivedAt = requireNotNull(snapshot.receivedAt)
        val slice = snapshot.sourceWeekId?.toString().orEmpty()
        val key = arrayOf(snapshot.kind.name, snapshot.id.toString(), period, slice)
        val where = "kind = ? AND owner_id = ? AND period_key = ? AND slice = ?"
        val old = id("SELECT received_at FROM schedule WHERE $where", *key)
        if (old != null && old > receivedAt) return
        val replacedLessons = if (old == null) emptyList() else rawQuery("""
            SELECT DISTINCT sl.lesson_id FROM schedule_lesson sl JOIN schedule s ON s.id = sl.schedule_id
            WHERE s.kind = ? AND s.owner_id = ? AND s.period_key = ? AND s.slice = ?
        """.trimIndent(), key).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getLong(0).toString()) }
        }

        saveEntity(table.choice)
        insertWithOnConflict("academic_period", null, values("key" to period, "semester_id" to snapshot.semesterId),
            SQLiteDatabase.CONFLICT_IGNORE)
        val bounds = values()
        if (snapshot.firstDay != null) bounds.put("first_day", snapshot.firstDay)
        if (snapshot.lastDay != null) {
            val active = observedPeriod()
            val end = if (active != null && active.key != period &&
                snapshot.referenceDay?.let { it < active.firstDay } == true
            ) minOf(snapshot.lastDay, active.firstDay - 1) else snapshot.lastDay
            val archivedEnd = id("SELECT last_day FROM academic_period WHERE key = ? AND last_day IS NOT NULL", period)
            val lastDay = if (active?.key == period || archivedEnd == null) end else minOf(end, archivedEnd.toInt())
            if (snapshot.firstDay == null || snapshot.firstDay <= lastDay) bounds.put("last_day", lastDay)
        }
        if (bounds.size() > 0) update("academic_period", bounds, "key = ?", arrayOf(period))
        for (number in (snapshot.semesterWeeks + snapshot.weekIds.keys).distinct()) {
            val eiosId = snapshot.weekIds[number]
            val inserted = insertWithOnConflict("academic_week", null,
                values("period_key" to period, "number" to number, "eios_id" to eiosId),
                SQLiteDatabase.CONFLICT_IGNORE)
            if (inserted == -1L && eiosId != null) {
                update("academic_week", values("eios_id" to eiosId),
                    "period_key = ? AND number = ? AND eios_id IS NULL", arrayOf(period, number.toString()))
            }
        }
        delete("schedule", where, key)
        val scheduleId = insertOrThrow("schedule", null, values(
            "kind" to snapshot.kind.name, "owner_id" to snapshot.id, "period_key" to period, "slice" to slice,
            "parity" to snapshot.week?.name, "anchor_day" to snapshot.referenceDay,
            "anchor_week" to snapshot.referenceWeek, "source_week_id" to snapshot.sourceWeekId,
            "received_at" to receivedAt, "saved_at" to snapshot.savedAt
        ))
        for (day in table.days) {
            insertOrThrow("schedule_day", null, values("schedule_id" to scheduleId, "weekday" to day.number, "name" to day.name))
            val entries = day.lessons.map { lesson -> lesson to participants(table.choice, lesson) }
            val keys = entries.map { (lesson, people) -> mergeKey(period, day.number, lesson, people) }
            val counts = keys.filterNotNull().groupingBy { it }.eachCount()
            entries.forEachIndexed { position, (lesson, people) ->
                val mergeKey = keys[position]?.takeIf { counts[it] == 1 }
                val lessonId = mergeKey?.let { id("SELECT id FROM lesson WHERE merge_key = ?", it) }
                    ?: insertOrThrow("lesson", null, values(
                        "merge_key" to mergeKey, "number" to lesson.number, "time" to lesson.time,
                        "parity" to lesson.week.name, "subject" to lesson.subject, "room" to lesson.room,
                        "lesson_type" to lesson.lessonType, "first_week" to lesson.weeks?.first,
                        "last_week" to lesson.weeks?.last, "group_id" to people.first,
                        "teacher_id" to people.second
                    ))
                val audience = lesson.audience.takeUnless { it == LessonAudience.Unknown }
                insertOrThrow("schedule_lesson", null, values(
                    "schedule_id" to scheduleId, "weekday" to day.number, "position" to position, "lesson_id" to lessonId,
                    "details" to lesson.details, "teacher_name" to lesson.teacherName,
                    "group_name" to lesson.groupName, "period_type" to lesson.periodType,
                    "audience" to audience?.let { Json.encodeToString<LessonAudience>(it) }
                ))
            }
        }
        for (ids in replacedLessons.chunked(400)) {
            val placeholders = ids.joinToString(",") { "?" }
            delete("lesson",
                "id IN ($placeholders) AND NOT EXISTS (SELECT 1 FROM schedule_lesson WHERE lesson_id = lesson.id)",
                ids.toTypedArray())
        }
        delete("university_schedule_failure", where, key)
    }

    fun schedule(choice: Choice, weekday: Int? = null): TimeTable? {
        val kind = requireNotNull(choice.kind)
        val db = readableDatabase
        return db.inTransaction {
            val weeksByPeriod = mutableMapOf<String, Map<Int, Int?>>()
            rawQuery("""
                SELECT s.id, s.parity, s.anchor_day, s.anchor_week, s.source_week_id, s.received_at,
                       s.saved_at, p.semester_id, e.name, p.first_day, p.last_day, s.period_key
                FROM schedule s JOIN academic_period p ON p.key = s.period_key
                JOIN entity e ON e.kind = s.kind AND e.id = s.owner_id
                WHERE s.kind = ? AND s.owner_id = ?
                ORDER BY s.received_at DESC, s.id DESC
            """.trimIndent(), arrayOf(kind.name, choice.id.toString())).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val period = cursor.getString(11)
                        val weeks = weeksByPeriod.getOrPut(period) {
                            rawQuery("SELECT number, eios_id FROM academic_week WHERE period_key = ? ORDER BY number",
                                arrayOf(period)).use { storedWeeks ->
                                buildMap {
                                    while (storedWeeks.moveToNext()) put(storedWeeks.getInt(0), storedWeeks.intOrNull(1))
                                }
                            }
                        }
                        val snapshot = ScheduleSnapshot(
                            choice.id, cursor.getString(8), kind, cursor.getString(1)?.let { Week.valueOf(it) },
                            JsonObject(emptyMap()), cursor.getString(6),
                            referenceDay = cursor.intOrNull(2), referenceWeek = cursor.intOrNull(3),
                            semesterWeeks = weeks.keys.toList(),
                            weekIds = weeks.mapNotNull { (number, id) -> id?.let { number to it } }.toMap(),
                            sourceWeekId = cursor.intOrNull(4), receivedAt = cursor.getLong(5),
                            semesterId = cursor.intOrNull(7),
                            firstDay = cursor.intOrNull(9), lastDay = cursor.intOrNull(10),
                            storedPeriodKey = period
                        )
                        add(TimeTable(snapshot, readDays(cursor.getLong(0), weekday)))
                    }
                }
            }.currentPeriodTable()
        }
    }

    private fun SQLiteDatabase.readDays(scheduleId: Long, weekday: Int?): List<ScheduleDay> =
        rawQuery("""
            SELECT d.weekday, d.name, l.id, l.number, l.time, l.parity, l.subject, l.room,
                   s.details, l.first_week, l.last_week, l.lesson_type, s.teacher_name,
                   s.group_name, s.period_type, s.audience, g.eios_id, g.name
            FROM schedule_day d LEFT JOIN schedule_lesson s
                ON s.schedule_id = d.schedule_id AND s.weekday = d.weekday
            LEFT JOIN lesson l ON l.id = s.lesson_id
            LEFT JOIN subgroup g ON g.local_id = l.subgroup_id
            WHERE d.schedule_id = ? ${if (weekday == null) "" else "AND d.weekday = ?"}
            ORDER BY d.weekday, s.position
        """.trimIndent(), listOfNotNull(scheduleId.toString(), weekday?.toString()).toTypedArray()).use { cursor ->
            val days = linkedMapOf<Pair<Int, String>, MutableList<Lesson>>()
            while (cursor.moveToNext()) {
                val lessons = days.getOrPut(cursor.getInt(0) to cursor.getString(1)) { mutableListOf() }
                if (cursor.isNull(2)) continue
                val audience = cursor.getString(15)?.let { Json.decodeFromString<LessonAudience>(it) }
                    ?: cursor.intOrNull(16)?.let { LessonAudience.Subgroups(mapOf(it to cursor.getString(17))) }
                    ?: LessonAudience.Unknown
                lessons += Lesson(
                    cursor.getInt(3), cursor.getString(4), Week.valueOf(cursor.getString(5)),
                    cursor.getString(6), cursor.getString(7), cursor.getString(8),
                    cursor.intOrNull(9)?.let { it..cursor.getInt(10) },
                    cursor.getString(11), cursor.getString(12), cursor.getString(13),
                    cursor.getString(14), audience
                )
            }
            days.map { (day, lessons) -> ScheduleDay(day.second, lessons, day.first) }
        }

    private fun SQLiteDatabase.saveEntity(choice: Choice) {
        val kind = requireNotNull(choice.kind)
        upsert("entity", values("kind" to kind.name, "id" to choice.id, "name" to choice.name,
            "name_key" to choice.name.nameKey()), "kind = ? AND id = ?", kind.name, choice.id.toString())
        val table = when (kind) {
            ScheduleKind.GROUP -> "study_group"
            ScheduleKind.TEACHER -> "teacher"
            ScheduleKind.ROOM -> return
        }
        insertWithOnConflict(table, null, values("id" to choice.id), SQLiteDatabase.CONFLICT_IGNORE)
    }

    private fun SQLiteDatabase.participants(choice: Choice, lesson: Lesson): Pair<Long?, Long?> {
        fun resolve(kind: ScheduleKind, name: String?): Long? {
            if (choice.kind == kind) return choice.id.toLong()
            if (name.isNullOrBlank()) return null
            return rawQuery("SELECT id FROM entity WHERE kind = ? AND name_key = ? LIMIT 2",
                arrayOf(kind.name, name.nameKey())).use { cursor ->
                if (!cursor.moveToFirst()) null else cursor.getLong(0).takeUnless { cursor.moveToNext() }
            }
        }
        return resolve(ScheduleKind.GROUP, lesson.groupName) to resolve(ScheduleKind.TEACHER, lesson.teacherName)
    }

    private fun mergeKey(period: String, weekday: Int, lesson: Lesson, people: Pair<Long?, Long?>): String? {
        if (period == "undated" || people.first == null || people.second == null || lesson.weeks == null ||
            lesson.room.isNullOrBlank() || lesson.lessonType.isNullOrBlank() || lesson.subject == "Занятие" ||
            lesson.audience is LessonAudience.Subgroups
        ) return null
        return listOf(period, weekday, lesson.number, lesson.time, lesson.week.name,
            lesson.subject, lesson.room, lesson.lessonType,
            lesson.weeks.first, lesson.weeks.last, people.first, people.second)
            .joinToString("") { "${it.toString().length}:$it" }
    }

    private fun String.nameKey() = trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)
}

private fun android.database.Cursor.intOrNull(index: Int) = if (isNull(index)) null else getInt(index)

private fun SQLiteDatabase.id(sql: String, vararg args: String): Long? =
    rawQuery(sql, arrayOf(*args)).use { if (it.moveToFirst()) it.getLong(0) else null }

private fun SQLiteDatabase.upsert(table: String, fields: ContentValues, where: String, vararg args: String) {
    if (update(table, fields, where, arrayOf(*args)) == 0) insertOrThrow(table, null, fields)
}

private inline fun <T> SQLiteDatabase.inTransaction(action: SQLiteDatabase.() -> T): T {
    beginTransactionNonExclusive()
    try {
        val result = action()
        setTransactionSuccessful()
        return result
    } finally {
        endTransaction()
    }
}

private fun values(vararg fields: Pair<String, Any?>) = ContentValues().apply {
    for ((column, value) in fields) {
        when (value) {
            null -> putNull(column)
            is String -> put(column, value)
            is Int -> put(column, value)
            is Long -> put(column, value)
            else -> error("Unsupported database value")
        }
    }
}
