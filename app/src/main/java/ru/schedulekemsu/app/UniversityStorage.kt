package ru.schedulekemsu.app

import java.io.Closeable

internal const val UNIVERSITY_SCHEDULE_DB = "university-schedules.db"

/** Shared university data only. LocalData calls these blocking operations on Dispatchers.IO. */
internal interface UniversityStorage : Closeable {
  fun cacheSizeBytes(): Long

  fun clearCachedData()

  fun instituteName(groupId: Int, instituteId: Int?): String?

  fun saveCatalog(catalog: Catalog, faculty: Int?, entries: List<CatalogEntry>)

  fun choices(catalog: Catalog, query: String = "", faculty: Int? = null): List<Choice>

  fun directory(kind: ScheduleKind): List<ScheduleDirectoryEntry>

  fun directoryUpdatedAt(catalog: Catalog): Long?

  fun markDirectoryUpdated(catalog: Catalog, completedAt: Long)

  fun completeDirectory(catalog: Catalog, ids: Set<Int>, completedAt: Long) =
    markDirectoryUpdated(catalog, completedAt)

  fun activePeriod(): AcademicPeriod?

  fun observePeriod(period: AcademicPeriod): AcademicPeriod

  fun observedWeeks(): Map<Int, ObservedAcademicWeek>

  fun saveObservedWeek(week: ObservedAcademicWeek)

  /** Commit the complete batch atomically, retaining newer slices and historical periods. */
  fun saveSchedules(tables: List<TimeTable>)

  fun schedule(choice: Choice, weekday: Int? = null): TimeTable?
}
