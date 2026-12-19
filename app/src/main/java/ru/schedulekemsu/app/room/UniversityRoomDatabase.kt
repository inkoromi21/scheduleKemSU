package ru.schedulekemsu.app.room

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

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
        // Only isolated instances until the migration is verified. The caller owns and closes each instance.
        fun inMemory(context: Context): UniversityRoomDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, UniversityRoomDatabase::class.java)
                .addCallback(object : Callback() {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        installChecks(db::execSQL)
                        db.execSQL("INSERT INTO university_sync_state(id) VALUES (1)")
                    }
                })
                .build()
    }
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
