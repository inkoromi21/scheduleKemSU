package ru.schedulekemsu.app.room

import android.util.Log
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

// SQLiteOpenHelper wraps the complete Room path, schema validation and user_version in one transaction.
internal object Migration7To8 : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        var phase = "source"
        try {
            check(db.inTransaction())
            check(db.scalar("PRAGMA foreign_keys") == "1")
            db.verifyIntegrity()
            db.verifySource()

            val rebuild = tablesV8.filterValues { it != null }.keys.toList()
            phase = "rename"
            // Keep the entire old graph intact until all copies succeed. No PRAGMA changes in a transaction.
            for (table in rebuild.asReversed()) db.execSQL("ALTER TABLE $table RENAME TO v7_$table")
            for (index in listOf("program_name", "schedule_received", "schedule_lesson_entry")) {
                db.execSQL("DROP INDEX $index")
            }

            phase = "create"
            tablesV8.values.filterNotNull().forEach(db::execSQL)
            // subgroup's composite UNIQUE index is required before inserting lessons.
            indicesV8.forEach(db::execSQL)
            installChecks(db::execSQL)
            db.verifyChecks()

            for (table in rebuild) {
                phase = "copy_$table"
                val columns = db.columns(table)
                check(columns == db.columns("v7_$table")) { "Incompatible columns or primary key in $table" }
                val projection = columns.keys.joinToString { "`$it`" }
                db.execSQL("INSERT INTO $table ($projection) SELECT $projection FROM v7_$table")
                check(db.scalar("SELECT changes()") == db.scalar("SELECT count(*) FROM v7_$table"))
            }
            phase = "cleanup"
            for (table in rebuild.asReversed()) db.execSQL("DROP TABLE v7_$table")
            phase = "target"
            db.verifyIntegrity()
        } catch (failure: Exception) {
            // Do not log exception messages, SQL values or paths. Propagate so the helper rolls back.
            Log.e("KemsuStorage", "migration_7_8 $phase ${failure.javaClass.simpleName}")
            throw failure
        }
    }

    private fun SupportSQLiteDatabase.verifyIntegrity() {
        check(scalar("PRAGMA integrity_check") == "ok") { "University database integrity check failed" }
        query("PRAGMA foreign_key_check").use { check(!it.moveToFirst()) { "Invalid university reference" } }
    }

    private fun SupportSQLiteDatabase.verifySource() {
        val expected = tablesV8.keys + setOf("program_name", "entity_name", "schedule_received", "schedule_lesson_entry")
        val objects = query("""
            SELECT name FROM sqlite_master WHERE sql IS NOT NULL AND name != 'android_metadata'
            AND name NOT GLOB 'sqlite_*'
        """).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        check(objects == expected) { "Unexpected university schema" }
        check(scalar("SELECT count(*) FROM university_sync_state WHERE id=1") == "1") { "Missing sync state" }
        check(scalar("SELECT count(*) FROM academic_period WHERE key IS NULL") == "0") { "Null period key" }
        check(scalar("SELECT count(*) FROM directory_refresh WHERE catalog IS NULL") == "0") { "Null catalog" }

        // Reject values that would silently change storage class or overflow an Int in the DAO.
        for (table in tablesV8.keys) {
            val invalid = columns(table).map { (name, column) ->
                val field = "`$name`"
                val long = name in longColumns || (name == "id" && table in setOf("lesson", "schedule"))
                val range = if (column.type == "INTEGER" && !long) " OR $field NOT BETWEEN -2147483648 AND 2147483647" else ""
                "(typeof($field) NOT IN ('null','${column.type.lowercase()}')$range)"
            }
            query("SELECT 1 FROM $table WHERE ${invalid.joinToString(" OR ")} LIMIT 1").use {
                check(!it.moveToFirst()) { "Unsupported value in $table" }
            }
        }
    }

    private val longColumns = setOf(
        "local_id", "program_id", "department_id", "subgroup_id", "schedule_id", "lesson_id",
        "received_at", "completed_at", "last_completed_at", "started_at"
    )

    private data class Column(val type: String, val keyPosition: Int, val required: Boolean, val default: String?)

    private fun SupportSQLiteDatabase.columns(table: String) = query("PRAGMA table_info($table)").use { cursor ->
        buildMap {
            while (cursor.moveToNext()) {
                val name = cursor.getString(1)
                val type = cursor.getString(2)
                check(name.matches(Regex("[a-z_]+")) && (type == "INTEGER" || type == "TEXT"))
                // Room makes single-column primary keys explicitly NOT NULL. Check the two TEXT keys above.
                val position = cursor.getInt(5)
                put(name, Column(type, position, position > 0 || cursor.getInt(3) != 0, cursor.getString(4)))
            }
        }
    }

    private fun SupportSQLiteDatabase.scalar(sql: String) = query(sql).use {
        check(it.moveToFirst())
        it.getString(0)
    }
}

// Additive steps mirror UniversityScheduleDb.onUpgrade. Room runs these before the same 7 -> 8 step.
private fun legacyStep(version: Int, vararg statements: String) = object : Migration(version, version + 1) {
    override fun migrate(db: SupportSQLiteDatabase) {
        statements.forEach(db::execSQL)
    }
}

internal val legacySteps = arrayOf<Migration>(
    legacyStep(1, """CREATE TABLE university_sync_progress (
        period_key TEXT NOT NULL, task TEXT NOT NULL, result TEXT, PRIMARY KEY(period_key, task))"""),
    legacyStep(2, """CREATE TABLE university_sync_state (
        id INTEGER PRIMARY KEY CHECK(id = 1), last_completed_at INTEGER,
        run_key TEXT, period_key TEXT, started_at INTEGER)""",
        "INSERT INTO university_sync_state(id) VALUES (1)"),
    legacyStep(3, """CREATE TABLE observed_academic_period (
        id INTEGER PRIMARY KEY CHECK(id = 1), period_key TEXT NOT NULL,
        observed_day INTEGER NOT NULL, first_day INTEGER NOT NULL, last_day INTEGER NOT NULL)""",
        """CREATE TABLE university_schedule_failure (
        kind TEXT NOT NULL, owner_id INTEGER NOT NULL, period_key TEXT NOT NULL, slice TEXT NOT NULL,
        PRIMARY KEY(kind, owner_id, period_key, slice))"""),
    legacyStep(4, "ALTER TABLE schedule_lesson ADD COLUMN audience TEXT"),
    legacyStep(5, """CREATE TABLE observed_academic_week (
        day INTEGER PRIMARY KEY, number INTEGER CHECK(number > 0),
        parity TEXT CHECK(parity IN ('EVEN', 'ODD')))"""),
    legacyStep(6, "CREATE TABLE directory_refresh (catalog TEXT PRIMARY KEY, completed_at INTEGER NOT NULL)")
)
