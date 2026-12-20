package ru.schedulekemsu.app.ui.schedule

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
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
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.Lesson
import ru.schedulekemsu.app.LessonAudience
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.ObservedAcademicWeek
import ru.schedulekemsu.app.R
import ru.schedulekemsu.app.ScheduleDayData
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.Week
import ru.schedulekemsu.app.abbreviatedTeacherName
import ru.schedulekemsu.app.academicWeekOn
import ru.schedulekemsu.app.agendaSlotTimes
import ru.schedulekemsu.app.dayDataOn
import ru.schedulekemsu.app.formatScheduleDay
import ru.schedulekemsu.app.isNamedSportsHall
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.lessonProgressAt
import ru.schedulekemsu.app.lessonSubjectLabel
import ru.schedulekemsu.app.lessonTimeRange
import ru.schedulekemsu.app.mergeTeacherDayLessons
import ru.schedulekemsu.app.participantNames
import ru.schedulekemsu.app.roomBadgeLabel
import ru.schedulekemsu.app.weekdayIndex
import ru.schedulekemsu.app.withSpacedInitials
import ru.schedulekemsu.app.ui.design.AgendaBadgeRow
import ru.schedulekemsu.app.ui.design.KemsuBadge
import ru.schedulekemsu.app.ui.design.agendaTimeColumnWidth
import ru.schedulekemsu.app.ui.design.KemsuButton
import ru.schedulekemsu.app.ui.design.KemsuCard
import ru.schedulekemsu.app.ui.design.KemsuDayTile
import ru.schedulekemsu.app.ui.design.KemsuDimensions
import ru.schedulekemsu.app.ui.design.KemsuIcon
import ru.schedulekemsu.app.ui.design.KemsuLessonBadge
import ru.schedulekemsu.app.ui.design.KemsuLessonCard
import ru.schedulekemsu.app.ui.design.KemsuLineIcon
import ru.schedulekemsu.app.ui.design.KemsuShape
import ru.schedulekemsu.app.ui.design.KemsuShimmer
import ru.schedulekemsu.app.ui.design.KemsuSkeleton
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

private fun TimeTable.presentationDay(day: Int, calendar: LocalAcademicCalendar, subgroup: Int?): TimetableDay {
    val data = dayDataOn(day, calendar)
    val lessons = data?.lessons.orEmpty().filter { subgroup == null || it.audience.includesSubgroup(subgroup) != false }
    return TimetableDay(
        day, data,
        if (choice.kind == ScheduleKind.TEACHER) lessons.mergeTeacherDayLessons(data?.weekNumber, data?.parity) else lessons
    )
}

@Composable
internal fun ScheduleTimetable(
    schedule: TimeTable,
    calendar: LocalAcademicCalendar,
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
    refreshFailed: Boolean = false,
    onParticipantClick: (String, Int, ScheduleKind) -> Unit
) {
    val selected = remember(schedule, selectedDay, calendar, selectedSubgroup, failed) {
        schedule.presentationDay(selectedDay, calendar, selectedSubgroup).copy(failed = failed)
    }
    val academicWeek = remember(schedule, selectedDay, calendar) {
        schedule.academicWeekOn(selectedDay, calendar)
    }
    Column(modifier) {
        header()
        Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.RowGap)) {
            ScheduleWeekDays(daysState, firstDay, selectedDay, onDaySelected)
            status()
        }
        DayAgenda(selected, schedule.choice, academicWeek, refreshFailed, onRetry) { name, kind ->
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
    val daysPerWeek = scheduleWeekdays.size
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Distribute pixel rounding across the week so the last tile fits.
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val minTile = maxOf(
            measurer.measure("88", KemsuText.DayNumber).size.width,
            scheduleWeekdays.maxOf { measurer.measure(it, KemsuText.Weekday).size.width }
        )
        // Reduce the gap before allowing the existing LazyRow to scroll a wider week.
        val gapPx = ((constraints.maxWidth - minTile * daysPerWeek) / (daysPerWeek - 1))
            .coerceIn(0, with(density) { KemsuDimensions.DateGap.roundToPx() })
        val gap = with(density) { gapPx.toDp() }
        val available = constraints.maxWidth - gapPx * (daysPerWeek - 1)
        val widths = List(daysPerWeek) { index ->
            val pixels = available / daysPerWeek + if (index < available % daysPerWeek) 1 else 0
            with(density) { pixels.coerceAtLeast(minTile).toDp() }
        }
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
                    Modifier.width(widths[index % daysPerWeek]).semantics {
                        val date = formatScheduleDay(day, "EEEE, d MMMM")
                        contentDescription = if (day == today) "Сегодня, $date" else date
                    }
                )
            }
        }
    }
}

internal fun academicWeekLabel(academicWeek: ObservedAcademicWeek?): String? {
    val parity = when (academicWeek?.parity) {
        Week.EVEN -> "чётная"
        Week.ODD -> "нечётная"
        else -> null
    }
    return academicWeek?.number?.takeIf { it > 0 }?.let { number ->
        val weekParity = parity ?: if (number % 2 == 0) "чётная" else "нечётная"
        "$number-я неделя · $weekParity"
    }
}

@Composable
internal fun ScheduleDayHeading(
    day: Int,
    academicWeek: ObservedAcademicWeek?,
    weekLoading: Boolean = false
) {
    val palette = MaterialTheme.colorScheme
    Text(
        formatScheduleDay(day, "EEEE, d MMMM").replaceFirstChar { it.uppercase() },
        Modifier.fillMaxWidth().padding(top = KemsuDimensions.DateHeadingTop).semantics { heading() },
        color = palette.onBackground,
        style = KemsuText.DayHeading
    )
    val weekLabel = academicWeekLabel(academicWeek)
    when {
        weekLabel != null -> Text(
            weekLabel,
            Modifier.fillMaxWidth().padding(
                top = KemsuDimensions.WeekLabelGap, bottom = KemsuDimensions.DateHeadingBottom
            ),
            color = palette.onSurfaceVariant,
            style = KemsuText.Meta
        )
        weekLoading -> KemsuShimmer {
            val density = LocalDensity.current
            KemsuSkeleton(
                Modifier.padding(
                    top = KemsuDimensions.WeekLabelGap, bottom = KemsuDimensions.DateHeadingBottom
                ).fillMaxWidth(0.42f).height(with(density) { KemsuText.Meta.lineHeight.toDp() })
            )
        }
        else -> Text(
            "Нет данных о неделе",
            Modifier.fillMaxWidth().padding(
                top = KemsuDimensions.WeekLabelGap, bottom = KemsuDimensions.DateHeadingBottom
            ),
            color = palette.onSurfaceVariant,
            style = KemsuText.Meta
        )
    }
}

@Composable
private fun ColumnScope.DayAgenda(
    day: TimetableDay,
    owner: Choice,
    academicWeek: ObservedAcademicWeek?,
    refreshFailed: Boolean,
    onRetry: () -> Unit,
    onParticipantClick: (String, ScheduleKind) -> Unit
) {
    val palette = MaterialTheme.colorScheme
    val grouped = remember(day) { day.lessons.groupBy(Lesson::number) }
    val data = day.data
    val slots = remember(day) { data?.agendaSlotTimes(day.day, grouped.keys).orEmpty() }
    ScheduleDayHeading(day.day, academicWeek)
    when {
        data == null && day.failed -> {
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(KemsuDimensions.RowGap)
            ) {
                Text("Не удалось загрузить расписание на эту дату.", color = palette.error, style = KemsuText.Body)
                KemsuButton("Повторить загрузку", onRetry, secondary = true)
            }
        }
        data == null -> {
            Text("Расписание на выбранную дату недоступно.", color = palette.onSurfaceVariant)
        }
        day.lessons.isEmpty() && (day.failed || refreshFailed) -> {
            Text(
                if (day.failed) "Не удалось загрузить расписание на эту дату."
                else "В сохранённом расписании занятий нет.",
                color = if (day.failed) palette.error else LocalKemsuColors.current.warning
            )
        }
        day.lessons.isEmpty() -> {
            // Split the space left below the day heading without shrinking the illustration.
            Spacer(Modifier.weight(1f))
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(KemsuDimensions.EmptyArtGap)
            ) {
                Image(
                    painterResource(R.drawable.schedule_empty),
                    contentDescription = null,
                    modifier = Modifier.widthIn(max = KemsuDimensions.EmptyArtWidth).fillMaxWidth()
                        .aspectRatio(200f / 177f)
                )
                Text(
                    "Нет занятий",
                    Modifier.padding(horizontal = KemsuDimensions.ScreenInset).clearAndSetSemantics {
                        contentDescription = when {
                            data.lessons.isEmpty() -> "Нет занятий"
                            else -> "У выбранной подгруппы нет занятий"
                        }
                    },
                    color = palette.onSurface,
                    textAlign = TextAlign.Center,
                    style = KemsuText.EmptyDay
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
                Modifier.padding(bottom = KemsuDimensions.SectionGap),
                verticalArrangement = Arrangement.spacedBy(KemsuDimensions.AgendaCardGap)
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
    val timeWidth = agendaTimeColumnWidth(LocalDensity.current.fontScale)
    val timeStartInset = (KemsuDimensions.Border + KemsuDimensions.AgendaInset - KemsuDimensions.FreeInset)
        .coerceAtLeast(0.dp)
    KemsuCard(
        Modifier.fillMaxWidth().heightIn(min = KemsuDimensions.FreeHeight),
        containerColor = palette.surfaceContainerLow,
        shape = KemsuShape.Field,
        contentPadding = PaddingValues(
            vertical = KemsuDimensions.FreeVerticalInset, horizontal = KemsuDimensions.FreeInset
        ),
        verticalArrangement = Arrangement.Center
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = timeStartInset),
            horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.width(timeWidth), contentAlignment = Alignment.Center) {
                if (time != null) SlotTime(time, free = true)
            }
            Text("Окно", style = KemsuText.Meta, color = palette.onSurfaceVariant)
            if (time == null) {
                Text(
                    "Время не указано",
                    Modifier.weight(1f),
                    style = KemsuText.Meta,
                    color = palette.onSurfaceVariant,
                    textAlign = TextAlign.End
                )
            }
        }
    }
}

@Composable
private fun SlotTime(time: String, modifier: Modifier = Modifier, free: Boolean = false) {
    val parts = lessonTimeRange.matchEntire(time)
    Column(
        modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (free) 0.dp else KemsuDimensions.AgendaTimeGap)
    ) {
        Text(
            parts?.groupValues?.get(1) ?: time,
            style = if (free) KemsuText.FreeTime else KemsuText.AgendaTime,
            textAlign = TextAlign.Center
        )
        parts?.let {
            Text(
                it.groupValues[2],
                style = KemsuText.AgendaMeta,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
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
    val type = lesson.lessonType?.takeIf(String::isNotBlank)
    val room = lesson.room?.trim()?.takeIf(String::isNotBlank)
    val badge = room?.let(::roomBadgeLabel)
    AgendaBadgeRow(
        type = if (type == null) null else { { KemsuLessonBadge(type) } },
        room = if (badge == null) null else {
            { KemsuBadge(badge, colors.roomContainer, colors.roomContent, icon = KemsuIcon.Location) }
        }
    )
    Text(
        lessonSubjectLabel(lesson.subject),
        modifier = Modifier.padding(vertical = KemsuDimensions.AgendaTitleGap),
        color = colors.ink,
        style = KemsuText.AgendaTitle
    )
    Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.AgendaMetaGap)) {
        if (room != null && badge != room && !isNamedSportsHall(room)) {
            Text(room, color = palette.onSurfaceVariant, style = meta)
        }
        lesson.teacherLabel(owner)?.let { displayName ->
            val sourceName = lesson.teacherName?.takeIf(String::isNotBlank)
                ?: owner.name.takeIf { owner.kind == ScheduleKind.TEACHER }
            Row(horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.SmallGap)) {
                val iconTop = with(LocalDensity.current) {
                    ((meta.lineHeight.toDp() - KemsuDimensions.LessonIcon) / 2).coerceAtLeast(0.dp)
                }
                KemsuLineIcon(
                    KemsuIcon.Profile, Modifier.padding(top = iconTop).size(KemsuDimensions.LessonIcon),
                    palette.onSurfaceVariant
                )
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
        style = SpanStyle(color = LocalKemsuColors.current.link),
        focusedStyle = SpanStyle(textDecoration = TextDecoration.Underline),
        pressedStyle = SpanStyle(textDecoration = TextDecoration.Underline)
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
