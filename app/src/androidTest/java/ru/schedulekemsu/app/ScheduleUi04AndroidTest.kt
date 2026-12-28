package ru.schedulekemsu.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import ru.schedulekemsu.app.domain.model.AppThemeMode
import ru.schedulekemsu.app.presentation.schedule.ScheduleSection
import ru.schedulekemsu.app.presentation.schedule.ScheduleUiState
import ru.schedulekemsu.app.ui.design.ScheduleAppTheme
import ru.schedulekemsu.app.ui.schedule.SCHEDULE_DAYS_BEFORE_ANCHOR
import ru.schedulekemsu.app.ui.schedule.ScheduleDestinationScreen
import ru.schedulekemsu.app.ui.schedule.ScheduleScreenActions
import ru.schedulekemsu.app.ui.schedule.ScheduleTabs

internal class ScheduleUi04AndroidTest {
  @get:Rule
  val compose = createComposeRule()

  @Test
  fun pullToRefreshPreservesDateAndScrollWhileReselectingScheduleTabReturnsToToday() {
    val today = kemerovoDay()
    val targetDay = if (today == mondayOf(today)) today + 2 else mondayOf(today)
    val refreshedDays = mutableListOf<Int>()
    lateinit var stateHolder: () -> ScheduleUiState
    lateinit var capturedDaysState: LazyListState
    lateinit var capturedListState: LazyListState

    val table = TimeTable(
      ScheduleSnapshot(
        id = 42,
        name = "ПИ-251",
        kind = ScheduleKind.GROUP,
        week = null,
        body = JsonObject(mapOf("table" to JsonPrimitive(true))),
        savedAt = "",
        personal = true,
        referenceDay = today,
        referenceWeek = 1,
        semesterWeeks = listOf(1, 2),
        firstDay = mondayOf(today),
      ),
      days = List(7) { dayIdx ->
        ScheduleDay(
          name = "День ${dayIdx + 1}",
          lessons = List(16) { index ->
            Lesson(
              number = index + 1,
              time = "${8 + (index % 8)}:00 – ${9 + (index % 8)}:30",
              week = Week.BOTH,
              subject = "Предмет ${index + 1}",
              room = "10$index",
              lessonType = "Лекция",
              teacherName = "Иванов И. И.",
              groupName = "ПИ-251",
              weeks = WeekRange.AllWeeks,
            )
          },
          number = dayIdx + 1,
        )
      },
    )

    compose.setContent {
      var uiState by remember {
        mutableStateOf(
          ScheduleUiState(
            hasSession = true,
            selectedDay = targetDay,
            schedule = table,
            saved = listOf(table),
            academicPeriod = AcademicPeriod(
              key = "2026-1",
              firstDay = mondayOf(today),
              lastDay = mondayOf(today) + 28,
              observedDay = today,
            ),
            observedWeeks = mapOf(
              mondayOf(today) to ObservedAcademicWeek(today, 1, Week.ODD),
            ),
          ),
        )
      }
      var isProfile by remember { mutableStateOf(false) }
      var returnToTodayTrigger by remember { mutableIntStateOf(0) }
      val daysState = rememberLazyListState(
        initialFirstVisibleItemIndex = SCHEDULE_DAYS_BEFORE_ANCHOR + 7,
      )
      val listState = rememberLazyListState()
      stateHolder = { uiState }
      capturedDaysState = daysState
      capturedListState = listState

      val actions = remember {
        ScheduleScreenActions(
          onSelectDay = { day -> uiState = uiState.withSelectedDay(day) },
          onRefreshVisibleSchedule = { day, _ -> refreshedDays += day },
          onEnsureScheduleDay = { _, _ -> },
          onRetryInitialSchedule = {},
          onOpenLessonParticipant = { _, _, _, _ -> },
          onCancelParticipantLookup = {},
          onReturnToOwn = {},
        )
      }

      ScheduleAppTheme(AppThemeMode.LIGHT, hasHeader = true) {
        Column(Modifier.fillMaxSize()) {
          ScheduleDestinationScreen(
            state = uiState,
            initialDay = targetDay,
            isActive = !isProfile,
            actions = actions,
            returnToTodayTrigger = returnToTodayTrigger,
            daysState = daysState,
            listState = listState,
            modifier = Modifier.weight(1f).testTag("schedule-destination"),
          )
          ScheduleTabs(
            enabled = true,
            isProfile = isProfile,
            onSelectSection = { section ->
              if (section == ScheduleSection.OWN && !isProfile) {
                uiState = uiState.withSelectedDay(today)
                returnToTodayTrigger++
              } else {
                isProfile = section == ScheduleSection.PROFILE
              }
            },
          )
        }
      }
    }

    compose.waitForIdle()
    assertTrue(stateHolder().isDayCovered(targetDay))
    val initialDaysIndex = capturedDaysState.firstVisibleItemIndex

    // Pull-to-refresh must refresh targetDay without resetting selectedDay or week strip scroll.
    compose.onNodeWithTag("schedule-destination").performTouchInput {
      swipeDown(startY = top + 120f, endY = bottom - 100f)
    }
    compose.waitForIdle()
    assertEquals(listOf(targetDay), refreshedDays)
    assertEquals(targetDay, stateHolder().selectedDay)
    assertEquals(initialDaysIndex, capturedDaysState.firstVisibleItemIndex)

    // Scroll lessons down, switch to Profile and back to Schedule: date and scroll stay preserved.
    compose.onNodeWithTag("schedule-destination").performTouchInput { swipeUp() }
    compose.waitForIdle()
    val scrolledOffset = capturedListState.firstVisibleItemScrollOffset
    assertTrue(scrolledOffset > 0)

    compose.onNodeWithText("Профиль").performClick()
    compose.waitForIdle()
    compose.onNodeWithText("Расписание").performClick()
    compose.waitForIdle()
    assertEquals(targetDay, stateHolder().selectedDay)
    assertEquals(initialDaysIndex, capturedDaysState.firstVisibleItemIndex)
    assertEquals(scrolledOffset, capturedListState.firstVisibleItemScrollOffset)

    // Re-tapping already active "Расписание" tab returns to today and resets scroll to top.
    compose.onNodeWithText("Расписание").performClick()
    compose.waitForIdle()
    assertEquals(today, stateHolder().selectedDay)
    assertEquals(SCHEDULE_DAYS_BEFORE_ANCHOR, capturedDaysState.firstVisibleItemIndex)
    assertEquals(0, capturedListState.firstVisibleItemIndex)
    assertEquals(0, capturedListState.firstVisibleItemScrollOffset)
  }
}
