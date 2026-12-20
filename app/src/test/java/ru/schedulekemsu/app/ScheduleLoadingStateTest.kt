package ru.schedulekemsu.app

import kotlinx.coroutines.Job
import kotlinx.serialization.json.JsonObject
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
}
