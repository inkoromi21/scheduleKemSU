package ru.schedulekemsu.app

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import ru.schedulekemsu.app.presentation.schedule.ScheduleDayRequest
import ru.schedulekemsu.app.presentation.schedule.ScheduleDisplay
import ru.schedulekemsu.app.presentation.schedule.ScheduleVisit
import ru.schedulekemsu.app.presentation.schedule.withOpenedSchedule

internal class ScheduleVisitStateTest {
  private fun table(id: Int, personal: Boolean = false) = TimeTable(
    ScheduleSnapshot(
      id = id,
      name = "ПИ-$id",
      kind = ScheduleKind.GROUP,
      week = Week.ODD,
      body = JsonObject(emptyMap()),
      savedAt = "",
      personal = personal,
    ),
    emptyList(),
  )

  @Test
  fun returningToOwnScheduleRestoresPersonalScheduleAndClearsOpenedVisit() {
    val own = table(1, personal = true)
    val other = table(3)
    val state = ScheduleDisplay(
      hasSession = true,
      saved = listOf(own, other),
      schedule = other,
      scheduleVisit = ScheduleVisit(3, 20_810, other.choice),
      message = "ошибка",
    )

    val ownState = ScheduleDisplay(hasSession = true).withSavedSchedules(state.saved)
    assertEquals(other, state.visibleSchedule)

    assertEquals(own, ownState.schedule)
    assertNull(ownState.openedSchedule)
    assertNull(ownState.scheduleVisit)
    assertNull(ownState.message)
  }

  @Test
  fun returningToOwnScheduleFallsBackToCachedPersonalSchedule() {
    val own = table(1, personal = true)
    val group = table(2)
    val state = ScheduleDisplay(
      hasSession = true,
      schedule = group,
      scheduleVisit = ScheduleVisit(2, 20_803, group.choice),
    )

    val ownState = ScheduleDisplay(hasSession = true).withSavedSchedules(listOf(own, group))
    assertEquals(group, state.visibleSchedule)

    assertNull(ownState.openedSchedule)
    assertNull(ownState.scheduleVisit)
    assertEquals(own, ownState.schedule)
  }

  @Test
  fun openingScheduleUpdatesVisitSelectedDayAndClearsOnlyTargetDayFailures() {
    val own = table(1, personal = true)
    val current = table(2)
    val target = table(3)
    val currentVisit = ScheduleVisit(7, 20_803, current.choice)
    val newVisit = ScheduleVisit(8, 20_810, target.choice)
    val state = ScheduleDisplay(
      hasSession = true,
      saved = listOf(own, current, target),
      schedule = current,
      scheduleVisit = currentVisit,
      message = "ошибка",
      dayLoadFailures = setOf(
        ScheduleDayRequest(target.choice.key, 20_810),
        ScheduleDayRequest(target.choice.key, 20_817),
        ScheduleDayRequest(current.choice.key, 20_810),
      ),
    )

    val opened = state.withOpenedSchedule(target, newVisit)

    assertEquals(target.choice, opened.openedSchedule)
    assertEquals(target, opened.schedule)
    assertEquals(newVisit, opened.scheduleVisit)
    assertEquals(20_810, opened.selectedDay)
    assertNull(opened.message)
    assertEquals(setOf(ScheduleDayRequest(current.choice.key, 20_810)), opened.dayLoadFailures)
  }

  @Test
  fun openingScheduleWithoutExplicitDayKeepsCurrentSelectedDay() {
    val current = table(2)
    val target = table(3)
    val state = ScheduleDisplay(
      hasSession = true,
      saved = listOf(current, target),
      schedule = current,
      selectedDay = 20_805,
      scheduleVisit = ScheduleVisit(7, 20_805, current.choice),
      dayLoadFailures = setOf(ScheduleDayRequest(target.choice.key, 20_805)),
    )
    val newVisit = ScheduleVisit(8, null, target.choice)

    val opened = state.withOpenedSchedule(target, newVisit)

    assertEquals(target.choice, opened.openedSchedule)
    assertEquals(target, opened.schedule)
    assertEquals(newVisit, opened.scheduleVisit)
    assertEquals(20_805, opened.selectedDay)
    assertEquals(emptySet<ScheduleDayRequest>(), opened.dayLoadFailures)
  }
}
