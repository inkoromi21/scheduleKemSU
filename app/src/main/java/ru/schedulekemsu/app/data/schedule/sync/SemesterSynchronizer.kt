package ru.schedulekemsu.app.data.schedule.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosConnectionSecurityFailure
import ru.schedulekemsu.app.EiosError
import ru.schedulekemsu.app.EiosHttpFailure
import ru.schedulekemsu.app.EiosRefreshFailure
import ru.schedulekemsu.app.EiosSessionUnavailable
import ru.schedulekemsu.app.EiosTransientFailure
import ru.schedulekemsu.app.NetworkClock
import ru.schedulekemsu.app.ScheduleCalendarData
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.SemesterDownload
import ru.schedulekemsu.app.SystemNetworkClock
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.data.calendar.AcademicCalendarRepository
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.schedule.load.ScheduleTableLoader
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.mondayOf

/** Runs in the caller's job and network priority. The caller owns persistence and UI progress. */
internal class SemesterSynchronizer(
  private val requestGate: ScheduleRequestGate,
  private val cacheStore: ScheduleCacheStore,
  private val calendarRepository: AcademicCalendarRepository,
  private val tableLoader: ScheduleTableLoader,
  private val clock: NetworkClock = SystemNetworkClock,
) {
  /**
   * Reports the first success once. A missing group week leaves a gap for the next run.
   * On a later resource failure the owner may save earlier weeks before the error propagates.
   * Cancellation, expiry and account changes never trigger a recovery write.
   */
  suspend fun loadMissingSemester(
    choice: Choice,
    cached: TimeTable?,
    preferredDay: Int? = null,
    stillCurrent: () -> Boolean = { true },
    onPartialFailure: suspend (List<TimeTable>, () -> Boolean) -> Unit = { _, _ -> },
    onFirstTable: suspend (TimeTable) -> Unit = {},
  ): SemesterDownload {
    val start = cacheStore.capture()
    val account = start.account ?: throw EiosSessionUnavailable()
    fun ownsRequest() = cacheStore.isCalendarCurrent(start) && stillCurrent()
    if (!requestGate.supportsPerWeekDownload || !ownsRequest()) {
      return SemesterDownload(emptyList(), false)
    }
    return requestGate.withBatch {
      currentCoroutineContext().ensureActive()
      if (!ownsRequest()) {
        return@withBatch SemesterDownload(emptyList(), false)
      }
      val calendar = calendarRepository.universityCalendar()
      val existing = cached?.takeIf { it.choice.key == choice.key }
      val plan = missingWeekIds(choice, calendar, existing, preferredDay)
      fun canLoad() = ownsRequest() && calendar.day == kemerovoDay(clock.epochMillis())
      val tables = loadPlan(plan, ::canLoad, onFirstTable, onPartialFailure) { weekId ->
        tableLoader.load(
          account = account,
          choice = choice,
          knownPersonal = existing?.snapshot?.personal == true,
          calendar = calendar,
          semesterWeekId = weekId,
        )
      }
      currentCoroutineContext().ensureActive()
      if (!ownsRequest()) {
        return@withBatch SemesterDownload(emptyList(), false)
      }
      SemesterDownload(tables, canLoad() && tables.size == plan.size)
    }
  }

  private suspend fun loadPlan(
    weekIds: List<Int?>,
    canLoad: () -> Boolean,
    onFirstTable: suspend (TimeTable) -> Unit,
    onPartialFailure: suspend (List<TimeTable>, () -> Boolean) -> Unit,
    loadTable: suspend (Int?) -> TimeTable,
  ): List<TimeTable> {
    val tables = mutableListOf<TimeTable>()
    for (weekId in weekIds) {
      currentCoroutineContext().ensureActive()
      if (!canLoad()) {
        break
      }
      val table = try {
        loadTable(weekId)
      } catch (error: EiosError) {
        if (weekId != null && error is EiosHttpFailure && error.status == HTTP_NOT_FOUND) {
          continue
        }
        currentCoroutineContext().ensureActive()
        if (tables.isNotEmpty() && canLoad() && canSaveProgress(error)) {
          saveBeforeFailure(error, tables, canLoad, onPartialFailure)
        }
        throw error
      }
      currentCoroutineContext().ensureActive()
      if (!canLoad()) {
        break
      }
      if (tables.isEmpty()) {
        onFirstTable(table)
      }
      tables += table
    }
    return tables
  }

  private suspend fun saveBeforeFailure(
    error: EiosError,
    tables: List<TimeTable>,
    ownsRequest: () -> Boolean,
    persist: suspend (List<TimeTable>, () -> Boolean) -> Unit,
  ) {
    try {
      persist(tables.toList(), ownsRequest)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (saveError: Exception) {
      error.addSuppressed(saveError)
    }
  }

  private fun canSaveProgress(error: EiosError): Boolean = when (error) {
    is EiosRefreshFailure, is EiosConnectionSecurityFailure -> false
    is EiosTransientFailure -> true
    is EiosSessionUnavailable -> false
    else -> error.http?.status != HTTP_UNAUTHORIZED && error.http?.status != HTTP_FORBIDDEN
  }

  private fun matchingPeriod(choice: Choice, cached: TimeTable?, periodKey: String): TimeTable? {
    if (cached == null || cached.snapshot.periodKey == periodKey) {
      return cached
    }
    return cached.previousPeriods.firstOrNull { table ->
      table.choice.key == choice.key && table.snapshot.periodKey == periodKey
    }
  }

  /**
   * A non-group table uses one request without a week ID. An empty plan means full coverage.
   * For groups, order by week number and compare coverage using server week IDs.
   */
  private fun missingWeekIds(
    choice: Choice,
    calendar: ScheduleCalendarData,
    cached: TimeTable?,
    preferredDay: Int?,
  ): List<Int?> {
    val matching = matchingPeriod(choice, cached, calendar.periodKey)
    if (choice.kind != ScheduleKind.GROUP) {
      return if (matching == null) {
        listOf(null)
      } else {
        emptyList()
      }
    }
    val preferred = preferredDay?.let { day ->
      calendar.week?.plus((mondayOf(day) - mondayOf(calendar.day)) / DAYS_IN_WEEK)
    }
    val order = listOfNotNull(preferred, calendar.week) + calendar.weekIds.keys.sorted()
    return order.distinct().mapNotNull { number ->
      val weekId = calendar.weekIds[number] ?: return@mapNotNull null
      weekId.takeUnless {
        matching?.snapshot?.sourceWeekId == weekId ||
          matching?.weekTables?.get(number)?.snapshot?.sourceWeekId == weekId
      }
    }
  }

  private companion object {
    const val DAYS_IN_WEEK = 7
    const val HTTP_UNAUTHORIZED = 401
    const val HTTP_FORBIDDEN = 403
    const val HTTP_NOT_FOUND = 404
  }
}
