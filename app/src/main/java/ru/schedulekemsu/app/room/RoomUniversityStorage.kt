package ru.schedulekemsu.app.room

import android.os.Looper
import java.io.File
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import ru.schedulekemsu.app.AcademicPeriod
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.CatalogEntry
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.Lesson
import ru.schedulekemsu.app.LessonAudience
import ru.schedulekemsu.app.ObservedAcademicWeek
import ru.schedulekemsu.app.ScheduleDay
import ru.schedulekemsu.app.ScheduleDirectoryEntry
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleSnapshot
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.UniversityDepartment
import ru.schedulekemsu.app.UniversityStorage
import ru.schedulekemsu.app.Week
import ru.schedulekemsu.app.WeekRange
import ru.schedulekemsu.app.currentPeriodTable
import ru.schedulekemsu.app.lessonAudience
import ru.schedulekemsu.app.matchesNameQuery
import ru.schedulekemsu.app.structuredAudience

/** Owns the supplied database. Like UniversityScheduleDb, this is a blocking IO contract. */
internal class RoomUniversityStorage(private val db: UniversityRoomDatabase) : UniversityStorage {
  private val directory = db.directory()
  private val calendar = db.calendar()
  private val schedules = db.schedules()
  private val spaces = Regex("\\s+")

  private fun nameKey(name: String) = name.trim().replace(spaces, " ").lowercase(Locale.ROOT)

  private fun <Value> transaction(action: () -> Value): Value = db.runInTransaction(
    Callable {
      action()
    }
  )

  override fun instituteName(groupId: Int, instituteId: Int?) =
    directory.instituteName(groupId, instituteId)

  override fun choices(catalog: Catalog, query: String, faculty: Int?): List<Choice> {
    require(catalog != Catalog.OWN)
    val kind = catalog.kind
    val rows = when {
      kind == null -> directory.institutes().map {
        Choice(it.id, requireNotNull(it.name), null)
      }

      catalog == Catalog.GROUPS && faculty != null ->
        directory.groupChoices(faculty).map { Choice(it.id, it.name, kind) }

      else -> directory.choices(kind.name).map { Choice(it.id, it.name, kind) }
    }
    return rows.filter { it.matchesNameQuery(query) }
  }

  override fun directory(kind: ScheduleKind): List<ScheduleDirectoryEntry> {
    require(kind == ScheduleKind.GROUP || kind == ScheduleKind.TEACHER)
    return directory.directory(kind.name).map {
      ScheduleDirectoryEntry(
        Choice(it.id, it.name, kind),
        it.faculty,
        it.program,
        it.studyForm,
        it.department,
        it.course
      )
    }
  }

  override fun saveCatalog(catalog: Catalog, faculty: Int?, entries: List<CatalogEntry>) {
    require(catalog != Catalog.OWN)
    if (entries.isEmpty()) {
      return
    }
    transaction {
      if (catalog == Catalog.FACULTIES) {
        directory.saveInstitutes(
          entries.map {
            InstituteEntity(it.choice.id, it.choice.name)
          }
        )
        return@transaction
      }
      directory.saveEntries(
        entries.map { entry ->
          val choice = entry.choice
          DirectoryEntryEntity(
            requireNotNull(choice.kind).name,
            choice.id,
            choice.name,
            nameKey(choice.name)
          )
        }
      )
      if (catalog == Catalog.GROUPS || catalog == Catalog.TEACHERS) {
        reveal(catalog, entries.map { it.choice.id })
      }
      val institutes = mutableSetOf<Int>()
      fun ensure(id: Int?) {
        if (id != null && institutes.add(id)) {
          directory.ensureInstitute(id)
        }
      }
      if (catalog == Catalog.GROUPS) {
        ensure(faculty)
      }
      for (entry in entries) {
        val id = entry.choice.id
        ensureOwner(requireNotNull(entry.choice.kind), id)
        if (catalog == Catalog.GROUPS) {
          val program = entry.programName?.takeIf(String::isNotBlank)?.let {
            saveProgram(entry.programId, it, faculty)
          }
          directory.patchGroup(id, faculty, program, entry.course, entry.studyForm)
        }
        if (catalog == Catalog.TEACHERS) {
          entry.department?.let {
            ensure(it.instituteId)
            directory.linkTeacher(id, saveDepartment(it))
          }
        }
      }
    }
  }

  private fun saveProgram(external: Int?, name: String, faculty: Int?): Long? {
    if (external == null && faculty == null) {
      return null
    }
    var local = external?.let { directory.programId(it) }
    if (local == null && faculty != null) {
      val matches = directory.matchingPrograms(faculty, name, external)
      if (matches.size > 1) {
        return null
      }
      local = matches.singleOrNull()
    }
    if (local == null) {
      return directory.createProgram(external, name, faculty)
    }
    directory.patchProgram(local, external, name, faculty)
    return local
  }

  private fun saveDepartment(row: UniversityDepartment): Long {
    val (external, name, faculty) = row
    val local = external?.let { directory.departmentId(it) }
      ?: directory.matchingDepartment((faculty ?: 0).toString(), name)
      ?: return directory.createDepartment(external, name, faculty)
    directory.patchDepartment(local, external, name, faculty)
    return local
  }

  // One refresh may span multiple committed faculty batches. Only the caller knows when it is complete.
  override fun directoryUpdatedAt(catalog: Catalog) = db.sync().directoryUpdatedAt(catalog.name)

  override fun markDirectoryUpdated(catalog: Catalog, completedAt: Long) =
    db.sync().markDirectory(DirectoryRefreshEntity(catalog.name, completedAt))

  // A schedule can still reference an owner removed from the search directory.
  private fun absence(catalog: Catalog, id: Int) = "absent:${requireNotNull(catalog.kind).name}:$id"

  private fun reveal(catalog: Catalog, ids: List<Int>) {
    ids.chunked(500).forEach { batch ->
      db.sync().forgetAbsences(batch.map { absence(catalog, it) })
    }
  }

  override fun completeDirectory(catalog: Catalog, ids: Set<Int>, completedAt: Long) {
    transaction {
      reveal(catalog, ids.toList())
      for (row in directory.choices(requireNotNull(catalog.kind).name)) {
        if (row.id !in ids) {
          db.sync().markDirectory(
            DirectoryRefreshEntity(absence(catalog, row.id), completedAt)
          )
        }
      }
      markDirectoryUpdated(catalog, completedAt)
    }
  }

  override fun observedWeeks() = calendar.observations().associate { row ->
    row.day to ObservedAcademicWeek(row.day, row.number, row.parity?.let(Week::valueOf))
  }

  override fun saveObservedWeek(week: ObservedAcademicWeek) =
    calendar.saveObservation(ObservedWeekEntity(week.day, week.number, week.parity?.name))

  override fun activePeriod() = calendar.activePeriod()?.let {
    AcademicPeriod(it.periodKey, it.firstDay, it.lastDay, it.observedDay)
  }

  override fun observePeriod(period: AcademicPeriod): AcademicPeriod = transaction {
    val previous = activePeriod()
    if (previous != null && period.observedDay < previous.observedDay) {
      return@transaction previous
    }
    val first = when {
      previous == null -> period.firstDay

      previous.key == period.key -> previous.firstDay

      else -> maxOf(
        period.firstDay,
        previous.observedDay + 1
      ).coerceAtMost(period.observedDay)
    }
    if (previous != null && previous.key != period.key) {
      calendar.closePeriod(previous.key, first - 1)
    }
    calendar.saveActivePeriod(
      ObservedPeriodEntity(1, period.key, period.observedDay, first, period.lastDay)
    )
    period.copy(firstDay = first)
  }

  // Called only for an accepted snapshot, inside the schedule batch's transaction.
  fun mergeCalendar(snapshot: ScheduleSnapshot) {
    require(!snapshot.personal)
    transaction {
      val key = snapshot.periodKey
      val previous = calendar.period(key)
      val first = snapshot.firstDay
      val last = snapshot.lastDay?.let { incoming ->
        val active = activePeriod()
        val end = if (active != null && active.key != key &&
          snapshot.referenceDay?.let { it < active.firstDay } == true
        ) {
          minOf(incoming, active.firstDay - 1)
        } else {
          incoming
        }
        val limit = previous?.lastDay
        val bounded = if (active?.key == key || limit == null) {
          end
        } else {
          minOf(end, limit)
        }
        bounded.takeIf { first == null || first <= it }
      }
      if (previous == null) {
        calendar.insertPeriod(AcademicPeriodEntity(key, snapshot.semesterId, first, last))
      } else if (first != null || last != null) {
        calendar.updatePeriod(
          previous.copy(
            firstDay = first ?: previous.firstDay,
            lastDay =
              last ?: previous.lastDay
          )
        )
      }
      for (number in (snapshot.semesterWeeks + snapshot.weekIds.keys).distinct()) {
        val external = snapshot.weekIds[number]
        if (calendar.addWeek(key, number, external) == -1L && external != null) {
          calendar.fillWeekId(key, number, external)
        }
      }
    }
  }

  private fun ensureOwner(kind: ScheduleKind, id: Int) {
    when (kind) {
      ScheduleKind.GROUP -> directory.ensureGroup(id)
      ScheduleKind.TEACHER -> directory.ensureTeacher(id)
      ScheduleKind.ROOM -> Unit
    }
  }

  override fun saveSchedules(tables: List<TimeTable>) {
    if (tables.isEmpty()) {
      return
    }
    val batch = tables.toList()
    require(batch.none { it.snapshot.personal })
    transaction {
      // Only a preceding accepted snapshot in this transaction can make the merge redundant.
      var lastCalendar: CalendarInput? = null
      for (table in batch) {
        checkInterrupted()
        lastCalendar = saveTable(table, lastCalendar)
      }
      checkInterrupted()
    }
  }

  private data class CalendarInput(
    val key: String,
    val semesterId: Int?,
    val first: Int?,
    val last: Int?,
    val referenceDay: Int?,
    val weeks: List<Int>,
    val weekIds: Map<Int, Int>
  )

  private fun saveTable(table: TimeTable, previous: CalendarInput?): CalendarInput? {
    val snapshot = table.snapshot
    val period = snapshot.periodKey
    val slice = snapshot.sourceWeekId?.toString().orEmpty()
    val received = requireNotNull(snapshot.receivedAt)
    val old = schedules.current(snapshot.kind.name, snapshot.id, period, slice)
    if (old != null && old.receivedAt > received) {
      return previous
    }

    val replaced = old?.let { schedules.referencedLessons(it.id) }.orEmpty()
    directory.saveEntry(
      DirectoryEntryEntity(
        snapshot.kind.name,
        snapshot.id,
        snapshot.name,
        nameKey(snapshot.name)
      )
    )
    ensureOwner(snapshot.kind, snapshot.id)
    val input =
      CalendarInput(
        period,
        snapshot.semesterId,
        snapshot.firstDay,
        snapshot.lastDay,
        snapshot.referenceDay,
        snapshot.semesterWeeks,
        snapshot.weekIds
      )
    if (input != previous) {
      mergeCalendar(snapshot)
    }
    if (old != null) {
      schedules.deleteSlice(old.id)
    }
    val id = schedules.createSchedule(
      snapshot.kind.name,
      snapshot.id,
      period,
      slice,
      snapshot.week?.name,
      snapshot.referenceDay,
      snapshot.referenceWeek,
      snapshot.sourceWeekId,
      received,
      snapshot.savedAt
    )
    schedules.insertDays(table.days.map { ScheduleDayEntity(id, it.number, it.name) })

    // Only cache resolutions within this snapshot. The next owner can change name uniqueness.
    val participants = mutableMapOf<Pair<ScheduleKind, String>, Int?>()
    fun resolve(kind: ScheduleKind, name: String?): Int? {
      if (snapshot.kind == kind) {
        return snapshot.id
      }
      if (name.isNullOrBlank()) {
        return null
      }
      val key = kind to nameKey(name)
      if (key !in participants) {
        participants[key] = schedules.participantIds(kind.name, key.second).singleOrNull()
      }
      return participants[key]
    }

    for (day in table.days) {
      checkInterrupted()
      val candidates = day.lessons.map { lesson ->
        val group = resolve(ScheduleKind.GROUP, lesson.groupName)
        val teacher = resolve(ScheduleKind.TEACHER, lesson.teacherName)
        LessonCandidate(
          lesson,
          group,
          teacher,
          lesson.mergeKey(period, day.number, group, teacher)
        )
      }
      val counts = candidates.mapNotNull { it.key }.groupingBy { it }.eachCount()
      schedules.insertEntries(
        candidates.mapIndexed {
            position,
            (lesson, group, teacher, candidate)
          ->
          checkInterrupted()
          val key = candidate?.takeIf { counts[it] == 1 }
          val (firstWeek, lastWeek) = lesson.weeks.storedBounds()
          val lessonId = key?.let(schedules::sharedLesson) ?: schedules.createLesson(
            key,
            lesson.number,
            lesson.time,
            lesson.week.name,
            lesson.subject,
            lesson.room,
            lesson.lessonType,
            firstWeek,
            lastWeek,
            group,
            teacher
          )
          ScheduleLessonEntity(
            id,
            day.number,
            position,
            lessonId,
            lesson.details,
            lesson.teacherName,
            lesson.groupName,
            lesson.periodType,
            lesson.audience.structuredAudience()?.let {
              Json.encodeToString<LessonAudience>(it)
            }
          )
        }
      )
    }
    replaced.chunked(400).forEach(schedules::removeOrphans)
    schedules.clearFailure(snapshot.kind.name, snapshot.id, period, slice)
    return input
  }

  override fun schedule(choice: Choice, weekday: Int?): TimeTable? {
    val kind = requireNotNull(choice.kind)
    return transaction {
      val history = schedules.history(kind.name, choice.id)
      if (history.isEmpty()) {
        return@transaction null
      }
      val name = schedules.ownerName(kind.name, choice.id)
      val periods = mutableMapOf<String, AcademicPeriodEntity>()
      val weeks = mutableMapOf<String, List<AcademicWeekEntity>>()
      history.map { row ->
        val period = periods.getOrPut(row.periodKey) {
          checkNotNull(calendar.period(row.periodKey))
        }
        val numbers = weeks.getOrPut(row.periodKey) { calendar.weeks(row.periodKey) }
        val snapshot = ScheduleSnapshot(
          choice.id,
          name,
          kind,
          row.parity?.let(
            Week::valueOf
          ),
          JsonObject(emptyMap()),
          row.savedAt,
          referenceDay = row.anchorDay,
          referenceWeek = row.anchorWeek,
          semesterWeeks = numbers.map { it.number },
          weekIds = numbers.mapNotNull { week ->
            week.eiosId?.let { week.number to it }
          }.toMap(),
          sourceWeekId = row.sourceWeekId,
          receivedAt = row.receivedAt,
          semesterId = period.semesterId,
          firstDay = period.firstDay,
          lastDay = period.lastDay,
          storedPeriodKey = row.periodKey
        )
        val days = schedules.dayRows(row.id, weekday).groupBy {
          it.weekday
        }.map { (number, rows) ->
          ScheduleDay(rows.first().dayName, rows.mapNotNull { it.toLesson(kind) }, number)
        }
        TimeTable(snapshot, days)
      }.currentPeriodTable()
    }
  }

  override fun cacheSizeBytes(): Long {
    check(Thread.currentThread() !== Looper.getMainLooper().thread)
    val path = db.openHelper.writableDatabase.path
    if (path == null || path == ":memory:") {
      return 0L
    }
    return listOf("", "-wal", "-shm", "-journal").sumOf { File(path + it).length() }
  }

  override fun clearCachedData() {
    transaction {
      val sql = db.openHelper.writableDatabase
      // Child first. clearAllTables would erase the last completed sync and its singleton.
      for (table in listOf(
        "schedule_lesson",
        "schedule_day",
        "schedule",
        "lesson",
        "subgroup",
        "study_group",
        "teacher",
        "entity",
        "department",
        "program",
        "institute",
        "academic_week",
        "academic_period",
        "observed_academic_week",
        "observed_academic_period",
        "university_schedule_failure",
        "university_sync_progress",
        "directory_refresh"
      )) {
        sql.execSQL("DELETE FROM $table")
      }
      sql.execSQL(
        "UPDATE university_sync_state SET run_key=NULL, period_key=NULL, started_at=NULL WHERE id=1"
      )
    }
    val sql = db.openHelper.writableDatabase
    if (!sql.inTransaction() && sql.path != ":memory:") {
      sql.execSQL("VACUUM")
      if (sql.isWriteAheadLoggingEnabled) {
        sql.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
      }
    }
  }

  override fun close() = db.close()
}

private data class LessonCandidate(
  val lesson: Lesson,
  val group: Int?,
  val teacher: Int?,
  val key: String?
)

// The blocking interface can be interrupted by a worker or runInterruptible. Throw before commit.
private fun checkInterrupted() {
  if (Thread.currentThread().isInterrupted) {
    throw CancellationException("Schedule write interrupted")
  }
}

private fun Lesson.mergeKey(period: String, weekday: Int, group: Int?, teacher: Int?): String? {
  val boundedWeeks = weeks as? WeekRange.Bounded
  if (
    period == "undated" || group == null || teacher == null || boundedWeeks == null ||
    room.isNullOrBlank() || lessonType.isNullOrBlank() || subject == "Занятие" ||
    audience is LessonAudience.Subgroups
  ) {
    return null
  }
  return listOf(
    period,
    weekday,
    number,
    time,
    week.name,
    subject,
    room,
    lessonType,
    boundedWeeks.first,
    boundedWeeks.last,
    group,
    teacher,
  ).joinToString("") { value -> "${value.toString().length}:$value" }
}

private fun StoredDayRow.toLesson(kind: ScheduleKind): Lesson? {
  val row = lesson ?: return null
  val resolved = audience?.let { Json.decodeFromString<LessonAudience>(it) }?.structuredAudience()
    ?: subgroupId?.takeIf {
      it > 0
    }?.let { LessonAudience.Subgroups(mapOf(it to subgroupName)) }
    ?: lessonAudience(kind, row.subject, groupName)
  return Lesson(
    number = row.number,
    time = row.time,
    week = Week.valueOf(row.parity),
    subject = row.subject,
    room = row.room,
    details = checkNotNull(details),
    weeks = WeekRange.fromStoredBounds(row.firstWeek, row.lastWeek),
    lessonType = row.lessonType,
    teacherName = teacherName,
    groupName = groupName,
    periodType = periodType,
    audience = resolved,
  )
}
