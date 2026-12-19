package ru.schedulekemsu.app.room

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert

@Dao
internal interface DirectoryDao {
    @Upsert suspend fun saveInstitute(row: InstituteEntity)
    @Upsert suspend fun saveEntry(row: DirectoryEntryEntity)
    @Upsert suspend fun saveGroup(row: StudyGroupEntity)
    @Upsert suspend fun saveTeacher(row: TeacherEntity)
    @Insert suspend fun insertProgram(row: ProgramEntity)
    @Insert suspend fun insertDepartment(row: DepartmentEntity)
    @Insert suspend fun insertSubgroup(row: SubgroupEntity)

    @Query("SELECT * FROM institute WHERE id = :id")
    suspend fun institute(id: Int): InstituteEntity?

    @Query("SELECT * FROM entity WHERE kind = :kind ORDER BY name_key, id")
    suspend fun entries(kind: String): List<DirectoryEntryEntity>

    @Query("""
        SELECT e.* FROM entity e JOIN study_group g ON g.kind = e.kind AND g.id = e.id
        WHERE g.institute_id = :instituteId ORDER BY e.name_key, e.id
    """)
    suspend fun groups(instituteId: Int): List<DirectoryEntryEntity>
}

@Dao
internal interface CalendarDao {
    @Upsert suspend fun saveObservation(row: ObservedWeekEntity)
    @Upsert suspend fun saveActivePeriod(row: ObservedPeriodEntity)
    @Insert suspend fun insertPeriod(row: AcademicPeriodEntity)
    @Insert suspend fun insertWeeks(rows: List<AcademicWeekEntity>)

    @Query("SELECT * FROM observed_academic_period WHERE id = 1")
    suspend fun activePeriod(): ObservedPeriodEntity?

    @Query("SELECT * FROM observed_academic_week ORDER BY day")
    suspend fun observations(): List<ObservedWeekEntity>

    @Query("SELECT * FROM academic_period WHERE `key` = :key")
    suspend fun period(key: String): AcademicPeriodEntity?

    @Query("SELECT * FROM academic_week WHERE period_key = :periodKey ORDER BY number")
    suspend fun weeks(periodKey: String): List<AcademicWeekEntity>
}

@Dao
internal interface SyncDao {
    @Upsert suspend fun markDirectory(row: DirectoryRefreshEntity)
    @Upsert suspend fun saveProgress(row: SyncProgressEntity)
    @Upsert suspend fun saveFailure(row: ScheduleFailureEntity)
    @Update suspend fun updateState(row: SyncStateEntity): Int

    @Query("SELECT completed_at FROM directory_refresh WHERE catalog = :catalog")
    suspend fun directoryUpdatedAt(catalog: String): Long?

    @Query("SELECT * FROM university_sync_state WHERE id = 1")
    suspend fun state(): SyncStateEntity

    @Query("SELECT * FROM university_sync_progress WHERE period_key = :periodKey ORDER BY task")
    suspend fun progress(periodKey: String): List<SyncProgressEntity>

    @Query("SELECT * FROM university_schedule_failure WHERE period_key = :periodKey ORDER BY kind, owner_id, slice")
    suspend fun failures(periodKey: String): List<ScheduleFailureEntity>
}

@Dao
internal abstract class ScheduleDao {
    @Query("SELECT * FROM schedule WHERE kind = :kind AND owner_id = :ownerId ORDER BY received_at DESC, id DESC")
    abstract suspend fun history(kind: String, ownerId: Int): List<ScheduleEntity>

    @Query("SELECT * FROM schedule_day WHERE schedule_id = :scheduleId ORDER BY weekday")
    abstract suspend fun days(scheduleId: Long): List<ScheduleDayEntity>

    @Query("SELECT * FROM schedule_lesson WHERE schedule_id = :scheduleId ORDER BY weekday, position")
    abstract suspend fun entries(scheduleId: Long): List<ScheduleLessonEntity>

    @Query("SELECT * FROM lesson WHERE id = :id")
    abstract suspend fun lesson(id: Long): LessonEntity?

    @Query("""
        SELECT * FROM schedule WHERE kind = :kind AND owner_id = :ownerId
        AND period_key = :periodKey AND slice = :slice
    """)
    protected abstract suspend fun current(kind: String, ownerId: Int, periodKey: String, slice: String): ScheduleEntity?

    @Query("DELETE FROM schedule WHERE id = :id")
    protected abstract suspend fun deleteSlice(id: Long)

    @Insert protected abstract suspend fun insertSchedule(row: ScheduleEntity)
    @Insert protected abstract suspend fun insertDays(rows: List<ScheduleDayEntity>)
    @Insert protected abstract suspend fun insertLessons(rows: List<LessonEntity>)
    @Insert protected abstract suspend fun insertEntries(rows: List<ScheduleLessonEntity>)

    // IDs and links are resolved by the caller. Shared lessons already present must not be reinserted.
    @Transaction
    open suspend fun saveSlice(
        row: ScheduleEntity,
        days: List<ScheduleDayEntity>,
        newLessons: List<LessonEntity>,
        entries: List<ScheduleLessonEntity>
    ): Boolean {
        val old = current(row.kind, row.ownerId, row.periodKey, row.slice)
        if (old != null && old.receivedAt > row.receivedAt) return false
        require(days.all { it.scheduleId == row.id } && entries.all { it.scheduleId == row.id })
        if (old != null) deleteSlice(old.id)
        insertSchedule(row)
        insertDays(days)
        insertLessons(newLessons)
        insertEntries(entries)
        return true
    }
}
