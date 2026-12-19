package ru.schedulekemsu.app.room

// Frozen from the 8.json export. Keep the migration independent of future Entity definitions.
// Parent tables precede their children. Unchanged tables only need source verification.
internal val tablesV8 = linkedMapOf(
    "institute" to """
        CREATE TABLE institute (
            id INTEGER NOT NULL,
            name TEXT,
            PRIMARY KEY(id)
        )
    """.trimIndent(),
    "department" to """
        CREATE TABLE department (
            local_id INTEGER NOT NULL,
            eios_id INTEGER,
            name TEXT NOT NULL,
            institute_id INTEGER,
            PRIMARY KEY(local_id),
            FOREIGN KEY(institute_id) REFERENCES institute(id) ON UPDATE NO ACTION ON DELETE NO ACTION
        )
    """.trimIndent(),
    "program" to """
        CREATE TABLE program (
            local_id INTEGER NOT NULL,
            eios_id INTEGER,
            name TEXT NOT NULL,
            institute_id INTEGER,
            PRIMARY KEY(local_id),
            FOREIGN KEY(institute_id) REFERENCES institute(id) ON UPDATE NO ACTION ON DELETE NO ACTION
        )
    """.trimIndent(),
    "entity" to null,
    "study_group" to """
        CREATE TABLE study_group (
            id INTEGER NOT NULL,
            kind TEXT NOT NULL DEFAULT 'GROUP',
            institute_id INTEGER,
            program_id INTEGER,
            course INTEGER,
            study_form TEXT,
            PRIMARY KEY(id),
            FOREIGN KEY(institute_id) REFERENCES institute(id) ON UPDATE NO ACTION ON DELETE NO ACTION ,
            FOREIGN KEY(program_id) REFERENCES program(local_id) ON UPDATE NO ACTION ON DELETE NO ACTION ,
            FOREIGN KEY(kind, id) REFERENCES entity(kind, id) ON UPDATE NO ACTION ON DELETE NO ACTION
        )
    """.trimIndent(),
    "teacher" to """
        CREATE TABLE teacher (
            id INTEGER NOT NULL,
            kind TEXT NOT NULL DEFAULT 'TEACHER',
            department_id INTEGER,
            PRIMARY KEY(id),
            FOREIGN KEY(department_id) REFERENCES department(local_id) ON UPDATE NO ACTION ON DELETE NO ACTION ,
            FOREIGN KEY(kind, id) REFERENCES entity(kind, id) ON UPDATE NO ACTION ON DELETE NO ACTION
        )
    """.trimIndent(),
    "subgroup" to """
        CREATE TABLE subgroup (
            local_id INTEGER NOT NULL,
            group_id INTEGER NOT NULL,
            eios_id INTEGER,
            name TEXT,
            PRIMARY KEY(local_id),
            FOREIGN KEY(group_id) REFERENCES study_group(id) ON UPDATE NO ACTION ON DELETE NO ACTION
        )
    """.trimIndent(),
    "academic_period" to """
        CREATE TABLE academic_period (
            key TEXT NOT NULL,
            semester_id INTEGER,
            first_day INTEGER,
            last_day INTEGER,
            PRIMARY KEY(key)
        )
    """.trimIndent(),
    "academic_week" to """
        CREATE TABLE academic_week (
            period_key TEXT NOT NULL,
            number INTEGER NOT NULL,
            eios_id INTEGER,
            PRIMARY KEY(period_key, number),
            FOREIGN KEY(period_key) REFERENCES academic_period(key) ON UPDATE NO ACTION ON DELETE NO ACTION
        )
    """.trimIndent(),
    "observed_academic_week" to """
        CREATE TABLE observed_academic_week (
            day INTEGER NOT NULL,
            number INTEGER,
            parity TEXT,
            PRIMARY KEY(day)
        )
    """.trimIndent(),
    "observed_academic_period" to """
        CREATE TABLE observed_academic_period (
            id INTEGER NOT NULL,
            period_key TEXT NOT NULL,
            observed_day INTEGER NOT NULL,
            first_day INTEGER NOT NULL,
            last_day INTEGER NOT NULL,
            PRIMARY KEY(id)
        )
    """.trimIndent(),
    "schedule" to """
        CREATE TABLE schedule (
            id INTEGER NOT NULL,
            kind TEXT NOT NULL,
            owner_id INTEGER NOT NULL,
            period_key TEXT NOT NULL,
            slice TEXT NOT NULL,
            parity TEXT,
            anchor_day INTEGER,
            anchor_week INTEGER,
            source_week_id INTEGER,
            received_at INTEGER NOT NULL,
            saved_at TEXT NOT NULL,
            PRIMARY KEY(id),
            FOREIGN KEY(period_key) REFERENCES academic_period(key) ON UPDATE NO ACTION ON DELETE NO ACTION ,
            FOREIGN KEY(kind, owner_id) REFERENCES entity(kind, id) ON UPDATE NO ACTION ON DELETE NO ACTION
        )
    """.trimIndent(),
    "schedule_day" to """
        CREATE TABLE schedule_day (
            schedule_id INTEGER NOT NULL,
            weekday INTEGER NOT NULL,
            name TEXT NOT NULL,
            PRIMARY KEY(schedule_id, weekday),
            FOREIGN KEY(schedule_id) REFERENCES schedule(id) ON UPDATE NO ACTION ON DELETE CASCADE
        )
    """.trimIndent(),
    "lesson" to """
        CREATE TABLE lesson (
            id INTEGER NOT NULL,
            merge_key TEXT,
            number INTEGER NOT NULL,
            time TEXT NOT NULL,
            parity TEXT NOT NULL,
            subject TEXT NOT NULL,
            room TEXT,
            lesson_type TEXT,
            first_week INTEGER,
            last_week INTEGER,
            group_id INTEGER,
            teacher_id INTEGER,
            subgroup_id INTEGER,
            PRIMARY KEY(id),
            FOREIGN KEY(group_id) REFERENCES study_group(id) ON UPDATE NO ACTION ON DELETE NO ACTION ,
            FOREIGN KEY(teacher_id) REFERENCES teacher(id) ON UPDATE NO ACTION ON DELETE NO ACTION ,
            FOREIGN KEY(group_id, subgroup_id) REFERENCES subgroup(group_id, local_id) ON UPDATE NO ACTION ON DELETE NO ACTION
        )
    """.trimIndent(),
    "schedule_lesson" to """
        CREATE TABLE schedule_lesson (
            schedule_id INTEGER NOT NULL,
            weekday INTEGER NOT NULL,
            position INTEGER NOT NULL,
            lesson_id INTEGER NOT NULL,
            details TEXT NOT NULL,
            teacher_name TEXT,
            group_name TEXT,
            period_type TEXT,
            audience TEXT,
            PRIMARY KEY(schedule_id, weekday, position),
            FOREIGN KEY(lesson_id) REFERENCES lesson(id) ON UPDATE NO ACTION ON DELETE NO ACTION ,
            FOREIGN KEY(schedule_id, weekday) REFERENCES schedule_day(schedule_id, weekday) ON UPDATE NO ACTION ON DELETE CASCADE
        )
    """.trimIndent(),
    "directory_refresh" to """
        CREATE TABLE directory_refresh (
            catalog TEXT NOT NULL,
            completed_at INTEGER NOT NULL,
            PRIMARY KEY(catalog)
        )
    """.trimIndent(),
    "university_schedule_failure" to null,
    "university_sync_progress" to null,
    "university_sync_state" to """
        CREATE TABLE university_sync_state (
            id INTEGER NOT NULL,
            last_completed_at INTEGER,
            run_key TEXT,
            period_key TEXT,
            started_at INTEGER,
            PRIMARY KEY(id)
        )
    """.trimIndent(),
)

internal val indicesV8 = listOf(
    "CREATE UNIQUE INDEX index_department_eios_id ON department (eios_id)",
    "CREATE INDEX index_department_institute_id ON department (institute_id)",
    "CREATE UNIQUE INDEX index_program_eios_id ON program (eios_id)",
    "CREATE INDEX program_name ON program (institute_id, name)",
    "CREATE INDEX index_study_group_institute_id ON study_group (institute_id)",
    "CREATE INDEX index_study_group_program_id ON study_group (program_id)",
    "CREATE INDEX index_study_group_kind_id ON study_group (kind, id)",
    "CREATE INDEX index_teacher_department_id ON teacher (department_id)",
    "CREATE INDEX index_teacher_kind_id ON teacher (kind, id)",
    "CREATE UNIQUE INDEX index_subgroup_group_id_eios_id ON subgroup (group_id, eios_id)",
    "CREATE UNIQUE INDEX index_subgroup_group_id_local_id ON subgroup (group_id, local_id)",
    "CREATE UNIQUE INDEX index_academic_week_period_key_eios_id ON academic_week (period_key, eios_id)",
    "CREATE UNIQUE INDEX index_schedule_kind_owner_id_period_key_slice ON schedule (kind, owner_id, period_key, slice)",
    "CREATE INDEX index_schedule_period_key ON schedule (period_key)",
    "CREATE INDEX schedule_received ON schedule (kind ASC, owner_id ASC, received_at DESC)",
    "CREATE UNIQUE INDEX index_lesson_merge_key ON lesson (merge_key)",
    "CREATE INDEX index_lesson_group_id_subgroup_id ON lesson (group_id, subgroup_id)",
    "CREATE INDEX index_lesson_teacher_id ON lesson (teacher_id)",
    "CREATE INDEX schedule_lesson_entry ON schedule_lesson (lesson_id)",
)
