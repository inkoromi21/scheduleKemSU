package ru.schedulekemsu.app.data.calendar

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import ru.schedulekemsu.app.EiosConnectionSecurityFailure
import ru.schedulekemsu.app.EiosError
import ru.schedulekemsu.app.EiosRefreshFailure
import ru.schedulekemsu.app.EiosSessionUnavailable
import ru.schedulekemsu.app.EiosTransientFailure
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.NetworkClock
import ru.schedulekemsu.app.ObservedAcademicWeek
import ru.schedulekemsu.app.ScheduleCalendarData
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.SystemNetworkClock
import ru.schedulekemsu.app.Week
import ru.schedulekemsu.app.academicPeriod
import ru.schedulekemsu.app.confirmedWeekForPanel
import ru.schedulekemsu.app.data.network.EiosAuthorizedClient
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.domain.calendar.academicWeekForDay
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.number
import ru.schedulekemsu.app.objects
import ru.schedulekemsu.app.optionalObject
import ru.schedulekemsu.app.parseCurrentDayInfo
import ru.schedulekemsu.app.strictOptionalText

/**
 * Resolves the university calendar using the shared request gate and Kemerovo clock.
 * The store alone serializes writes and rejects observations from invalidated loads.
 * Session, refresh, security and cancellation failures propagate even in fallback mode.
 */
internal class AcademicCalendarRepository(
  private val authorizedClient: EiosAuthorizedClient,
  private val requestGate: ScheduleRequestGate,
  private val cacheStore: ScheduleCacheStore,
  private val clock: NetworkClock = SystemNetworkClock,
) {
  suspend fun readLocalAcademicCalendar(): LocalAcademicCalendar =
    cacheStore.readLocalAcademicCalendar()

  fun invalidateSemesterCalendar() = cacheStore.invalidateSemesterCalendar()

  /** Requires a confirmed week even for a graph without local storage. */
  suspend fun universityCalendar(): ScheduleCalendarData {
    val calendar = readCalendar(needsWeeks = true, allowDayFallback = false, reuseSemester = true)
    if (calendar.currentWeekId == null) {
      throw EiosError("ЭИОС не подтвердила текущую учебную неделю.")
    }
    return calendar
  }

  /** A non-group request without storage may proceed with just the day observation. */
  suspend fun readCalendar(
    supplied: ScheduleCalendarData?,
    kind: ScheduleKind,
    allowWeekFallback: Boolean,
  ): ScheduleCalendarData {
    val calendar = supplied ?: readCalendar(
      needsWeeks = kind == ScheduleKind.GROUP || cacheStore.hasLocalStorage,
      allowDayFallback = allowWeekFallback || kind != ScheduleKind.GROUP,
      reuseSemester = cacheStore.hasLocalStorage,
    )
    if (cacheStore.hasLocalStorage && calendar.currentWeekId == null) {
      throw EiosError("ЭИОС не подтвердила текущий учебный период.")
    }
    return calendar
  }

  private suspend fun readCalendar(
    needsWeeks: Boolean,
    allowDayFallback: Boolean,
    reuseSemester: Boolean,
  ): ScheduleCalendarData {
    val start = cacheStore.capture()
    val referenceDay = kemerovoDay(clock.epochMillis())
    val cachedSemester = cacheStore.semesterCalendar?.takeIf { cached ->
      cached.day == referenceDay && cached.currentWeekId != null
    }
    if (reuseSemester && cachedSemester != null) {
      return cachedSemester
    }
    val (weekNumber, parity) = resolveDayObservation(start, referenceDay, allowDayFallback)
    val cached = cacheStore.semesterCalendar?.takeIf { entry ->
      entry.day == referenceDay && entry.week == weekNumber && entry.currentWeekId != null
    }
    if (cached != null && cacheStore.hasLocalStorage) {
      return cached.copy(parity = parity ?: cached.parity)
    }
    if (!needsWeeks) {
      return ScheduleCalendarData(
        day = referenceDay,
        week = weekNumber,
        parity = parity,
        weekIds = cached?.weekIds.orEmpty(),
        firstWeekId = cached?.firstWeekId,
        period = cached?.period,
      )
    }
    return fetchWeekListCalendar(start, referenceDay, weekNumber, parity)
  }

  /** Reads missing evidence from the gate and saves it only for the original local day. */
  private suspend fun resolveDayObservation(
    start: ScheduleCacheStore.Generation,
    referenceDay: Int,
    allowDayFallback: Boolean,
  ): Pair<Int?, Week?> {
    val confirmedToday = cacheStore.observations()[referenceDay]?.takeIf { it.isConfirmed() }
    if (confirmedToday != null) {
      return confirmedToday.number to confirmedToday.parity
    }
    val response = readCurrentDayInfo(allowDayFallback)
    val today = response?.optionalObject("currentDay")
    val parity = parseWeekParity(today?.strictOptionalText("weekType"))
    val weekNumber = (today?.get("weekNum") as? JsonPrimitive)?.intOrNull?.takeIf { num ->
      num > 0
    }
    if (response != null && referenceDay == kemerovoDay(clock.epochMillis())) {
      cacheStore.saveObservations(start, ObservedAcademicWeek(referenceDay, weekNumber, parity))
    }
    return weekNumber to parity
  }

  private suspend fun readCurrentDayInfo(allowFallback: Boolean): JsonObject? = try {
    requestGate.read("currentDayInfo")
  } catch (error: EiosRefreshFailure) {
    throw error
  } catch (error: EiosTransientFailure) {
    if (!allowFallback) {
      throw error
    }
    null
  } catch (error: EiosSessionUnavailable) {
    throw error
  } catch (error: EiosConnectionSecurityFailure) {
    throw error
  } catch (error: EiosError) {
    if (!allowFallback) {
      throw error
    }
    null
  }

  private fun parseWeekParity(rawWeekType: String?): Week? =
    when (rawWeekType?.trim()?.lowercase()?.replace('ё', 'е')) {
      "нечетная" -> Week.ODD
      "четная" -> Week.EVEN
      else -> null
    }

  private suspend fun fetchWeekListCalendar(
    start: ScheduleCacheStore.Generation,
    referenceDay: Int,
    weekNumber: Int?,
    parity: Week?,
  ): ScheduleCalendarData {
    val weeks = requestGate.read("weekList").objects("result")
    val weekIds = indexWeeks(weeks)
    val calendar = ScheduleCalendarData(
      day = referenceDay,
      week = weekNumber,
      parity = parity,
      weekIds = weekIds,
      firstWeekId = weeks.firstOrNull()?.number("Id"),
    )
    val observed = weekNumber?.let { num ->
      academicPeriod(calendar.periodKey, referenceDay, num, weekIds.keys)
    }
    return cacheStore.rememberCalendar(start, calendar, observed)
  }

  private fun indexWeeks(weeks: List<JsonObject>): Map<Int, Int> = buildMap {
    for (row in weeks) {
      val number = (row["Num"] as? JsonPrimitive)?.intOrNull?.takeIf { num -> num > 0 }
        ?: continue
      if (number !in this) {
        put(number, row.number("Id"))
      }
    }
  }

  private fun ObservedAcademicWeek.isConfirmed(): Boolean = (number ?: 0) > 0 && parity != null

  /** Prefer confirmed local evidence. A Sunday response may anchor the following Monday. */
  suspend fun singleWeekCalendarAnchor(
    today: Int,
    account: AccountIdentity,
  ): ObservedAcademicWeek? {
    val start = cacheStore.capture()
    val observations = cacheStore.observations()
    val storedConfirmed = observations[today]?.takeIf { it.isConfirmed() }
    val parsed = if (storedConfirmed != null) {
      null
    } else {
      readCurrentDayInfo(allowFallback = true)?.let(::parseCurrentDayInfo)
    }
    val confirmed = storedConfirmed
      ?: parsed?.takeIf { observation -> observation.isConfirmed() }
    if (!authorizedClient.isSameAccount(account)) {
      throw EiosSessionUnavailable()
    }
    val period = cacheStore.activePeriod()
    val anchor = confirmed ?: confirmedWeekForPanel(
      monday = mondayOf(today),
      selectedDay = today,
      period = period,
      observations = observations.filterValues { observation -> observation.isConfirmed() },
    )
    val week = academicWeekForDay(today, anchor, period)
    if (storedConfirmed == null && confirmed != null) {
      if (week != null && week.day != confirmed.day) {
        cacheStore.saveObservations(start, confirmed, week)
      } else {
        cacheStore.saveObservations(start, confirmed)
      }
    }
    return week
  }
}
