package ru.schedulekemsu.app.room

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert

internal data class DirectoryRow(
  val id: Int,
  val name: String,
  val faculty: String?,
  val program: String?,
  val studyForm: String?,
  val department: String?,
  val course: Int?
)

@Dao
internal interface DirectoryDao {
  @Query(
    """
        SELECT COALESCE(
            (SELECT NULLIF(TRIM(name), '') FROM institute WHERE id = :instituteId),
            (SELECT NULLIF(TRIM(i.name), '') FROM study_group g
             JOIN institute i ON i.id = g.institute_id WHERE g.id = :groupId))
    """
  )
  fun instituteName(groupId: Int, instituteId: Int?): String?

  @Query("SELECT * FROM institute WHERE name IS NOT NULL ORDER BY name")
  fun institutes(): List<InstituteEntity>

  @Query("SELECT * FROM entity WHERE kind = :kind ORDER BY name_key")
  fun choices(kind: String): List<DirectoryEntryEntity>

  @Query(
    """
        SELECT e.* FROM entity e JOIN study_group g ON g.id = e.id
        WHERE e.kind = 'GROUP' AND g.institute_id = :faculty ORDER BY e.name_key
    """
  )
  fun groupChoices(faculty: Int): List<DirectoryEntryEntity>

  @Query(
    """
        SELECT e.id, e.name, i.name AS faculty, p.name AS program, g.study_form AS studyForm,
               d.name AS department, g.course
        FROM entity e
        LEFT JOIN study_group g ON e.kind = 'GROUP' AND g.id = e.id
        LEFT JOIN teacher t ON e.kind = 'TEACHER' AND t.id = e.id
        LEFT JOIN department d ON d.local_id = t.department_id
        LEFT JOIN institute i ON i.id = COALESCE(g.institute_id, d.institute_id)
        LEFT JOIN program p ON p.local_id = g.program_id
        WHERE e.kind = :kind AND NOT EXISTS (
            SELECT 1 FROM directory_refresh WHERE catalog = 'absent:' || e.kind || ':' || e.id
        ) ORDER BY e.name_key, e.id
    """
  )
  fun directory(kind: String): List<DirectoryRow>

  @Upsert
  fun saveEntries(rows: List<DirectoryEntryEntity>)

  @Upsert
  fun saveInstitutes(rows: List<InstituteEntity>)

  @Query("INSERT OR IGNORE INTO institute(id) VALUES(:id)")
  fun ensureInstitute(id: Int)

  @Query("INSERT OR IGNORE INTO study_group(id) VALUES(:id)")
  fun ensureGroup(id: Int)

  @Query("INSERT OR IGNORE INTO teacher(id) VALUES(:id)")
  fun ensureTeacher(id: Int)

  @Query(
    """
        UPDATE study_group SET institute_id=COALESCE(:faculty,institute_id), program_id=COALESCE(:program,program_id),
            course=COALESCE(:course,course), study_form=COALESCE(:form,study_form) WHERE id=:id
    """
  )
  fun patchGroup(id: Int, faculty: Int?, program: Long?, course: Int?, form: String?)

  @Query("UPDATE teacher SET department_id=:department WHERE id=:id")
  fun linkTeacher(id: Int, department: Long)

  @Query("SELECT local_id FROM program WHERE eios_id=:external")
  fun programId(external: Int): Long?

  @Query(
    """SELECT local_id FROM program WHERE institute_id=:faculty AND name=:name
        AND (:external IS NULL OR eios_id IS NULL) LIMIT 2"""
  )
  fun matchingPrograms(faculty: Int, name: String, external: Int?): List<Long>

  @Query("INSERT INTO program(eios_id,name,institute_id) VALUES(:external,:name,:faculty)")
  fun createProgram(external: Int?, name: String, faculty: Int?): Long

  @Query(
    """UPDATE program SET name=:name, eios_id=COALESCE(:external,eios_id),
        institute_id=COALESCE(:faculty,institute_id) WHERE local_id=:id"""
  )
  fun patchProgram(id: Long, external: Int?, name: String, faculty: Int?)

  @Query("SELECT local_id FROM department WHERE eios_id=:external")
  fun departmentId(external: Int): Long?

  // v7 rawQuery binds this expression's argument as TEXT, including the zero sentinel.
  @Query(
    """SELECT local_id FROM department WHERE COALESCE(institute_id,0)=:faculty
        AND name=:name AND eios_id IS NULL LIMIT 1"""
  )
  fun matchingDepartment(faculty: String, name: String): Long?

  @Query("INSERT INTO department(eios_id,name,institute_id) VALUES(:external,:name,:faculty)")
  fun createDepartment(external: Int?, name: String, faculty: Int?): Long

  @Query(
    """UPDATE department SET name=:name, eios_id=COALESCE(:external,eios_id),
        institute_id=COALESCE(:faculty,institute_id) WHERE local_id=:id"""
  )
  fun patchDepartment(id: Long, external: Int?, name: String, faculty: Int?)

  @Upsert
  suspend fun saveInstitute(row: InstituteEntity)

  @Upsert
  fun saveEntry(row: DirectoryEntryEntity)

  @Upsert
  suspend fun saveGroup(row: StudyGroupEntity)

  @Upsert
  suspend fun saveTeacher(row: TeacherEntity)

  @Insert
  suspend fun insertProgram(row: ProgramEntity)

  @Insert
  suspend fun insertDepartment(row: DepartmentEntity)

  @Insert
  suspend fun insertSubgroup(row: SubgroupEntity)

  @Query("SELECT * FROM institute WHERE id = :id")
  suspend fun institute(id: Int): InstituteEntity?

  @Query("SELECT * FROM entity WHERE kind = :kind ORDER BY name_key, id")
  suspend fun entries(kind: String): List<DirectoryEntryEntity>

  @Query(
    """
        SELECT e.* FROM entity e JOIN study_group g ON g.kind = e.kind AND g.id = e.id
        WHERE g.institute_id = :instituteId ORDER BY e.name_key, e.id
    """
  )
  suspend fun groups(instituteId: Int): List<DirectoryEntryEntity>
}

@Dao
internal interface CalendarDao {
  @Query(
    """UPDATE academic_period SET last_day=:end WHERE `key`=:key
        AND (last_day IS NULL OR last_day>:end) AND (first_day IS NULL OR first_day<=:end)"""
  )
  fun closePeriod(key: String, end: Int)

  @Update
  fun updatePeriod(row: AcademicPeriodEntity)

  @Query(
    "INSERT OR IGNORE INTO academic_week(period_key,number,eios_id) VALUES(:key,:number,:external)"
  )
  fun addWeek(key: String, number: Int, external: Int?): Long

  @Query(
    """UPDATE academic_week SET eios_id=:external
        WHERE period_key=:key AND number=:number AND eios_id IS NULL"""
  )
  fun fillWeekId(key: String, number: Int, external: Int)

  @Upsert
  fun saveObservation(row: ObservedWeekEntity)

  @Upsert
  fun saveActivePeriod(row: ObservedPeriodEntity)

  @Insert
  fun insertPeriod(row: AcademicPeriodEntity)

  @Insert
  suspend fun insertWeeks(rows: List<AcademicWeekEntity>)

  @Query("SELECT * FROM observed_academic_period WHERE id = 1")
  fun activePeriod(): ObservedPeriodEntity?

  @Query("SELECT * FROM observed_academic_week ORDER BY day")
  fun observations(): List<ObservedWeekEntity>

  @Query("SELECT * FROM academic_period WHERE `key` = :key")
  fun period(key: String): AcademicPeriodEntity?

  @Query("SELECT * FROM academic_week WHERE period_key = :periodKey ORDER BY number")
  fun weeks(periodKey: String): List<AcademicWeekEntity>
}

@Dao
internal interface SyncDao {
  @Query("DELETE FROM directory_refresh WHERE catalog IN (:keys)")
  fun forgetAbsences(keys: List<String>)

  @Upsert
  fun markDirectory(row: DirectoryRefreshEntity)

  @Upsert
  suspend fun saveProgress(row: SyncProgressEntity)

  @Upsert
  suspend fun saveFailure(row: ScheduleFailureEntity)

  @Update
  suspend fun updateState(row: SyncStateEntity): Int

  @Query("SELECT completed_at FROM directory_refresh WHERE catalog = :catalog")
  fun directoryUpdatedAt(catalog: String): Long?

  @Query("SELECT * FROM university_sync_state WHERE id = 1")
  suspend fun state(): SyncStateEntity

  @Query("SELECT * FROM university_sync_progress WHERE period_key = :periodKey ORDER BY task")
  suspend fun progress(periodKey: String): List<SyncProgressEntity>

  @Query(
    "SELECT * FROM university_schedule_failure WHERE period_key = :periodKey ORDER BY kind, owner_id, slice"
  )
  suspend fun failures(periodKey: String): List<ScheduleFailureEntity>
}

internal data class StoredDayRow(
  val weekday: Int,
  val dayName: String,
  @Embedded val lesson: LessonEntity?,
  val details: String?,
  val teacherName: String?,
  val groupName: String?,
  val periodType: String?,
  val audience: String?,
  val subgroupId: Int?,
  val subgroupName: String?
)

@Dao
internal abstract class ScheduleDao {
  @Query("SELECT name FROM entity WHERE kind=:kind AND id=:owner")
  abstract fun ownerName(kind: String, owner: Int): String

  @Query("SELECT id FROM entity WHERE kind=:kind AND name_key=:key LIMIT 2")
  abstract fun participantIds(kind: String, key: String): List<Int>

  @Query(
    """
        SELECT d.weekday, d.name AS dayName, l.*, s.details, s.teacher_name AS teacherName,
               s.group_name AS groupName, s.period_type AS periodType, s.audience,
               g.eios_id AS subgroupId, g.name AS subgroupName
        FROM schedule_day d LEFT JOIN schedule_lesson s
          ON s.schedule_id=d.schedule_id AND s.weekday=d.weekday
        LEFT JOIN lesson l ON l.id=s.lesson_id
        LEFT JOIN subgroup g ON g.group_id=l.group_id AND g.local_id=l.subgroup_id
        WHERE d.schedule_id=:id AND (:weekday IS NULL OR d.weekday=:weekday)
        ORDER BY d.weekday, s.position
    """
  )
  abstract fun dayRows(id: Long, weekday: Int?): List<StoredDayRow>

  @Query(
    """
        INSERT INTO schedule(kind,owner_id,period_key,slice,parity,anchor_day,anchor_week,source_week_id,received_at,saved_at)
        VALUES(:kind,:owner,:period,:slice,:parity,:day,:week,:source,:received,:saved)
    """
  )
  abstract fun createSchedule(
    kind: String,
    owner: Int,
    period: String,
    slice: String,
    parity: String?,
    day: Int?,
    week: Int?,
    source: Int?,
    received: Long,
    saved: String
  ): Long

  @Query("SELECT id FROM lesson WHERE merge_key=:key")
  abstract fun sharedLesson(key: String): Long?

  @Query(
    """
        INSERT INTO lesson(merge_key,number,time,parity,subject,room,lesson_type,first_week,last_week,group_id,teacher_id)
        VALUES(:key,:number,:time,:parity,:subject,:room,:type,:first,:last,:groupId,:teacherId)
    """
  )
  abstract fun createLesson(
    key: String?,
    number: Int,
    time: String,
    parity: String,
    subject: String,
    room: String?,
    type: String?,
    first: Int?,
    last: Int?,
    groupId: Int?,
    teacherId: Int?
  ): Long

  @Query("SELECT DISTINCT lesson_id FROM schedule_lesson WHERE schedule_id=:id")
  abstract fun referencedLessons(id: Long): List<Long>

  @Query(
    """DELETE FROM lesson WHERE id IN (:ids)
        AND NOT EXISTS (SELECT 1 FROM schedule_lesson WHERE lesson_id=lesson.id)"""
  )
  abstract fun removeOrphans(ids: List<Long>)

  @Query(
    """DELETE FROM university_schedule_failure WHERE kind=:kind AND owner_id=:owner
        AND period_key=:period AND slice=:slice"""
  )
  abstract fun clearFailure(kind: String, owner: Int, period: String, slice: String)

  @Query(
    "SELECT * FROM schedule WHERE kind = :kind AND owner_id = :ownerId ORDER BY received_at DESC, id DESC"
  )
  abstract fun history(kind: String, ownerId: Int): List<ScheduleEntity>

  @Query("SELECT * FROM schedule_day WHERE schedule_id = :scheduleId ORDER BY weekday")
  abstract suspend fun days(scheduleId: Long): List<ScheduleDayEntity>

  @Query(
    "SELECT * FROM schedule_lesson WHERE schedule_id = :scheduleId ORDER BY weekday, position"
  )
  abstract suspend fun entries(scheduleId: Long): List<ScheduleLessonEntity>

  @Query("SELECT * FROM lesson WHERE id = :id")
  abstract suspend fun lesson(id: Long): LessonEntity?

  @Query(
    """
        SELECT * FROM schedule WHERE kind = :kind AND owner_id = :ownerId
        AND period_key = :periodKey AND slice = :slice
    """
  )
  abstract fun current(
    kind: String,
    ownerId: Int,
    periodKey: String,
    slice: String
  ): ScheduleEntity?

  @Query("DELETE FROM schedule WHERE id = :id")
  abstract fun deleteSlice(id: Long)

  @Insert
  protected abstract suspend fun insertSchedule(row: ScheduleEntity)

  @Insert
  abstract fun insertDays(rows: List<ScheduleDayEntity>)

  @Insert
  protected abstract suspend fun insertLessons(rows: List<LessonEntity>)

  @Insert
  abstract fun insertEntries(rows: List<ScheduleLessonEntity>)

  // IDs and links are resolved by the caller. Shared lessons already present must not be reinserted.
  @Transaction
  open suspend fun saveSlice(
    row: ScheduleEntity,
    days: List<ScheduleDayEntity>,
    newLessons: List<LessonEntity>,
    entries: List<ScheduleLessonEntity>
  ): Boolean {
    val old = current(row.kind, row.ownerId, row.periodKey, row.slice)
    if (old != null && old.receivedAt > row.receivedAt) {
      return false
    }
    require(days.all { it.scheduleId == row.id } && entries.all { it.scheduleId == row.id })
    if (old != null) {
      deleteSlice(old.id)
    }
    insertSchedule(row)
    insertDays(days)
    insertLessons(newLessons)
    insertEntries(entries)
    return true
  }
}
