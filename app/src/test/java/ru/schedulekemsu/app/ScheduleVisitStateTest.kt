package ru.schedulekemsu.app

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.ui.state.PreviousSchedule
import ru.schedulekemsu.app.ui.state.ScheduleDayRequest
import ru.schedulekemsu.app.ui.state.ScheduleVisit
import ru.schedulekemsu.app.ui.state.ScreenState
import ru.schedulekemsu.app.ui.state.scheduleHistoryForVisit
import ru.schedulekemsu.app.ui.state.withClosedSchedule
import ru.schedulekemsu.app.ui.state.withOpenedSchedule
import ru.schedulekemsu.app.ui.state.withOwnScheduleRestored

internal class ScheduleVisitStateTest {
    private fun table(id: Int, personal: Boolean = false) = TimeTable(
        ScheduleSnapshot(
            id = id,
            name = "ПИ-$id",
            kind = ScheduleKind.GROUP,
            week = Week.ODD,
            body = JsonObject(emptyMap()),
            savedAt = "",
            personal = personal
        ),
        emptyList()
    )

    @Test
    fun closingScheduleRestoresPreviousEntryAndRemainingHistory() {
        val own = table(1, personal = true)
        val group = table(2)
        val other = table(3)
        val ownVisit = ScheduleVisit(1, 20_796)
        val groupVisit = ScheduleVisit(2, 20_803)
        val state = ScreenState(
            hasSession = true,
            schedule = other,
            openedSchedule = other.choice,
            scheduleVisit = ScheduleVisit(3, 20_810),
            scheduleHistory = listOf(
                PreviousSchedule(null, own, ownVisit),
                PreviousSchedule(group.choice, group, groupVisit)
            ),
            message = "ошибка"
        )

        val closed = state.withClosedSchedule(listOf(own, group, other))

        assertEquals(group, closed.schedule)
        assertEquals(group.choice, closed.openedSchedule)
        assertEquals(groupVisit, closed.scheduleVisit)
        assertEquals(listOf(PreviousSchedule(null, own, ownVisit)), closed.scheduleHistory)
        assertNull(closed.message)
    }

    @Test
    fun closingScheduleWithoutUsablePreviousRestoresSavedPersonalSchedule() {
        val own = table(1, personal = true)
        val group = table(2)
        val state = ScreenState(
            hasSession = true,
            schedule = group,
            openedSchedule = group.choice,
            scheduleVisit = ScheduleVisit(2, 20_803),
            scheduleHistory = listOf(PreviousSchedule(null, null, null))
        )

        val closed = state.withClosedSchedule(listOf(own, group))

        assertNull(closed.openedSchedule)
        assertEquals(own, closed.schedule)
        assertEquals(emptyList<PreviousSchedule>(), closed.scheduleHistory)
    }

    @Test
    fun returningToOwnScheduleUsesFirstOwnEntryAndClearsHistory() {
        val own = table(1, personal = true)
        val group = table(2)
        val other = table(3)
        val ownVisit = ScheduleVisit(1, 20_796)
        val state = ScreenState(
            hasSession = true,
            schedule = other,
            openedSchedule = other.choice,
            scheduleVisit = ScheduleVisit(3, 20_810),
            scheduleHistory = listOf(
                PreviousSchedule(group.choice, group, ScheduleVisit(2, 20_803)),
                PreviousSchedule(null, own, ownVisit),
                PreviousSchedule(null, table(4), ScheduleVisit(4, 20_817))
            ),
            message = "ошибка"
        )

        val ownState = state.withOwnScheduleRestored(listOf(own, group, other))

        assertEquals(own, ownState.schedule)
        assertNull(ownState.openedSchedule)
        assertEquals(ownVisit, ownState.scheduleVisit)
        assertEquals(emptyList<PreviousSchedule>(), ownState.scheduleHistory)
        assertNull(ownState.message)
    }

    @Test
    fun returningToOwnScheduleFallsBackToSavedPersonalSchedule() {
        val own = table(1, personal = true)
        val group = table(2)
        val state = ScreenState(
            hasSession = true,
            schedule = group,
            openedSchedule = group.choice,
            scheduleHistory = listOf(
                PreviousSchedule(group.choice, group, ScheduleVisit(2, 20_803))
            )
        )

        val ownState = state.withOwnScheduleRestored(listOf(own, group))

        assertNull(ownState.openedSchedule)
        assertEquals(own, ownState.schedule)
        assertEquals(emptyList<PreviousSchedule>(), ownState.scheduleHistory)
    }

    @Test
    fun openingScheduleWithDayRecordsCurrentVisitAndClearsOnlyTargetDayFailures() {
        val own = table(1, personal = true)
        val current = table(2)
        val target = table(3)
        val currentVisit = ScheduleVisit(7, 20_803)
        val newVisit = ScheduleVisit(8, 20_810)
        val existingHistory = listOf(PreviousSchedule(null, own, ScheduleVisit(1, 20_796)))
        val state = ScreenState(
            hasSession = true,
            saved = listOf(own, current, target),
            schedule = current,
            openedSchedule = current.choice,
            scheduleVisit = currentVisit,
            scheduleHistory = existingHistory,
            scheduleSearchVisible = true,
            message = "ошибка",
            dayLoadFailures = setOf(
                ScheduleDayRequest(target.choice.key, 20_810),
                ScheduleDayRequest(target.choice.key, 20_817),
                ScheduleDayRequest(current.choice.key, 20_810)
            )
        )

        val history = state.scheduleHistoryForVisit(20_810)
        val opened = state.withOpenedSchedule(target.choice, target, newVisit, history)

        assertEquals(
            existingHistory + PreviousSchedule(current.choice, current, currentVisit),
            history
        )
        assertEquals(target.choice, opened.openedSchedule)
        assertEquals(target, opened.schedule)
        assertEquals(newVisit, opened.scheduleVisit)
        assertEquals(history, opened.scheduleHistory)
        assertFalse(opened.scheduleSearchVisible)
        assertNull(opened.message)
        assertEquals(setOf(ScheduleDayRequest(current.choice.key, 20_810)), opened.dayLoadFailures)
    }

    @Test
    fun openingScheduleWithoutDayResetsHistoryForNewVisit() {
        val current = table(2)
        val target = table(3)
        val state = ScreenState(
            hasSession = true,
            saved = listOf(current, target),
            schedule = current,
            openedSchedule = current.choice,
            scheduleVisit = ScheduleVisit(7, 20_803),
            scheduleHistory = listOf(
                PreviousSchedule(null, table(1), ScheduleVisit(1, 20_796))
            ),
            scheduleSearchVisible = true,
            dayLoadFailures = setOf(ScheduleDayRequest(target.choice.key, 20_810))
        )
        val newVisit = ScheduleVisit(8, 20_810)

        val history = state.scheduleHistoryForVisit(null)
        val opened = state.withOpenedSchedule(target.choice, target, newVisit, history)

        assertEquals(emptyList<PreviousSchedule>(), history)
        assertEquals(target.choice, opened.openedSchedule)
        assertEquals(target, opened.schedule)
        assertEquals(newVisit, opened.scheduleVisit)
        assertEquals(emptyList<PreviousSchedule>(), opened.scheduleHistory)
        assertFalse(opened.scheduleSearchVisible)
        assertTrue(opened.dayLoadFailures.isEmpty())
    }
}
