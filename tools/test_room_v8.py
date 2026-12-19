"""Compare the KSP export (without Room callbacks) with frozen v7 on host SQLite."""
import json
import sqlite3
import unittest

from test_storage_v7 import COUNTS, DATA, ROOT, SCHEMA, snapshot

EXPORT = ROOT / "app/schemas/ru.schedulekemsu.app.room.UniversityRoomDatabase/8.json"

# The 11 INTEGER rowid aliases already held non-null values. The two TEXT keys need a preflight.
SINGLE_KEYS = {
    "institute", "department", "program", "study_group", "teacher", "subgroup", "academic_period",
    "schedule", "lesson", "directory_refresh", "observed_academic_week", "observed_academic_period",
    "university_sync_state",
}
EXTRA_INDICES = {
    "department": [("institute_id",)],
    "study_group": [("institute_id",), ("program_id",), ("kind", "id")],
    "teacher": [("department_id",), ("kind", "id")],
    "schedule": [("period_key",)],
    "lesson": [("group_id", "subgroup_id"), ("teacher_id",)],
}


def create_export(db):
    model = json.loads(EXPORT.read_text(encoding="utf-8"))["database"]
    for entity in model["entities"]:
        for item in [entity, *entity.get("indices", [])]:
            db.execute(item["createSql"].replace("${TABLE_NAME}", entity["tableName"]))
    for sql in model["setupQueries"]:
        db.execute(sql)
    return model


def foreign_keys(db, table):
    # SQLite assigns constraint IDs in declaration order. Preserve grouping and component order.
    grouped = {}
    for key, *part in db.execute(f"PRAGMA foreign_key_list({table})"):
        grouped.setdefault(key, []).append(tuple(part))
    return sorted(grouped.values())


def indices(db, table):
    result = {}
    for _, name, unique, origin, partial in db.execute(f"PRAGMA index_list({table})"):
        columns = tuple((r[2], r[3], r[4]) for r in db.execute(f"PRAGMA index_xinfo({name})") if r[5])
        if origin == "u":
            name = "index_" + table + "_" + "_".join(c[0] for c in columns)
            origin = "c"
        result[name] = (unique, origin, partial, columns)
    return result


class RoomExportTest(unittest.TestCase):
    def setUp(self):
        self.old = sqlite3.connect(":memory:")
        self.new = sqlite3.connect(":memory:")
        for db in (self.old, self.new):
            self.addCleanup(db.close)
            db.execute("PRAGMA foreign_keys=ON")
        self.old.executescript(SCHEMA + DATA)
        self.model = create_export(self.new)
        # onCreate code is outside 8.json. Android tests exercise the real seed and CHECK triggers.
        self.new.execute("INSERT INTO university_sync_state(id) VALUES(1)")
        self.new.executescript(DATA)

    def test_tables_columns_defaults_and_keys(self):
        self.assertEqual(8, self.model["version"])
        self.assertEqual(self.model["identityHash"],
                         self.new.execute("SELECT identity_hash FROM room_master_table WHERE id=42").fetchone()[0])
        self.assertEqual(set(COUNTS) | {"room_master_table"}, {r[0] for r in self.new.execute(
            "SELECT name FROM sqlite_master WHERE type='table'")})
        for table in COUNTS:
            with self.subTest(table=table):
                expected = [(cid, name, typ, 1 if pk and table in SINGLE_KEYS else nn, default, pk)
                            for cid, name, typ, nn, default, pk in self.old.execute(f"PRAGMA table_info({table})")]
                self.assertEqual(expected, list(self.new.execute(f"PRAGMA table_info({table})")))

    def test_foreign_keys_and_indices(self):
        for table in COUNTS:
            with self.subTest(table=table):
                self.assertEqual(foreign_keys(self.old, table), foreign_keys(self.new, table))
                expected = indices(self.old, table)
                for cols in EXTRA_INDICES.get(table, []):
                    name = "index_" + table + "_" + "_".join(cols)
                    expected[name] = (0, "c", 0, tuple((col, 0, "BINARY") for col in cols))
                self.assertEqual(expected, indices(self.new, table))

    def test_all_fixture_values(self):
        self.assertEqual(COUNTS, {k: len(v) for k, v in snapshot(self.new).items()})
        self.assertEqual(snapshot(self.old), snapshot(self.new))
        self.assertEqual([("ok",)], list(self.new.execute("PRAGMA integrity_check")))
        self.assertFalse(list(self.new.execute("PRAGMA foreign_key_check")))

    def test_constraints_and_rollback(self):
        before = snapshot(self.new)
        for sql in [
            "INSERT INTO academic_period(key) VALUES(NULL)",
            "INSERT INTO directory_refresh VALUES(NULL, 1)",
            "UPDATE lesson SET subgroup_id=52 WHERE id=64",
            "UPDATE schedule SET slice='201' WHERE id=3",
            "UPDATE schedule_lesson SET position=0 WHERE schedule_id=2 AND position=1",
            "UPDATE academic_week SET eios_id=201 WHERE eios_id=202",
        ]:
            with self.subTest(sql=sql), self.assertRaises(sqlite3.IntegrityError):
                self.new.execute(sql)
        with self.assertRaisesRegex(sqlite3.IntegrityError, "FOREIGN KEY"), self.new:
            self.new.execute("DELETE FROM schedule WHERE id=2")
            for table in ("schedule_day", "schedule_lesson"):
                self.assertFalse(list(self.new.execute(f"SELECT * FROM {table} WHERE schedule_id=2")))
            self.assertEqual([(4,)], list(self.new.execute(
                "SELECT schedule_id FROM schedule_lesson WHERE lesson_id=62")))
            self.new.execute("DELETE FROM lesson WHERE id=62")
        self.assertEqual(before, snapshot(self.new))


if __name__ == "__main__":
    unittest.main()
