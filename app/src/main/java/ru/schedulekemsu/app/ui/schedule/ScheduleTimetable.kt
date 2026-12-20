package ru.schedulekemsu.app.ui.schedule

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import ru.schedulekemsu.app.AcademicPeriod
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.Lesson
import ru.schedulekemsu.app.LessonAudience
import ru.schedulekemsu.app.ObservedAcademicWeek
import ru.schedulekemsu.app.R
import ru.schedulekemsu.app.ScheduleDayData
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.Week
import ru.schedulekemsu.app.abbreviatedTeacherName
import ru.schedulekemsu.app.academicWeekOn
import ru.schedulekemsu.app.agendaSlotTimes
import ru.schedulekemsu.app.dayInPeriod
import ru.schedulekemsu.app.formatScheduleDay
import ru.schedulekemsu.app.isNamedSportsHall
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.lessonProgressAt
import ru.schedulekemsu.app.lessonSubjectLabel
import ru.schedulekemsu.app.lessonTimeRange
import ru.schedulekemsu.app.mergeTeacherDayLessons
import ru.schedulekemsu.app.participantNames
import ru.schedulekemsu.app.roomBadgeLabel
import ru.schedulekemsu.app.tableOn
import ru.schedulekemsu.app.weekdayIndex
import ru.schedulekemsu.app.withSpacedInitials
import ru.schedulekemsu.app.ui.design.KemsuBadge
import ru.schedulekemsu.app.ui.design.KemsuCard
import ru.schedulekemsu.app.ui.design.KemsuDayTile
import ru.schedulekemsu.app.ui.design.KemsuDimensions
import ru.schedulekemsu.app.ui.design.KemsuIcon
import ru.schedulekemsu.app.ui.design.KemsuLessonBadge
import ru.schedulekemsu.app.ui.design.KemsuLessonCard
import ru.schedulekemsu.app.ui.design.KemsuLineIcon
import ru.schedulekemsu.app.ui.design.KemsuShape
import ru.schedulekemsu.app.ui.design.KemsuText
import ru.schedulekemsu.app.ui.design.LocalKemsuColors

internal val scheduleWeekdays = listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс")
internal const val SCHEDULE_DAYS_BEFORE_ANCHOR = 26 * 7
private const val SCHEDULE_DAY_COUNT = SCHEDULE_DAYS_BEFORE_ANCHOR * 2 + 7

private data class TimetableDay(
    val day: Int,
    val data: ScheduleDayData?,
    val lessons: List<Lesson>,
    val failed: Boolean = false
)

private fun TimeTable.presentationDay(day: Int, period: AcademicPeriod?, subgroup: Int?): TimetableDay {
    val table = tableOn(day, period)
    val data = table?.dayInPeriod(day)
    val lessons = data?.lessons.orEmpty().filter { subgroup == null || it.audience.includesSubgroup(subgroup) != false }
    return TimetableDay(
        day, data,
        if (choice.kind == ScheduleKind.TEACHER) lessons.mergeTeacherDayLessons(data?.weekNumber, data?.parity) else lessons
    )
}

@Composable
internal fun ScheduleTimetable(
    schedule: TimeTable,
    activePeriod: AcademicPeriod?,
    observedWeeks: Map<Int, ObservedAcademicWeek>,
    selectedDay: Int,
    onDaySelected: (Int) -> Unit,
    daysState: LazyListState,
    firstDay: Int,
    selectedSubgroup: Int?,
    modifier: Modifier,
    header: @Composable () -> Unit,
    status: @Composable () -> Unit,
    failed: Boolean,
    onRetry: () -> Unit,
    onParticipantClick: (String, Int, ScheduleKind) -> Unit
) {
    val selected = remember(schedule, selectedDay, activePeriod, selectedSubgroup, failed) {
        schedule.presentationDay(selectedDay, activePeriod, selectedSubgroup).copy(failed = failed)
    }
    val academicWeek = remember(schedule, selectedDay, activePeriod, observedWeeks) {
        schedule.academicWeekOn(selectedDay, activePeriod, observedWeeks)
    }
    Column(modifier) {
        header()
        Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
            ScheduleWeekDays(daysState, firstDay, selectedDay, onDaySelected)
            status()
        }
        Spacer(Modifier.height(11.dp))
        DayAgenda(selected.copy(failed = failed), academicWeek, schedule.choice, onRetry) { name, kind ->
            onParticipantClick(name, selected.day, kind)
        }
    }
}

@Composable
internal fun ScheduleWeekDays(
    daysState: LazyListState,
    firstDay: Int,
    selectedDay: Int,
    onDaySelected: (Int) -> Unit
) {
    val today = kemerovoDay()
    val gap = KemsuDimensions.Gap
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val daysPerWeek = scheduleWeekdays.size
        val tileWidth = ((maxWidth - gap * (daysPerWeek - 1)) / daysPerWeek).coerceAtLeast(1.dp)
        LazyRow(
            modifier = Modifier.fillMaxWidth().selectableGroup(),
            state = daysState,
            horizontalArrangement = Arrangement.spacedBy(gap)
        ) {
            items(SCHEDULE_DAY_COUNT, key = { firstDay + it }) { index ->
                val day = firstDay + index
                KemsuDayTile(
                    scheduleWeekdays[weekdayIndex(day)], formatScheduleDay(day, "d"), day == selectedDay, day == today,
                    { onDaySelected(day) },
                    Modifier.width(tileWidth).semantics {
                        val date = formatScheduleDay(day, "EEEE, d MMMM")
                        contentDescription = if (day == today) "Сегодня, $date" else date
                    }
                )
            }
        }
    }
}

@Composable
private fun ColumnScope.DayAgenda(
    day: TimetableDay,
    academicWeek: ObservedAcademicWeek?,
    owner: Choice,
    onRetry: () -> Unit,
    onParticipantClick: (String, ScheduleKind) -> Unit
) {
    val palette = MaterialTheme.colorScheme
    val grouped = remember(day) { day.lessons.groupBy(Lesson::number) }
    val slots = remember(day) { day.data?.agendaSlotTimes(day.day, grouped.keys).orEmpty() }
    Column(Modifier.fillMaxWidth()) {
        Text(
            formatScheduleDay(day.day, "EEEE, d MMMM").replaceFirstChar { it.uppercase() },
            Modifier.semantics { heading() },
            style = KemsuText.DayHeading
        )
        val parity = when (academicWeek?.parity) {
            Week.EVEN -> "чётная"
            Week.ODD -> "нечётная"
            else -> null
        }
        val weekLabel = academicWeek?.number?.let { number ->
            listOfNotNull("$number-я неделя", parity).joinToString(" · ")
        } ?: parity?.let { "${it.replaceFirstChar(Char::uppercase)} неделя" }
        if (weekLabel != null) {
            Text(weekLabel, color = palette.onSurfaceVariant, style = KemsuText.Meta)
        }
    }
    when {
        day.lessons.isEmpty() && day.failed && day.data == null -> {
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Не удалось загрузить расписание на эту дату.", color = palette.onSurfaceVariant)
                TextButton(onClick = onRetry) { Text("Повторить загрузку") }
            }
        }
        day.lessons.isEmpty() -> {
            // Split the space left below the day heading without shrinking the illustration.
            Spacer(Modifier.weight(1f))
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Image(
                    painterResource(R.drawable.schedule_empty),
                    contentDescription = null,
                    modifier = Modifier.widthIn(max = 192.dp).fillMaxWidth()
                )
                Text(
                    "Нет занятий",
                    Modifier.padding(horizontal = 16.dp).clearAndSetSemantics {
                        contentDescription = when {
                            day.data?.lessons.isNullOrEmpty() -> "Нет занятий"
                            else -> "У выбранной подгруппы нет занятий"
                        }
                    },
                    color = palette.onSurface,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.headlineLarge
                )
            }
            Spacer(Modifier.weight(1f))
        }
        else -> {
            val lifecycle = LocalLifecycleOwner.current.lifecycle
            val now by produceState(System.currentTimeMillis(), lifecycle) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    while (true) {
                        val currentTime = System.currentTimeMillis()
                        value = currentTime
                        delay(60_000L - Math.floorMod(currentTime, 60_000L))
                    }
                }
            }
            Column(
                Modifier.padding(top = 7.dp, bottom = KemsuDimensions.SectionGap),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                for ((number, time) in slots) {
                    val lessons = grouped[number].orEmpty()
                    if (lessons.isEmpty()) {
                        FreePeriodCard(time)
                    }
                    for (lesson in lessons) {
                        val lessonTime = lesson.time.takeIf(String::isNotBlank) ?: time
                        val progress = lessonProgressAt(day.day, lessonTime, now)
                        KemsuLessonCard(
                            type = lesson.lessonType,
                            progress = progress,
                            time = { SlotTime(lessonTime ?: "Пара $number") },
                            modifier = Modifier.fillMaxWidth()
                                .semantics { if (progress != null) stateDescription = "Идёт сейчас" }
                        ) {
                            LessonSummary(lesson, owner, onParticipantClick)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FreePeriodCard(time: String?) {
    val palette = MaterialTheme.colorScheme
    KemsuCard(
        Modifier.fillMaxWidth().heightIn(min = 39.dp),
        containerColor = palette.surfaceContainerLow,
        shape = KemsuShape.Compact,
        contentPadding = PaddingValues(vertical = 4.dp),
        verticalArrangement = Arrangement.Center
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (time != null) {
                SlotTime(time, Modifier.width(KemsuDimensions.AgendaTimeWidth).padding(horizontal = 8.dp))
            } else {
                Text(
                    "Время не указано",
                    Modifier.padding(horizontal = 8.dp),
                    style = KemsuText.Meta,
                    color = palette.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun SlotTime(time: String, modifier: Modifier = Modifier) {
    val parts = lessonTimeRange.matchEntire(time)
    Column(modifier) {
        Text(parts?.groupValues?.get(1) ?: time, style = KemsuText.AgendaTitle)
        parts?.let {
            Text(it.groupValues[2], style = KemsuText.AgendaMeta, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun Lesson.wholeGroupLabel(owner: Choice): String? =
    "Вся группа".takeIf { audience == LessonAudience.WholeGroup && owner.kind == ScheduleKind.GROUP }

private fun Lesson.teacherLabel(owner: Choice): String? =
    (teacherName?.takeIf(String::isNotBlank) ?: owner.name.takeIf { owner.kind == ScheduleKind.TEACHER })
        ?.let { if (owner.kind == ScheduleKind.TEACHER) it.abbreviatedTeacherName() else it }

@Composable
private fun LessonSummary(lesson: Lesson, owner: Choice, onParticipantClick: (String, ScheduleKind) -> Unit) {
    val palette = MaterialTheme.colorScheme
    val colors = LocalKemsuColors.current
    val meta = KemsuText.AgendaMeta
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        val type = lesson.lessonType?.takeIf(String::isNotBlank)
        val room = lesson.room?.trim()?.takeIf(String::isNotBlank)
        val badge = room?.let(::roomBadgeLabel)
        if (type != null || room != null) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 3.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Box(Modifier.widthIn(max = 96.dp).padding(end = KemsuDimensions.SmallGap)) {
                    type?.let { KemsuLessonBadge(it) }
                }
                badge?.let {
                    KemsuBadge(
                        it, colors.roomContainer, colors.roomContent,
                        modifier = Modifier.weight(1f, fill = false),
                        icon = KemsuIcon.Location
                    )
                }
            }
        }
        Text(
            lessonSubjectLabel(lesson.subject),
            style = KemsuText.AgendaTitle
        )
        if (room != null && badge != room && !isNamedSportsHall(room)) {
            Text(room, color = palette.onSurfaceVariant, style = meta)
        }
        lesson.teacherLabel(owner)?.let { displayName ->
            val sourceName = lesson.teacherName?.takeIf(String::isNotBlank)
                ?: owner.name.takeIf { owner.kind == ScheduleKind.TEACHER }
            Row(
                Modifier.padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.SmallGap),
                verticalAlignment = Alignment.CenterVertically
            ) {
                KemsuLineIcon(KemsuIcon.Profile, Modifier.size(16.dp), palette.onSurfaceVariant)
                if (owner.kind == ScheduleKind.GROUP) {
                    ParticipantLinks(sourceName ?: displayName, ScheduleKind.TEACHER, onParticipantClick)
                } else {
                    Text(displayName, color = palette.onSurfaceVariant, style = meta)
                }
            }
        }
        val groups = lesson.groupName?.takeIf(String::isNotBlank)
        if (owner.kind != ScheduleKind.TEACHER && groups != null) {
            Text(groups, color = palette.onSurfaceVariant, style = meta)
        }
        lesson.wholeGroupLabel(owner)?.let { Text(it, color = palette.onSurfaceVariant, style = meta) }
        if (lesson.lessonType == null && lesson.periodType == null && lesson.teacherName == null &&
            lesson.groupName == null && lesson.details.isNotBlank()
        ) {
            Text(lesson.details, color = palette.onSurfaceVariant, style = meta)
        }
        if (owner.kind == ScheduleKind.TEACHER && groups != null) {
            ParticipantLinks(groups, ScheduleKind.GROUP, onParticipantClick)
        }
    }
}

@Composable
private fun ParticipantLinks(label: String, kind: ScheduleKind, open: (String, ScheduleKind) -> Unit) {
    val names = remember(label) { label.participantNames().ifEmpty { listOf(label) } }
    val links = TextLinkStyles(
        style = SpanStyle(color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.None)
    )
    val text = buildAnnotatedString {
        names.forEachIndexed { index, name ->
            if (index > 0) append(", ")
            withLink(LinkAnnotation.Clickable(name, links) { open(name, kind) }) {
                append(if (kind == ScheduleKind.TEACHER) name.withSpacedInitials() else name)
            }
        }
    }
    Text(text, style = KemsuText.AgendaMeta, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
