package ru.schedulekemsu.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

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
    Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
        ScheduleWeekDays(daysState, firstDay, selectedDay, onDaySelected)
        status()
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
    val visible = lessons.map(Lesson::number).toSet()
    val first = visible.min()
    val last = visible.max()
    val missingBefore = if (first in 2..24) (1 until first).toList() else emptyList()
    val missingBetween = if (last.toLong() - first < 24) (first..last).toList() else emptyList()
    val slotNumbers = slotTimes.keys.filter { it <= last }.toSet() + visible + missingBefore + missingBetween
    return slotNumbers.associateWith { number ->
        val actual = current.lessons.filter { it.number == number }.map(Lesson::time).filter(String::isNotBlank).distinct()
        actual.singleOrNull() ?: slotTimes[number].takeIf { actual.isEmpty() }
    }.toSortedMap()
}

@Composable
private fun DayAgenda(day: TimetableDay, academicWeek: ObservedAcademicWeek?, owner: Choice, onLessonClick: (Lesson) -> Unit) {
    val palette = MaterialTheme.colorScheme
    val slots = remember(day) { day.slots() }
    val grouped = remember(day) { day.lessons.groupBy(Lesson::number) }
    val firstLessonNumber = grouped.keys.minOrNull()
    val today = kemerovoDay()
    val nextSemesterUnavailable = day.data == null &&
        formatScheduleDay(today, "M").toInt() >= 9 &&
        formatScheduleDay(day.day, "yyyy").toInt() == formatScheduleDay(today, "yyyy").toInt() + 1 &&
        formatScheduleDay(day.day, "M").toInt() < 9
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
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
            day.data == null && !nextSemesterUnavailable -> Text("На выбранную дату расписание не загружено.")
            day.lessons.isEmpty() -> Column(
                Modifier.fillMaxWidth().padding(top = 68.dp, bottom = 40.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Image(
                    painterResource(R.drawable.schedule_empty),
                    contentDescription = null,
                    modifier = Modifier.widthIn(max = 192.dp).fillMaxWidth()
                )
                Text(
                    if (nextSemesterUnavailable) "Новый семестр" else "Нет пар",
                    Modifier.padding(horizontal = 16.dp, vertical = 12.dp).clearAndSetSemantics {
                        contentDescription = when {
                            nextSemesterUnavailable -> "Расписание на новый семестр пока недоступно"
                            day.data?.lessons.isNullOrEmpty() -> "Нет пар"
                            else -> "У выбранной подгруппы нет пар"
                        }
                    },
                    color = palette.onSurface,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.headlineLarge
                )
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
                for ((number, time) in slots) {
                    val lessons = grouped[number].orEmpty()
                    if (lessons.isEmpty()) {
                        KemsuCard(
                            Modifier.fillMaxWidth().heightIn(min = 39.dp),
                            containerColor = palette.surfaceContainerLow,
                            shape = KemsuShape.Compact,
                            contentPadding = PaddingValues(vertical = 7.dp),
                            verticalArrangement = Arrangement.Center
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                SlotTime(number, time, Modifier.width(KemsuDimensions.AgendaTimeWidth).padding(horizontal = 8.dp))
                                if (firstLessonNumber != null && number > firstLessonNumber) {
                                    Text("Окно", color = palette.onSurfaceVariant, style = KemsuText.Meta)
                                }
                            }
                        }
                    }
                    for (lesson in lessons) {
                        val lessonTime = lesson.time.takeIf(String::isNotBlank) ?: time
                        val progress = lessonProgressAt(day.day, lessonTime, now)
                        KemsuLessonCard(
                            type = lesson.lessonType,
                            progress = progress,
                            time = { SlotTime(number, lessonTime) },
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
private fun SlotTime(number: Int, time: String?, modifier: Modifier = Modifier) {
    val parts = time?.let(lessonTimeRange::matchEntire)
    Column(modifier) {
        Text(parts?.groupValues?.get(1) ?: time ?: "Пара $number", style = MaterialTheme.typography.labelLarge)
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
                    KemsuBadge(it, colors.roomContainer, colors.roomContent,
                        modifier = Modifier.widthIn(max = 136.dp), icon = KemsuIcon.Location)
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
