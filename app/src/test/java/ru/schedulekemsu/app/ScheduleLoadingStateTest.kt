package ru.schedulekemsu.app

import kotlinx.coroutines.Job
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.ui.state.ScheduleDayRequest
import ru.schedulekemsu.app.ui.state.ScheduleSection
import ru.schedulekemsu.app.ui.state.ScheduleVisit
import ru.schedulekemsu.app.ui.state.ScreenState
import ru.schedulekemsu.app.ui.state.isScheduleLoading
import ru.schedulekemsu.app.ui.state.shouldEnsureScheduleDay
import ru.schedulekemsu.app.ui.state.toScheduleUiState
import ru.schedulekemsu.app.ui.state.withScheduleRefreshFinished

internal class ScheduleLoadingStateTest {
    private fun table(id: Int) = TimeTable(
        ScheduleSnapshot(
            id = id,
            name = "ПИ-$id",
            kind = ScheduleKind.GROUP,
            week = Week.ODD,
            body = JsonObject(emptyMap()),
            savedAt = ""
        ),
        emptyList()
    )

    private fun uiState(
        table: TimeTable?,
        day: Int = 20_810,
        manualRefreshes: Map<Pair<ScheduleKind, Int>, ScheduleDayRequest> = emptyMap(),
        dayLoads: Map<Pair<ScheduleKind, Int>, ScheduleDayRequest> = emptyMap(),
        openingSchedules: Set<Pair<ScheduleKind, Int>> = emptySet(),
        dayLoadFailures: Set<ScheduleDayRequest> = emptySet(),
        refreshErrors: Set<Pair<ScheduleKind, Int>> = emptySet(),
        section: ScheduleSection = ScheduleSection.OWN,
        hasSession: Boolean = true,
        offline: Boolean = false,
        authorization: EiosAuthState = EiosAuthState(EiosAuthPhase.READY),
        cacheClearing: Boolean = false,
        logoutPending: Boolean = false,
        academicPeriod: AcademicPeriod? = null,
        observedWeeks: Map<Int, ObservedAcademicWeek> = emptyMap(),
        personalSyncActive: Boolean = false
    ) = ScreenState(
        hasSession = hasSession,
        section = section,
        schedule = table,
        scheduleVisit = ScheduleVisit(1, day),
        manualRefreshes = manualRefreshes,
        dayLoads = dayLoads,
        openingSchedules = openingSchedules,
        dayLoadFailures = dayLoadFailures,
        refreshErrors = refreshErrors,
        offline = offline,
        authorization = authorization,
        cacheClearing = cacheClearing,
        logoutPending = logoutPending,
        academicPeriod = academicPeriod,
        observedWeeks = observedWeeks,
        personalSyncActive = personalSyncActive
    ).toScheduleUiState()

    @Test
    fun finishingRefreshClearsOnlyItsWeekAndLoadingState() {
        val key = table(1).choice.key
        val week = ScheduleDayRequest(key, mondayOf(20_810))
        val otherWeek = ScheduleDayRequest(key, mondayOf(20_810) + 7)
        val otherSchedule = table(2).choice.key
        val state = ScreenState(
            hasSession = true,
            scheduleVisit = ScheduleVisit(1, 20_810),
            manualRefreshes = mapOf(key to week, otherSchedule to otherWeek),
            dayLoads = mapOf(key to week, otherSchedule to otherWeek)
        )

        val finished = state.withScheduleRefreshFinished(key, week)

        assertFalse(key in finished.manualRefreshes)
        assertFalse(key in finished.dayLoads)
        assertTrue(otherSchedule in finished.dayLoads)
        assertTrue(otherSchedule in finished.manualRefreshes)
    }

    @Test
    fun finishingManualRefreshWithoutDayRequestClearsOnlyManualRefresh() {
        val key = table(1).choice.key
        val week = ScheduleDayRequest(key, mondayOf(20_810))
        val state = ScreenState(
            manualRefreshes = mapOf(key to week),
            dayLoads = mapOf(key to week)
        )

        val finished = state.withScheduleRefreshFinished(key, null)

        assertFalse(key in finished.manualRefreshes)
        assertTrue(key in finished.dayLoads)
    }

    @Test
    fun staleRequestCannotRemoveNewRequestTokenOrJob() {
        val key = table(1).choice.key
        val oldToken = Any()
        val newToken = Any()
        val oldJob = Job()
        val newJob = Job()
        val tokens = mutableMapOf(key to newToken)
        val requests: MutableMap<Pair<ScheduleKind, Int>, Job> = mutableMapOf(key to newJob)
        val state = ScreenState(
            hasSession = true,
            manualRefreshes = mapOf(key to ScheduleDayRequest(key, mondayOf(20_810))),
            dayLoads = mapOf(key to ScheduleDayRequest(key, mondayOf(20_810)))
        )

        val afterOld = if (removeOwnedScheduleRefresh(key, oldToken, oldJob, tokens, requests)) {
            state.withScheduleRefreshFinished(key, ScheduleDayRequest(key, mondayOf(20_810)))
        } else state

        assertTrue(key in afterOld.manualRefreshes)
        assertTrue(key in afterOld.dayLoads)
        assertSame(newToken, tokens[key])
        assertSame(newJob, requests[key])
        assertTrue(removeOwnedScheduleRefresh(key, newToken, newJob, tokens, requests))
        assertNull(tokens[key])
        assertNull(requests[key])
    }

    @Test
    fun missingDayWithoutActiveRequestDoesNotShowSkeletonButCanStartLoad() {
        val table = table(1)
        val key = table.choice.key
        val day = 20_810
        val state = uiState(table, day = day)

        assertFalse(state.isScheduleLoading(day))
        assertTrue(state.shouldEnsureScheduleDay(day))
    }

    @Test
    fun failuresBlockOnlyTheirWeekNotAnotherWeekOrGlobalRefresh() {
        val table = table(1)
        val key = table.choice.key
        val day = 20_810
        val stateWithWeekFailure = uiState(
            table,
            day = day,
            dayLoadFailures = setOf(ScheduleDayRequest(key, mondayOf(day) + 7)),
            refreshErrors = setOf(key)
        )

        assertFalse(stateWithWeekFailure.isScheduleLoading(day))
        assertTrue(stateWithWeekFailure.shouldEnsureScheduleDay(day))
        assertFalse(
            uiState(table, day = day, dayLoadFailures = setOf(ScheduleDayRequest(key, mondayOf(day))))
                .shouldEnsureScheduleDay(day)
        )
    }

    @Test
    fun activeLoadsAreWeekScopedAndShowSkeletonOnlyForTheirWeek() {
        val table = table(1)
        val key = table.choice.key
        val day = 20_810
        val thisWeek = ScheduleDayRequest(key, mondayOf(day))
        val otherWeek = ScheduleDayRequest(key, mondayOf(day) + 7)

        assertTrue(uiState(table, day = day, dayLoads = mapOf(key to thisWeek)).isScheduleLoading(day))
        assertTrue(uiState(table, day = day, openingSchedules = setOf(key)).isScheduleLoading(day))
        assertTrue(
            uiState(table, day = day, manualRefreshes = mapOf(key to thisWeek)).isScheduleLoading(day)
        )
        assertTrue(uiState(table, day, manualRefreshes = mapOf(key to otherWeek)).shouldEnsureScheduleDay(day))
        assertFalse(uiState(table, day, manualRefreshes = mapOf(key to thisWeek)).shouldEnsureScheduleDay(day))
        val otherWeekActive = uiState(table, day = day, dayLoads = mapOf(key to otherWeek))
        assertFalse(otherWeekActive.isScheduleLoading(day))
        assertFalse(otherWeekActive.shouldEnsureScheduleDay(day))
    }

    @Test
    fun blockedOrFailedDayDoesNotShowSkeleton() {
        val table = table(1)
        val key = table.choice.key
        val day = 20_810
        val blocked = listOf(
            uiState(table, day = day, offline = true),
            uiState(table, day = day, authorization = EiosAuthState(EiosAuthPhase.PASSWORD_REQUIRED)),
            uiState(table, day = day, section = ScheduleSection.PROFILE),
            uiState(table, day = day, cacheClearing = true),
            uiState(table, day = day, logoutPending = true),
            uiState(table, day = day, hasSession = false),
            uiState(table, day = day, dayLoadFailures = setOf(ScheduleDayRequest(key, mondayOf(day)))),
            uiState(table, day = day, academicPeriod = AcademicPeriod("p", day - 10, day - 1, day - 10))
        )

        for (state in blocked) {
            assertFalse(state.isScheduleLoading(day))
        }
    }

    @Test
    fun initialPersonalLoadingRemainsSupported() {
        val state = ScreenState(hasSession = true, personalSyncActive = true).toScheduleUiState()

        assertTrue(state.isScheduleLoading(20_810))
    }

    private val anchorDay = 20_810
    private val weeks = (1..17).toList()
    private val period = checkNotNull(
        academicPeriod("weeks:${weeks.joinToString(",")}", anchorDay, 17, weeks)
    )
    private val observations = mapOf(anchorDay to ObservedAcademicWeek(anchorDay, 17, Week.ODD))

    private fun browserTable(
        referenceDay: Int = period.firstDay,
        referenceWeek: Int? = 1,
        week: Week? = Week.ODD
    ) = TimeTable(
        ScheduleSnapshot(
            id = 1, name = "ПИ-1", kind = ScheduleKind.GROUP, week = week,
            body = JsonObject(emptyMap()), savedAt = "",
            referenceDay = referenceDay, referenceWeek = referenceWeek,
            firstDay = mondayOf(referenceDay), lastDay = mondayOf(referenceDay) + 6,
            storedPeriodKey = "browser:${mondayOf(referenceDay)}"
        ),
        listOf(
            ScheduleDay(
                "Понедельник",
        listOf(
          Lesson(
            1,
            "08:30–10:00",
            Week.BOTH,
            "Математика",
            weeks = WeekRange.Bounded(1, 15),
          )
        ),
                1
            ),
            ScheduleDay("Вторник", emptyList(), 2)
        )
    )

    @Test
    fun localMatrixCoversPopulatedAndEmptyDaysWithoutAutoLoadingOrSkeleton() {
        val table = browserTable()
        val key = table.choice.key
        val populatedDay = period.firstDay + 21
        val emptyDay = period.firstDay + 105

        val populated = uiState(table, day = populatedDay, academicPeriod = period, observedWeeks = observations)
        assertEquals(LocalAcademicCalendar(period, observations), populated.academicCalendar)
        assertFalse(populated.isScheduleLoading(populatedDay))
        assertFalse(populated.shouldEnsureScheduleDay(populatedDay))

        val empty = uiState(table, day = emptyDay, academicPeriod = period, observedWeeks = observations)
        assertFalse(empty.isScheduleLoading(emptyDay))
        assertFalse(empty.shouldEnsureScheduleDay(emptyDay))

        val refreshing = uiState(
            table, day = populatedDay, academicPeriod = period, observedWeeks = observations,
            manualRefreshes = mapOf(key to ScheduleDayRequest(key, mondayOf(populatedDay)))
        )
        assertFalse(refreshing.isScheduleLoading(populatedDay))
        assertFalse(refreshing.shouldEnsureScheduleDay(populatedDay))
    }

    @Test
    fun explicitlyLoadedEmptyDayIsAvailableButUncoveredDayLoadsOnceAndFailureBlocksRetry() {
        val table = browserTable(referenceWeek = null, week = null)
        val key = table.choice.key
        val emptyLoadedDay = period.firstDay + 1
        val missingDay = period.firstDay + 7
        val request = ScheduleDayRequest(key, mondayOf(missingDay))

        val empty = uiState(table, day = emptyLoadedDay, academicPeriod = period)
        assertFalse(empty.isScheduleLoading(emptyLoadedDay))
        assertFalse(empty.shouldEnsureScheduleDay(emptyLoadedDay))

        val missing = uiState(table, day = missingDay, academicPeriod = period)
        assertFalse(missing.isScheduleLoading(missingDay))
        assertTrue(missing.shouldEnsureScheduleDay(missingDay))

        val loading = uiState(
            table, day = missingDay, academicPeriod = period, dayLoads = mapOf(key to request)
        )
        assertTrue(loading.isScheduleLoading(missingDay))
        assertFalse(loading.shouldEnsureScheduleDay(missingDay))

        val failed = uiState(
            table, day = missingDay, academicPeriod = period, dayLoadFailures = setOf(request)
        )
        assertFalse(failed.isScheduleLoading(missingDay))
        assertFalse(failed.shouldEnsureScheduleDay(missingDay))
    }
}
