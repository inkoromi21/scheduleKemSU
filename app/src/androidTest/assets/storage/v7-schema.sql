CREATE TABLE institute (id INTEGER PRIMARY KEY, name TEXT);

CREATE TABLE department (
    local_id INTEGER PRIMARY KEY, eios_id INTEGER UNIQUE, name TEXT NOT NULL,
    institute_id INTEGER REFERENCES institute(id)
);

CREATE TABLE program (
    local_id INTEGER PRIMARY KEY, eios_id INTEGER UNIQUE, name TEXT NOT NULL,
    institute_id INTEGER REFERENCES institute(id)
);

CREATE INDEX program_name ON program(institute_id, name);

CREATE TABLE entity (
    kind TEXT NOT NULL, id INTEGER NOT NULL, name TEXT NOT NULL, name_key TEXT NOT NULL,
    PRIMARY KEY(kind, id)
);

CREATE INDEX entity_name ON entity(kind, name_key);

CREATE TABLE study_group (
    id INTEGER PRIMARY KEY, kind TEXT NOT NULL DEFAULT 'GROUP' CHECK(kind = 'GROUP'),
    institute_id INTEGER REFERENCES institute(id), program_id INTEGER REFERENCES program(local_id),
    course INTEGER CHECK(course > 0), study_form TEXT,
    FOREIGN KEY(kind, id) REFERENCES entity(kind, id)
);

CREATE TABLE teacher (
    id INTEGER PRIMARY KEY, kind TEXT NOT NULL DEFAULT 'TEACHER' CHECK(kind = 'TEACHER'),
    department_id INTEGER REFERENCES department(local_id),
    FOREIGN KEY(kind, id) REFERENCES entity(kind, id)
);

CREATE TABLE subgroup (
    local_id INTEGER PRIMARY KEY, group_id INTEGER NOT NULL REFERENCES study_group(id),
    eios_id INTEGER, name TEXT, UNIQUE(group_id, eios_id), UNIQUE(group_id, local_id)
);

CREATE TABLE academic_period (
    key TEXT PRIMARY KEY, semester_id INTEGER, first_day INTEGER, last_day INTEGER,
    CHECK(first_day <= last_day)
);

CREATE TABLE academic_week (
    period_key TEXT NOT NULL REFERENCES academic_period(key), number INTEGER NOT NULL,
    eios_id INTEGER, PRIMARY KEY(period_key, number), UNIQUE(period_key, eios_id)
);

CREATE TABLE schedule (
    id INTEGER PRIMARY KEY, kind TEXT NOT NULL, owner_id INTEGER NOT NULL,
    period_key TEXT NOT NULL REFERENCES academic_period(key), slice TEXT NOT NULL,
    parity TEXT, anchor_day INTEGER, anchor_week INTEGER, source_week_id INTEGER,
    received_at INTEGER NOT NULL, saved_at TEXT NOT NULL,
    FOREIGN KEY(kind, owner_id) REFERENCES entity(kind, id),
    UNIQUE(kind, owner_id, period_key, slice)
);

CREATE INDEX schedule_received ON schedule(kind, owner_id, received_at DESC);

CREATE TABLE schedule_day (
    schedule_id INTEGER NOT NULL REFERENCES schedule(id) ON DELETE CASCADE,
    weekday INTEGER NOT NULL, name TEXT NOT NULL, PRIMARY KEY(schedule_id, weekday)
);

CREATE TABLE lesson (
    id INTEGER PRIMARY KEY, merge_key TEXT UNIQUE,
    number INTEGER NOT NULL, time TEXT NOT NULL, parity TEXT NOT NULL,
    subject TEXT NOT NULL, room TEXT, lesson_type TEXT, first_week INTEGER, last_week INTEGER,
    group_id INTEGER REFERENCES study_group(id), teacher_id INTEGER REFERENCES teacher(id),
    subgroup_id INTEGER, FOREIGN KEY(group_id, subgroup_id) REFERENCES subgroup(group_id, local_id)
);

CREATE TABLE schedule_lesson (
    schedule_id INTEGER NOT NULL, weekday INTEGER NOT NULL, position INTEGER NOT NULL,
    lesson_id INTEGER NOT NULL REFERENCES lesson(id), details TEXT NOT NULL,
    teacher_name TEXT, group_name TEXT, period_type TEXT, audience TEXT,
    PRIMARY KEY(schedule_id, weekday, position),
    FOREIGN KEY(schedule_id, weekday) REFERENCES schedule_day(schedule_id, weekday) ON DELETE CASCADE
);

CREATE INDEX schedule_lesson_entry ON schedule_lesson(lesson_id);

CREATE TABLE directory_refresh (catalog TEXT PRIMARY KEY, completed_at INTEGER NOT NULL);

CREATE TABLE observed_academic_week (
    day INTEGER PRIMARY KEY, number INTEGER CHECK(number > 0),
    parity TEXT CHECK(parity IN ('EVEN', 'ODD'))
);

CREATE TABLE observed_academic_period (
    id INTEGER PRIMARY KEY CHECK(id = 1), period_key TEXT NOT NULL,
    observed_day INTEGER NOT NULL, first_day INTEGER NOT NULL, last_day INTEGER NOT NULL
);

CREATE TABLE university_schedule_failure (
    kind TEXT NOT NULL, owner_id INTEGER NOT NULL, period_key TEXT NOT NULL, slice TEXT NOT NULL,
    PRIMARY KEY(kind, owner_id, period_key, slice)
);

CREATE TABLE university_sync_progress (
    period_key TEXT NOT NULL, task TEXT NOT NULL, result TEXT,
    PRIMARY KEY(period_key, task)
);

CREATE TABLE university_sync_state (
    id INTEGER PRIMARY KEY CHECK(id = 1), last_completed_at INTEGER,
    run_key TEXT, period_key TEXT, started_at INTEGER
);

INSERT INTO university_sync_state(id) VALUES (1);

PRAGMA user_version = 7;
