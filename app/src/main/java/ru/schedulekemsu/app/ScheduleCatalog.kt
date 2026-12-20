package ru.schedulekemsu.app

import kotlinx.serialization.Serializable

internal enum class Catalog(val method: String, val list: String, val id: String, val label: String, val kind: ScheduleKind?) {
    OWN("currentGroupList", "currentGroupList", "groupId", "groupName", ScheduleKind.GROUP),
    FACULTIES("facultyList", "result", "Id", "Faculty", null),
    GROUPS("groupList", "result", "Id", "GroupName", ScheduleKind.GROUP),
    TEACHERS("teacherList", "teacherList", "prepId", "fio", ScheduleKind.TEACHER),
    ROOMS("scheduleAuditorList", "auditorList", "auditoryId", "auditoryName", ScheduleKind.ROOM)
}

@Serializable
internal data class OwnGroup(
    val id: Int,
    val name: String,
    val instituteId: Int?,
    val instituteName: String?,
    val studyYear: Int?,
    val semesterId: Int?
)

internal data class CatalogEntry(
    val choice: Choice,
    val programName: String?,
    val studyForm: String?,
    val course: Int? = null,
    val programId: Int? = null,
    val department: UniversityDepartment? = null
)

internal data class UniversityDepartment(val id: Int?, val name: String, val instituteId: Int?)
