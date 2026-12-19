package ru.schedulekemsu.app.room

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "institute")
internal data class InstituteEntity(@PrimaryKey val id: Int, val name: String?)

@Entity(
    tableName = "department",
    foreignKeys = [ForeignKey(InstituteEntity::class, ["id"], ["institute_id"])],
    indices = [Index("eios_id", unique = true), Index("institute_id")]
)
internal data class DepartmentEntity(
    @PrimaryKey @ColumnInfo(name = "local_id") val localId: Long,
    @ColumnInfo(name = "eios_id") val eiosId: Int?,
    val name: String,
    @ColumnInfo(name = "institute_id") val instituteId: Int?
)

@Entity(
    tableName = "program",
    foreignKeys = [ForeignKey(InstituteEntity::class, ["id"], ["institute_id"])],
    indices = [Index("eios_id", unique = true), Index("institute_id", "name", name = "program_name")]
)
internal data class ProgramEntity(
    @PrimaryKey @ColumnInfo(name = "local_id") val localId: Long,
    @ColumnInfo(name = "eios_id") val eiosId: Int?,
    val name: String,
    @ColumnInfo(name = "institute_id") val instituteId: Int?
)

// Keep v7's raw kind names, including non-schedule directory entries such as ROOM.
@Entity(
    tableName = "entity",
    primaryKeys = ["kind", "id"],
    indices = [Index("kind", "name_key", name = "entity_name")]
)
internal data class DirectoryEntryEntity(
    val kind: String,
    val id: Int,
    val name: String,
    @ColumnInfo(name = "name_key") val nameKey: String
)

@Entity(
    tableName = "study_group",
    foreignKeys = [
        ForeignKey(InstituteEntity::class, ["id"], ["institute_id"]),
        ForeignKey(ProgramEntity::class, ["local_id"], ["program_id"]),
        ForeignKey(DirectoryEntryEntity::class, ["kind", "id"], ["kind", "id"])
    ],
    indices = [Index("institute_id"), Index("program_id"), Index("kind", "id")]
)
internal data class StudyGroupEntity(
    @PrimaryKey val id: Int,
    @ColumnInfo(defaultValue = "'GROUP'") val kind: String = "GROUP",
    @ColumnInfo(name = "institute_id") val instituteId: Int?,
    @ColumnInfo(name = "program_id") val programId: Long?,
    val course: Int?,
    @ColumnInfo(name = "study_form") val studyForm: String?
)

@Entity(
    tableName = "teacher",
    foreignKeys = [
        ForeignKey(DepartmentEntity::class, ["local_id"], ["department_id"]),
        ForeignKey(DirectoryEntryEntity::class, ["kind", "id"], ["kind", "id"])
    ],
    indices = [Index("department_id"), Index("kind", "id")]
)
internal data class TeacherEntity(
    @PrimaryKey val id: Int,
    @ColumnInfo(defaultValue = "'TEACHER'") val kind: String = "TEACHER",
    @ColumnInfo(name = "department_id") val departmentId: Long?
)

@Entity(
    tableName = "subgroup",
    foreignKeys = [ForeignKey(StudyGroupEntity::class, ["id"], ["group_id"])],
    indices = [Index("group_id", "eios_id", unique = true), Index("group_id", "local_id", unique = true)]
)
internal data class SubgroupEntity(
    @PrimaryKey @ColumnInfo(name = "local_id") val localId: Long,
    @ColumnInfo(name = "group_id") val groupId: Int,
    @ColumnInfo(name = "eios_id") val eiosId: Int?,
    val name: String?
)
