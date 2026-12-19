package ru.schedulekemsu.app.room

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

// Days retain the integer day scale used by the v7 calendar, independent of the device zone.
@Entity(tableName = "academic_period")
internal data class AcademicPeriodEntity(
    @PrimaryKey val key: String,
    @ColumnInfo(name = "semester_id") val semesterId: Int?,
    @ColumnInfo(name = "first_day") val firstDay: Int?,
    @ColumnInfo(name = "last_day") val lastDay: Int?
)

@Entity(
    tableName = "academic_week",
    primaryKeys = ["period_key", "number"],
    foreignKeys = [ForeignKey(AcademicPeriodEntity::class, ["key"], ["period_key"])],
    indices = [Index("period_key", "eios_id", unique = true)]
)
internal data class AcademicWeekEntity(
    @ColumnInfo(name = "period_key") val periodKey: String,
    val number: Int,
    @ColumnInfo(name = "eios_id") val eiosId: Int?
)

@Entity(tableName = "observed_academic_week")
internal data class ObservedWeekEntity(@PrimaryKey val day: Int, val number: Int?, val parity: String?)

@Entity(tableName = "observed_academic_period")
internal data class ObservedPeriodEntity(
    @PrimaryKey val id: Int = 1,
    @ColumnInfo(name = "period_key") val periodKey: String,
    @ColumnInfo(name = "observed_day") val observedDay: Int,
    @ColumnInfo(name = "first_day") val firstDay: Int,
    @ColumnInfo(name = "last_day") val lastDay: Int
)
