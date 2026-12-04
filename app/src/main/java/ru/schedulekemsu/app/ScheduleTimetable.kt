package ru.schedulekemsu.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

internal val scheduleWeekdays = listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс")

private data class TimetableDay(
    val day: Int,
    val data: ScheduleDayData?,
    val lessons: List<Lesson>,
    val showParity: Boolean
)

private data class LessonDetails(val day: TimetableDay, val lesson: Lesson)

private fun TimeTable.presentationDay(day: Int, period: AcademicPeriod?, subgroup: Int?): TimetableDay {
    val table = tableOn(day, period)
    val data = table?.dayInPeriod(day)
    val lessons = data?.lessons.orEmpty().filter { subgroup == null || it.audience.includesSubgroup(subgroup) != false }
    val slice = data?.snapshot
    return TimetableDay(
        day, data, lessons,
        slice?.week == null && slice?.referenceWeek == null
    )
}

@Composable
internal fun ScheduleTimetable(
    schedule: TimeTable,
    activePeriod: AcademicPeriod?,
    selectedDay: Int,
    onDaySelected: (Int) -> Unit,
    pager: PagerState,
    anchorMonday: Int,
    centerPage: Int,
    selectedSubgroup: Int?,
    status: @Composable () -> Unit,
    onParticipantClick: (Lesson, Int, ScheduleKind) -> Unit
) {
    val selected = remember(schedule, selectedDay, activePeriod, selectedSubgroup) {
        schedule.presentationDay(selectedDay, activePeriod, selectedSubgroup)
    }
    var details by remember(schedule.choice, selectedSubgroup) { mutableStateOf<LessonDetails?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
        ScheduleWeekDays(pager, anchorMonday, centerPage, selectedDay, onDaySelected)
        status()
        DayAgenda(selected, schedule.choice) { lesson -> details = LessonDetails(selected, lesson) }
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
    pager: PagerState,
    anchorMonday: Int,
    centerPage: Int,
    selectedDay: Int,
    onDaySelected: (Int) -> Unit
) {
    val today = kemerovoDay()
    HorizontalPager(state = pager, modifier = Modifier.fillMaxWidth(), pageSpacing = 6.dp) { page ->
        val monday = anchorMonday + (page - centerPage) * 7
        Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((offset, label) in scheduleWeekdays.withIndex()) {
                val day = monday + offset
                KemsuDayTile(
                    label, formatScheduleDay(day, "d"), day == selectedDay, day == today,
                    { onDaySelected(day) },
                    Modifier.weight(1f).semantics {
                        val date = formatScheduleDay(day, "EEEE, d MMMM")
                        contentDescription = if (day == today) "Сегодня, $date" else date
                    }
                )
            }
        }
    }
}

// Older normalized snapshots can omit the slot catalogue. Use their actual lesson times
// and leave a missing slot's time blank when neither source supplies it.
private fun TimetableDay.slots(): Map<Int, String?> {
    if (lessons.isEmpty()) return emptyMap()
    val current = data ?: return emptyMap()
    val snapshot = current.snapshot
    val result = snapshot.body["result"] as? JsonObject
    val rawSlots: List<JsonElement>? = when (snapshot.kind) {
        ScheduleKind.GROUP -> result?.get("CoupleList") as? JsonArray
        ScheduleKind.ROOM -> snapshot.body["coupleList"] as? JsonArray
        ScheduleKind.TEACHER -> {
            val days = result?.get("prepScheduleTable") as? JsonArray
            val record = days?.filterIsInstance<JsonObject>()?.firstOrNull {
                val weekday = it["weekDay"] as? JsonObject
                (weekday?.get("DayNum") as? JsonPrimitive)?.intOrNull == weekdayIndex(day) + 1
            }
            val slots = record?.get("ceilList") as? JsonArray
            slots?.filterIsInstance<JsonObject>()?.mapNotNull { it["couple"] as? JsonObject }
        }
    }
    val slotTimes = rawSlots.orEmpty().filterIsInstance<JsonObject>().mapNotNull { slot ->
        val number = (slot["Num"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
        val time = (slot["Description"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        number to time
    }.toMap()
    val visible = lessons.groupBy(Lesson::number)
    val first = visible.keys.min()
    val last = visible.keys.max()
    val missingBetween = if (last.toLong() - first < 24) (first..last).toList() else emptyList()
    return (slotTimes.keys + visible.keys + missingBetween).associateWith { number ->
        val actual = current.lessons.filter { it.number == number }.map(Lesson::time).filter(String::isNotBlank).distinct()
        actual.singleOrNull() ?: slotTimes[number].takeIf { actual.isEmpty() }
    }.toSortedMap()
}

@Composable
private fun DayAgenda(day: TimetableDay, owner: Choice, onLessonClick: (Lesson) -> Unit) {
    val palette = MaterialTheme.colorScheme
    val slots = remember(day) { day.slots() }
    val grouped = remember(day) { day.lessons.groupBy(Lesson::number) }
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                formatScheduleDay(day.day, "EEEE, d MMMM").replaceFirstChar { it.uppercase() },
                Modifier.weight(1f).semantics { heading() },
                style = KemsuText.DayHeading
            )
            if (day.data != null) {
                val count = day.lessons.size
                val noun = when {
                    count % 100 in 11..14 -> "занятий"
                    count % 10 == 1 -> "занятие"
                    count % 10 in 2..4 -> "занятия"
                    else -> "занятий"
                }
                Text("$count $noun", color = palette.onSurfaceVariant, style = KemsuText.Badge)
            }
        }
        when {
            day.data == null -> Text("На выбранную дату расписание не загружено.")
            day.data.lessons.isEmpty() -> Text("Пар нет.")
            day.lessons.isEmpty() -> Text("Для выбранной подгруппы пар нет.")
            else -> for ((number, time) in slots) {
                val lessons = grouped[number].orEmpty()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                    SlotTime(number, time, Modifier.width(KemsuDimensions.AgendaTimeWidth).padding(end = 4.dp, top = 8.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        if (lessons.isEmpty()) {
                            KemsuCard(
                                Modifier.fillMaxWidth().heightIn(min = 39.dp),
                                containerColor = palette.surfaceContainerLow,
                                shape = KemsuShape.Compact,
                                contentPadding = PaddingValues(horizontal = 13.dp, vertical = 7.dp),
                                verticalArrangement = Arrangement.Center
                            ) {
                                Text("Окно", color = palette.onSurfaceVariant, style = KemsuText.Meta)
                            }
                        }
                        for (lesson in lessons) {
                            KemsuLessonCard(
                                lesson.lessonType,
                                Modifier.fillMaxWidth().clip(KemsuShape.Card)
                                    .clickable(role = Role.Button, onClickLabel = "Подробности занятия") { onLessonClick(lesson) }
                            ) {
                                LessonSummary(lesson, owner, day, showTime = time == null)
                            }
                        }
                    }
                }
            }
        }
    }
}

private val timeRange = Regex("^\\s*(\\d{1,2}:\\d{2})\\s*[-–—−]\\s*(\\d{1,2}:\\d{2})\\s*$")

@Composable
private fun SlotTime(number: Int, time: String?, modifier: Modifier) {
    val parts = time?.let(timeRange::matchEntire)
    Column(modifier) {
        Text(parts?.groupValues?.get(1) ?: time ?: "Пара $number", style = MaterialTheme.typography.labelMedium)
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
private fun LessonSummary(lesson: Lesson, owner: Choice, day: TimetableDay, showTime: Boolean) {
    val palette = MaterialTheme.colorScheme
    val meta = KemsuText.Meta
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        lesson.lessonType?.takeIf(String::isNotBlank)?.let { type ->
            KemsuLessonBadge(type, Modifier.padding(bottom = 3.dp))
        }
        Text(lesson.subject, style = KemsuText.LessonTitle)
        lesson.room?.let { Text(it, color = palette.primary, style = KemsuText.Room) }
        lesson.teacherLabel(owner)?.let { Text(it, color = palette.onSurfaceVariant, style = meta) }
        lesson.groupName?.takeIf(String::isNotBlank)?.let { Text(it, color = palette.onSurfaceVariant, style = meta) }
        lesson.wholeGroupLabel(owner)?.let { Text(it, color = palette.onSurfaceVariant, style = meta) }
        lesson.periodType?.let { Text(it, color = palette.onSurfaceVariant, style = meta) }
        if (lesson.lessonType == null && lesson.periodType == null && lesson.teacherName == null &&
            lesson.groupName == null && lesson.details.isNotBlank()
        ) {
            Text(lesson.details, color = palette.onSurfaceVariant, style = meta)
        }
        if (day.showParity && lesson.week != Week.BOTH) {
            Text(if (lesson.week == Week.EVEN) "Чётная неделя" else "Нечётная неделя", color = palette.onSurfaceVariant, style = meta)
        }
        if (showTime && lesson.time.isNotBlank()) Text(lesson.time, color = palette.onSurfaceVariant, style = meta)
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
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    lesson.lessonType?.takeIf(String::isNotBlank)?.let { KemsuLessonBadge(it) }
                }
                KemsuIconButton(KemsuIcon.Close, "Закрыть подробности", close, compact = true)
            }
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
            LessonSheetField("Аудитория", lesson.room ?: "Не указана")
            val teachers = lesson.teacherLabel(owner)
            LessonSheetField(
                if (teachers?.participantNameKeys().orEmpty().size > 1) "Преподаватели" else "Преподаватель",
                teachers ?: "Не указан",
                onClick = if (owner.kind != ScheduleKind.TEACHER && !lesson.teacherName.isNullOrBlank()) {
                    { onParticipantClick(ScheduleKind.TEACHER) }
                } else null
            )
            lesson.groupName?.takeIf(String::isNotBlank)?.let { groups ->
                // Preserve the server's participant label. Parallel rows are independent lessons.
                LessonSheetField(
                    if (groups.participantNameKeys().size > 1) "Совместно с группами" else "Группа",
                    groups,
                    onClick = if (owner.kind != ScheduleKind.GROUP) ({ onParticipantClick(ScheduleKind.GROUP) }) else null
                )
            }
            lesson.wholeGroupLabel(owner)?.let { LessonSheetField("Состав занятия", it) }
            KemsuButton("Закрыть", close, Modifier.fillMaxWidth(), secondary = true)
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
