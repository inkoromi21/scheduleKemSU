package ru.schedulekemsu.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

internal val scheduleWeekdays = listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс")
internal const val SCHEDULE_DAYS_BEFORE_ANCHOR = 26 * 7
private const val SCHEDULE_DAY_COUNT = SCHEDULE_DAYS_BEFORE_ANCHOR * 2 + 7

private data class TimetableDay(
    val day: Int,
    val data: ScheduleDayData?,
    val lessons: List<Lesson>
)

private data class LessonDetails(val day: TimetableDay, val lesson: Lesson)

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
    onParticipantClick: (Lesson, Int, ScheduleKind) -> Unit
) {
    val selected = remember(schedule, selectedDay, activePeriod, selectedSubgroup) {
        schedule.presentationDay(selectedDay, activePeriod, selectedSubgroup)
    }
    val academicWeek = remember(schedule, selectedDay, activePeriod, observedWeeks) {
        schedule.academicWeekOn(selectedDay, activePeriod, observedWeeks)
    }
    var details by remember(schedule.choice, selectedSubgroup) { mutableStateOf<LessonDetails?>(null) }
    Column(modifier) {
        header()
        Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
            ScheduleWeekDays(daysState, firstDay, selectedDay, onDaySelected)
            status()
        }
        Spacer(Modifier.height(11.dp))
        DayAgenda(selected, academicWeek, schedule.choice) { lesson -> details = LessonDetails(selected, lesson) }
    }
    details?.let { entry ->
        LessonSheet(entry.day, entry.lesson, schedule.choice, { details = null }) { kind ->
            details = null
            onParticipantClick(entry.lesson, entry.day.day, kind)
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
private fun ColumnScope.DayAgenda(day: TimetableDay, academicWeek: ObservedAcademicWeek?, owner: Choice, onLessonClick: (Lesson) -> Unit) {
    val palette = MaterialTheme.colorScheme
    val grouped = remember(day) { day.lessons.groupBy(Lesson::number) }
    val slots = remember(day) { day.data?.agendaSlotTimes(day.day, grouped.keys).orEmpty() }
    val firstLessonNumber = grouped.keys.minOrNull()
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
                        FreePeriodCard(time, isWindow = firstLessonNumber != null && number > firstLessonNumber)
                    }
                    for (lesson in lessons) {
                        val lessonTime = lesson.time.takeIf(String::isNotBlank) ?: time
                        val progress = lessonProgressAt(day.day, lessonTime, now)
                        KemsuLessonCard(
                            type = lesson.lessonType,
                            progress = progress,
                            time = { SlotTime(lessonTime ?: "Пара $number") },
                            modifier = Modifier.fillMaxWidth().clip(KemsuShape.Card)
                                .clickable(role = Role.Button, onClickLabel = "Подробности занятия") { onLessonClick(lesson) }
                                .semantics { if (progress != null) stateDescription = "Идёт сейчас" }
                        ) {
                            LessonSummary(lesson, owner)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FreePeriodCard(time: String?, isWindow: Boolean) {
    val palette = MaterialTheme.colorScheme
    KemsuCard(
        Modifier.fillMaxWidth().heightIn(min = 39.dp),
        containerColor = palette.surfaceContainerLow,
        shape = KemsuShape.Compact,
        contentPadding = PaddingValues(vertical = 7.dp),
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
            if (isWindow) {
                Text("Окно", color = palette.onSurfaceVariant, style = KemsuText.Meta)
            }
        }
    }
}

@Composable
private fun SlotTime(time: String, modifier: Modifier = Modifier) {
    val parts = lessonTimeRange.matchEntire(time)
    Column(modifier) {
        Text(parts?.groupValues?.get(1) ?: time, style = MaterialTheme.typography.labelLarge)
        parts?.let {
            Text(it.groupValues[2], style = KemsuText.Meta, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun Lesson.wholeGroupLabel(owner: Choice): String? =
    "Вся группа".takeIf { audience == LessonAudience.WholeGroup && owner.kind == ScheduleKind.GROUP }

private fun Lesson.teacherLabel(owner: Choice): String? =
    teacherName?.takeIf(String::isNotBlank) ?: owner.name.takeIf { owner.kind == ScheduleKind.TEACHER }

@Composable
private fun LessonSummary(lesson: Lesson, owner: Choice) {
    val palette = MaterialTheme.colorScheme
    val colors = LocalKemsuColors.current
    val meta = KemsuText.Meta
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val type = lesson.lessonType?.takeIf(String::isNotBlank)
        val room = lesson.room?.takeIf(String::isNotBlank)
        if (type != null || room != null) {
            Row(Modifier.fillMaxWidth().padding(bottom = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f).padding(end = KemsuDimensions.SmallGap)) {
                    type?.let { KemsuLessonBadge(it, compact = true) }
                }
                room?.let {
                    KemsuBadge(
                        roomBadgeLabel(it), colors.roomContainer, colors.roomContent,
                        modifier = Modifier.widthIn(max = 152.dp),
                        icon = KemsuIcon.Location, maxLines = Int.MAX_VALUE
                    )
                }
            }
        }
        Text(
            lesson.subject,
            style = KemsuText.LessonTitle,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        lesson.teacherLabel(owner)?.let {
            Row(horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.SmallGap), verticalAlignment = Alignment.CenterVertically) {
                KemsuLineIcon(KemsuIcon.Profile, Modifier.size(14.dp), palette.onSurfaceVariant)
                Text(it, color = palette.onSurfaceVariant, style = meta)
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
            Text(groups, color = palette.onSurfaceVariant, style = meta)
        }
    }
}

@Composable
private fun LessonSheet(
    day: TimetableDay,
    lesson: Lesson,
    owner: Choice,
    close: () -> Unit,
    onParticipantClick: (ScheduleKind) -> Unit
) {
    val palette = MaterialTheme.colorScheme
    KemsuBottomSheet(close) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            lesson.lessonType?.takeIf(String::isNotBlank)?.let { KemsuLessonBadge(it) }
            Text(lesson.subject, Modifier.semantics { heading() }, style = KemsuText.DetailTitle)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    formatScheduleDay(day.day, "d MMMM yyyy"),
                    Modifier.weight(1f), color = palette.primary, style = KemsuText.BrandSubtitle
                )
                Text(lesson.time, Modifier.weight(1f), color = palette.primary,
                    style = KemsuText.BrandSubtitle, textAlign = TextAlign.End)
            }
            HorizontalDivider(color = palette.outlineVariant)
            LessonSheetField("Аудитория", lesson.room?.takeIf(String::isNotBlank) ?: "Не указана")
            val teachers = lesson.teacherLabel(owner)
            LessonSheetField(
                if (teachers?.participantNameKeys().orEmpty().size > 1) "Преподаватели" else "Преподаватель",
                teachers ?: "Не указан",
                onClick = if (owner.kind != ScheduleKind.TEACHER && !lesson.teacherName.isNullOrBlank()) {
                    { onParticipantClick(ScheduleKind.TEACHER) }
                } else null
            )
            lesson.groupName?.takeIf(String::isNotBlank)?.let { groups ->
                LessonSheetField(
                    if (groups.participantNameKeys().size > 1) "Совместно с группами" else "Группа",
                    groups,
                    onClick = if (owner.kind != ScheduleKind.GROUP) ({ onParticipantClick(ScheduleKind.GROUP) }) else null
                )
            }
            lesson.wholeGroupLabel(owner)?.let { LessonSheetField("Состав занятия", it) }
        }
    }
}

@Composable
private fun LessonSheetField(label: String, value: String, onClick: (() -> Unit)? = null) {
    val palette = MaterialTheme.colorScheme
    val modifier = if (onClick == null) Modifier else {
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClickLabel = "Открыть связанное расписание", onClick = onClick)
    }
    Column(modifier, verticalArrangement = Arrangement.Center) {
        Text(label, color = palette.onSurfaceVariant, style = KemsuText.Badge)
        Text(value, color = if (onClick == null) palette.onSurface else palette.primary, style = MaterialTheme.typography.labelMedium)
    }
}
