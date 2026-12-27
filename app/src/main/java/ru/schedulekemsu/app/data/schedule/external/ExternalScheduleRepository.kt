package ru.schedulekemsu.app.data.schedule.external

import ru.schedulekemsu.app.CacheFreshness
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosTransientFailure
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.NetworkClock
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.SemesterDownload
import ru.schedulekemsu.app.SystemNetworkClock
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.schedule.load.ScheduleTableLoader
import ru.schedulekemsu.app.data.schedule.sync.SemesterSynchronizer
import ru.schedulekemsu.app.domain.calendar.ScheduleDateQuery

/** Opens and refreshes a selected table without retaining a visit or starting background work. */
internal class ExternalScheduleRepository(
  private val requestGate: ScheduleRequestGate,
  private val cacheStore: ScheduleCacheStore,
  private val policy: NetworkPolicy = NetworkPolicy(),
  private val clock: NetworkClock = SystemNetworkClock,
  private val tableLoader: ScheduleTableLoader,
  private val semesterSynchronizer: SemesterSynchronizer,
) {
  private val freshness = CacheFreshness(policy)

  val supportsPerWeekDownload: Boolean
    get() = requestGate.supportsPerWeekDownload

  /** Read only shared storage. A personal hit stays in the store and suppresses this read. */
  suspend fun readCachedForOpen(choice: Choice, stillCurrent: () -> Boolean): TimeTable? =
    cacheStore.loadOpenedFromStorage(choice, stillCurrent)

  fun shouldRefreshRelatedSchedule(table: TimeTable, force: Boolean = false): Boolean =
    freshness.shouldRefresh(
      force = force,
      hasRequiredData = table.snapshot.receivedAt != null,
      lastSuccess = table.snapshot.receivedAt,
      now = clock.epochMillis(),
      ttl = policy.relatedScheduleSyncInterval,
    )

  fun needsNetworkLoadForDay(
    table: TimeTable?,
    day: Int,
    calendar: LocalAcademicCalendar,
  ): Boolean = !ScheduleDateQuery.isDayCovered(table, day, calendar)

  suspend fun loadDayIfUncovered(
    choice: Choice,
    cached: TimeTable?,
    knownPersonal: Boolean,
    day: Int,
    calendar: LocalAcademicCalendar,
  ): TimeTable {
    if (cached != null && !needsNetworkLoadForDay(cached, day, calendar)) {
      return cached
    }
    return loadRequestedSchedule(
      choice = choice,
      knownPersonal = knownPersonal,
      selectedDay = day,
    )
  }

  // Missing days belong to the DAY slot. A silent TTL refresh has no manual
  // indicator, so starting it too would let the screen request the same day.
  fun shouldRefreshOnOpen(table: TimeTable, day: Int, calendar: LocalAcademicCalendar): Boolean =
    !table.snapshot.personal &&
      ScheduleDateQuery.isDayCovered(table, day, calendar) &&
      shouldRefreshRelatedSchedule(table)

  suspend fun loadRequestedSchedule(
    choice: Choice,
    knownPersonal: Boolean,
    selectedDay: Int? = null,
  ): TimeTable = requestGate.withBatch {
    tableLoader.load(
      choice = choice,
      knownPersonal = knownPersonal,
      selectedDay = selectedDay,
    )
  }

  /**
   * A manual, missing-day or silent request shares one fetch path. Return the fetched version
   * only after guarded persistence. A revoked refresh must not publish into a later cache epoch.
   */
  suspend fun refreshSelectedSchedule(
    choice: Choice,
    knownPersonal: Boolean,
    selectedDay: Int,
    stillCurrent: () -> Boolean,
    canWrite: () -> Boolean,
  ): TimeTable? {
    val start = cacheStore.capture()
    fun allowed() = stillCurrent() && cacheStore.isScheduleCurrent(start)
    if (!allowed()) {
      return null
    }
    val loaded = loadRequestedSchedule(choice, knownPersonal, selectedDay)
    if (!allowed()) {
      return null
    }
    val saved = cacheStore.persistSchedules(listOf(loaded), ::allowed, canWrite)
    if (!allowed()) {
      return null
    }
    if (saved.isEmpty()) {
      throw EiosTransientFailure()
    }
    return loaded
  }

  /** Leave successful batch persistence to the visit owner, outside its network timeout. */
  suspend fun loadOpenedSemester(
    choice: Choice,
    cached: TimeTable?,
    preferredDay: Int,
    stillCurrent: () -> Boolean,
  ): SemesterDownload = semesterSynchronizer.loadMissingSemester(
    choice = choice,
    cached = cached,
    preferredDay = preferredDay,
    stillCurrent = stillCurrent,
    onPartialFailure = { tables, allowed -> cacheStore.persistSchedules(tables, allowed) },
  )
}
