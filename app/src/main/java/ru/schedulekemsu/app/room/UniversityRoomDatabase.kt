package ru.schedulekemsu.app.room

import android.content.Context
import android.util.Log
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import ru.schedulekemsu.app.UNIVERSITY_SCHEDULE_DB

@Database(
    entities = [
        InstituteEntity::class, DepartmentEntity::class, ProgramEntity::class, DirectoryEntryEntity::class,
        StudyGroupEntity::class, TeacherEntity::class, SubgroupEntity::class,
        AcademicPeriodEntity::class, AcademicWeekEntity::class, ObservedWeekEntity::class, ObservedPeriodEntity::class,
        ScheduleEntity::class, ScheduleDayEntity::class, LessonEntity::class, ScheduleLessonEntity::class,
        DirectoryRefreshEntity::class, ScheduleFailureEntity::class, SyncProgressEntity::class, SyncStateEntity::class
    ],
    version = 8,
    exportSchema = true
)
internal abstract class UniversityRoomDatabase : RoomDatabase() {
    abstract fun directory(): DirectoryDao
    abstract fun calendar(): CalendarDao
    abstract fun schedules(): ScheduleDao
    abstract fun sync(): SyncDao

    companion object {
        private val initialize = object : Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                installChecks(db::execSQL)
                db.execSQL("INSERT INTO university_sync_state(id) VALUES (1)")
            }
        }

        fun inMemory(context: Context): UniversityRoomDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, UniversityRoomDatabase::class.java)
                .addCallback(initialize)
                .build()

        // Called lazily on IO by the process-owned LocalData. Never publish a failed helper.
        fun openApplication(context: Context): UniversityRoomDatabase {
            val app = context.applicationContext
            val file = app.getDatabasePath(UNIVERSITY_SCHEDULE_DB)
            val fresh = !file.exists()
            if (fresh) {
                check(listOf("-wal", "-shm", "-journal").none { java.io.File(file.path + it).exists() }) {
                    "University database has orphaned sidecars"
                }
            } else {
                check(file.isFile && file.length() > 0) { "Invalid university database" }
            }
            val database = fileDatabase(app, UNIVERSITY_SCHEDULE_DB, fresh, Migration7To8)
            try {
                database.openHelper.writableDatabase
                return database
            } catch (failure: Throwable) {
                database.close()
                throw failure
            }
        }

        // Migration fixtures can override the final step only on a separate, existing file.
        fun existing(
            context: Context,
            name: String,
            migration: Migration = Migration7To8
        ): UniversityRoomDatabase {
            require(name != UNIVERSITY_SCHEDULE_DB && '/' !in name && name.isNotBlank())
            val app = context.applicationContext
            val file = app.getDatabasePath(name)
            check(file.isFile && file.length() > 0) { "Missing university database" }
            return fileDatabase(app, name, false, migration)
        }

        private fun fileDatabase(app: Context, name: String, fresh: Boolean, migration: Migration) =
            Room.databaseBuilder(app, UniversityRoomDatabase::class.java, name)
                .openHelperFactory(UniversityFileFactory(fresh))
                .addCallback(initialize)
                .addMigrations(*legacySteps, migration)
                .build()
    }
}

// Configure foreign keys before SQLiteOpenHelper starts its upgrade transaction. Keep Room's
// upgrade, identity and schema checks, but never invoke the default delete-on-corruption handler.
private class UniversityFileFactory(private val fresh: Boolean) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val delegate = configuration.callback
        val callback = object : SupportSQLiteOpenHelper.Callback(delegate.version) {
            override fun onConfigure(db: SupportSQLiteDatabase) {
                delegate.onConfigure(db)
                db.setForeignKeyConstraintsEnabled(true)
            }

            override fun onCreate(db: SupportSQLiteDatabase) {
                check(fresh) { "Expected a versioned university database" }
                delegate.onCreate(db)
            }
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                delegate.onUpgrade(db, oldVersion, newVersion)
            override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                delegate.onDowngrade(db, oldVersion, newVersion)
            override fun onOpen(db: SupportSQLiteDatabase) {
                db.verifyChecks()
                delegate.onOpen(db)
            }
            override fun onCorruption(db: SupportSQLiteDatabase) {
                Log.e("KemsuStorage", "university_database_corrupt")
                error("Corrupt university database")
            }
        }
        return FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
                .name(configuration.name)
                .callback(callback)
                .allowDataLossOnRecovery(false)
                .build()
        )
    }
}

// Room's identity hash excludes triggers. Refuse an incomplete file even when its hash still matches.
internal fun SupportSQLiteDatabase.verifyChecks() {
    val actual = query("SELECT sql FROM sqlite_master WHERE type='trigger'").use { cursor ->
        buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
    }
    installChecks { sql -> check(sql in actual) { "Missing or modified university constraint" } }
}

// Room does not export CHECK constraints. AFTER sees the actual SQLite rowid even for an implicit ID.
// Like CHECK, WHEN NOT rejects false but permits an unknown result for nullable columns.
internal fun installChecks(execute: (String) -> Unit) {
    val rules = mapOf(
        "study_group" to "NEW.kind = 'GROUP' AND NEW.course > 0",
        "teacher" to "NEW.kind = 'TEACHER'",
        "academic_period" to "NEW.first_day <= NEW.last_day",
        "observed_academic_week" to "NEW.number > 0 AND NEW.parity IN ('EVEN', 'ODD')",
        "observed_academic_period" to "NEW.id = 1",
        "university_sync_state" to "NEW.id = 1"
    )
    for ((table, condition) in rules) {
        for (event in listOf("INSERT", "UPDATE")) {
            execute(
                "CREATE TRIGGER check_${table}_$event AFTER $event ON $table WHEN NOT ($condition) " +
                    "BEGIN SELECT RAISE(ABORT, 'CHECK failed: $table'); END"
            )
        }
    }
}
