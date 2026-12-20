package ru.schedulekemsu.app.ui.schedule

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.dayDataOn
import ru.schedulekemsu.app.formatScheduleDay
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.ui.design.KemsuButton
import ru.schedulekemsu.app.ui.design.KemsuCard
import ru.schedulekemsu.app.ui.design.KemsuDimensions
import ru.schedulekemsu.app.ui.design.KemsuIcon
import ru.schedulekemsu.app.ui.design.KemsuIconButton
import ru.schedulekemsu.app.ui.design.KemsuShape
import ru.schedulekemsu.app.ui.design.KemsuText
import ru.schedulekemsu.app.ui.design.LocalKemsuColors

private fun monthStart(day: Int): Int = day - formatScheduleDay(day, "d").toInt() + 1

@Composable
internal fun ScheduleMonthCalendar(
    modifier: Modifier,
    schedule: TimeTable?,
    calendar: LocalAcademicCalendar,
    selectedDay: Int,
    selectDay: (Int) -> Unit
) {
    var firstOfMonth by rememberSaveable { mutableIntStateOf(monthStart(selectedDay)) }
    val nextMonth = monthStart(firstOfMonth + 32)
    val from = mondayOf(firstOfMonth)
    val to = mondayOf(nextMonth - 1) + 6
    val daysWithLessons = remember(schedule, calendar, from, to) {
        (from..to).filter { !schedule?.dayDataOn(it, calendar)?.lessons.isNullOrEmpty() }.toSet()
    }
    val today = kemerovoDay()
    val palette = MaterialTheme.colorScheme
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = KemsuDimensions.ScreenInset, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        KemsuCard(Modifier.fillMaxWidth(), shape = KemsuShape.Panel) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    formatScheduleDay(firstOfMonth, "LLLL yyyy").replaceFirstChar { it.uppercase() },
                    Modifier.weight(1f).semantics { heading() },
                    style = KemsuText.CalendarTitle
                )
                KemsuIconButton(
                    KemsuIcon.Previous, "Предыдущий месяц",
                    { firstOfMonth = monthStart(firstOfMonth - 1) }, compact = true
                )
                KemsuIconButton(
                    KemsuIcon.Next, "Следующий месяц",
                    { firstOfMonth = nextMonth }, compact = true
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (label in scheduleWeekdays) {
                    Text(
                        label, Modifier.weight(1f).padding(vertical = 4.dp),
                        color = palette.onSurfaceVariant, style = KemsuText.Room, textAlign = TextAlign.Center
                    )
                }
            }
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (startOfWeek in from..to step 7) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (day in startOfWeek..startOfWeek + 6) {
                            MonthDate(
                                day, day in firstOfMonth until nextMonth, day == today,
                                day == selectedDay, day in daysWithLessons,
                                onClick = { selectDay(day) }, modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
        }
        KemsuButton("Сегодня, ${formatScheduleDay(today, "d MMMM")}", { selectDay(today) }, Modifier.fillMaxWidth())
    }
}

@Composable
private fun MonthDate(
    day: Int, inMonth: Boolean, today: Boolean, selected: Boolean, hasLessons: Boolean,
    onClick: () -> Unit, modifier: Modifier
) {
    val palette = MaterialTheme.colorScheme
    val colors = LocalKemsuColors.current
    val container = when {
        selected -> palette.secondaryContainer
        today -> colors.todayContainer
        hasLessons && inMonth -> palette.primaryContainer
        else -> Color.Transparent
    }
    val tint = when {
        selected -> palette.onSecondaryContainer
        today -> colors.todayContent
        !inMonth -> palette.onSurfaceVariant
        else -> palette.onSurface
    }
    val selectedOutline = if (selected && today) Modifier.border(2.dp, tint, KemsuShape.Compact) else Modifier
    Box(
        modifier.heightIn(min = 44.dp).clip(KemsuShape.Compact)
            .background(container).then(selectedOutline).selectable(selected, role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = if (today) "Сегодня, ${formatScheduleDay(day, "d MMMM yyyy")}"
                    else formatScheduleDay(day, "d MMMM yyyy")
            }
            .padding(vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(formatScheduleDay(day, "d"), color = tint, style = MaterialTheme.typography.bodyMedium)
    }
}
