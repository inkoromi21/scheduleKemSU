package ru.schedulekemsu.app.room

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "directory_refresh")
internal data class DirectoryRefreshEntity(
    @PrimaryKey val catalog: String,
    @ColumnInfo(name = "completed_at") val completedAt: Long
)

@Entity(tableName = "university_schedule_failure", primaryKeys = ["kind", "owner_id", "period_key", "slice"])
internal data class ScheduleFailureEntity(
    val kind: String,
    @ColumnInfo(name = "owner_id") val ownerId: Int,
    @ColumnInfo(name = "period_key") val periodKey: String,
    val slice: String
)

@Entity(tableName = "university_sync_progress", primaryKeys = ["period_key", "task"])
internal data class SyncProgressEntity(
    @ColumnInfo(name = "period_key") val periodKey: String,
    val task: String,
    val result: String?
)

@Entity(tableName = "university_sync_state")
internal data class SyncStateEntity(
    @PrimaryKey val id: Int = 1,
    @ColumnInfo(name = "last_completed_at") val lastCompletedAt: Long?,
    @ColumnInfo(name = "run_key") val runKey: String?,
    @ColumnInfo(name = "period_key") val periodKey: String?,
    @ColumnInfo(name = "started_at") val startedAt: Long?
)
