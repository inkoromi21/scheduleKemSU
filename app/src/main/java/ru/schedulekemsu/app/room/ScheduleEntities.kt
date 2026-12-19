package ru.schedulekemsu.app.room

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "schedule",
    foreignKeys = [
        ForeignKey(AcademicPeriodEntity::class, ["key"], ["period_key"]),
        ForeignKey(DirectoryEntryEntity::class, ["kind", "id"], ["kind", "owner_id"])
    ],
    indices = [
        Index("kind", "owner_id", "period_key", "slice", unique = true),
        Index("period_key"),
        Index("kind", "owner_id", "received_at", name = "schedule_received",
            orders = [Index.Order.ASC, Index.Order.ASC, Index.Order.DESC])
    ]
)
internal data class ScheduleEntity(
    @PrimaryKey val id: Long,
    val kind: String,
    @ColumnInfo(name = "owner_id") val ownerId: Int,
    @ColumnInfo(name = "period_key") val periodKey: String,
    val slice: String,
    val parity: String?,
    @ColumnInfo(name = "anchor_day") val anchorDay: Int?,
    @ColumnInfo(name = "anchor_week") val anchorWeek: Int?,
    @ColumnInfo(name = "source_week_id") val sourceWeekId: Int?,
    @ColumnInfo(name = "received_at") val receivedAt: Long,
    @ColumnInfo(name = "saved_at") val savedAt: String
)

@Entity(
    tableName = "schedule_day",
    primaryKeys = ["schedule_id", "weekday"],
    foreignKeys = [ForeignKey(ScheduleEntity::class, ["id"], ["schedule_id"], onDelete = ForeignKey.CASCADE)]
)
internal data class ScheduleDayEntity(
    @ColumnInfo(name = "schedule_id") val scheduleId: Long,
    val weekday: Int,
    val name: String
)

@Entity(
    tableName = "lesson",
    foreignKeys = [
        ForeignKey(StudyGroupEntity::class, ["id"], ["group_id"]),
        ForeignKey(TeacherEntity::class, ["id"], ["teacher_id"]),
        ForeignKey(SubgroupEntity::class, ["group_id", "local_id"], ["group_id", "subgroup_id"])
    ],
    indices = [Index("merge_key", unique = true), Index("group_id", "subgroup_id"), Index("teacher_id")]
)
internal data class LessonEntity(
    @PrimaryKey val id: Long,
    @ColumnInfo(name = "merge_key") val mergeKey: String?,
    val number: Int,
    val time: String,
    val parity: String,
    val subject: String,
    val room: String?,
    @ColumnInfo(name = "lesson_type") val lessonType: String?,
    @ColumnInfo(name = "first_week") val firstWeek: Int?,
    @ColumnInfo(name = "last_week") val lastWeek: Int?,
    @ColumnInfo(name = "group_id") val groupId: Int?,
    @ColumnInfo(name = "teacher_id") val teacherId: Int?,
    @ColumnInfo(name = "subgroup_id") val subgroupId: Long?
)

@Entity(
    tableName = "schedule_lesson",
    primaryKeys = ["schedule_id", "weekday", "position"],
    foreignKeys = [
        ForeignKey(LessonEntity::class, ["id"], ["lesson_id"]),
        ForeignKey(ScheduleDayEntity::class, ["schedule_id", "weekday"], ["schedule_id", "weekday"],
            onDelete = ForeignKey.CASCADE)
    ],
    indices = [Index("lesson_id", name = "schedule_lesson_entry")]
)
internal data class ScheduleLessonEntity(
    @ColumnInfo(name = "schedule_id") val scheduleId: Long,
    val weekday: Int,
    val position: Int,
    @ColumnInfo(name = "lesson_id") val lessonId: Long,
    val details: String,
    @ColumnInfo(name = "teacher_name") val teacherName: String?,
    @ColumnInfo(name = "group_name") val groupName: String?,
    @ColumnInfo(name = "period_type") val periodType: String?,
    val audience: String?
)
