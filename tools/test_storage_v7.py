"""Offline SQLite checks. Run with python3 tools/test_storage_v7.py -v."""
import re
import sqlite3
import tempfile
import unittest
from contextlib import closing
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "app/src/androidTest/assets/storage"
SOURCE = ROOT / "app/src/androidTest/java/ru/schedulekemsu/app/UniversityScheduleDb.kt"
SCHEMA = (ASSETS / "v7-schema.sql").read_text(encoding="utf-8")
DATA = (ASSETS / "v7-data.sql").read_text(encoding="utf-8")
COUNTS = dict(
    institute=2, department=2, program=2, entity=5, study_group=2, teacher=2, subgroup=2,
    academic_period=2, academic_week=6, schedule=6, schedule_day=7, lesson=6,
    schedule_lesson=9, directory_refresh=2, observed_academic_week=3,
    observed_academic_period=1, university_schedule_failure=1, university_sync_progress=2,
    university_sync_state=1,
)


def snapshot(db):
    """Stable logical contents, independent of SQLite page layout and row insertion order."""
    return {name: sorted(db.execute(f'SELECT * FROM "{name}"'), key=repr) for name in COUNTS}


def schema(db):
    return {name: " ".join(sql.split()) for name, sql in db.execute(
        "SELECT name,sql FROM sqlite_master WHERE sql IS NOT NULL AND name NOT LIKE 'sqlite_%'")}


class StorageV7Test(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name) / "fixture.db"
        self.db = sqlite3.connect(self.path)
        self.addCleanup(self.db.close)
        self.db.execute("PRAGMA foreign_keys=ON")
        self.db.executescript(SCHEMA + DATA)

    def test_frozen_ddl_matches_helper_source(self):
        # Remove this source comparison when the legacy helper is retired. Keep the SQL independent.
        source = SOURCE.read_text(encoding="utf-8")
        self.assertIn("SQLiteOpenHelper(context, UNIVERSITY_SCHEDULE_DB, null, 7, preserveCorruptDatabase)", source)
        statements = re.findall(r'db\.execSQL\((?:"""(.*?)"""\.trimIndent\(\)|"([^"]*)")\)', source, re.S)
        with closing(sqlite3.connect(":memory:")) as other:
            for multiline, single in statements:
                sql = (multiline or single).strip()
                if sql.startswith(("CREATE ", "INSERT ")):
                    other.execute(sql)
            self.assertEqual(schema(self.db), schema(other))
            self.assertEqual([(1, None, None, None, None)],
                             other.execute("SELECT * FROM university_sync_state").fetchall())
            other.executescript(DATA)
            self.assertEqual(snapshot(self.db), snapshot(other))

    def test_file_roundtrip(self):
        expected = snapshot(self.db)
        self.assertEqual(COUNTS, {name: len(rows) for name, rows in expected.items()})
        self.db.close()
        with closing(sqlite3.connect(self.path)) as reopened:
            self.assertEqual((7,), reopened.execute("PRAGMA user_version").fetchone())
            self.assertEqual([("ok",)], reopened.execute("PRAGMA integrity_check").fetchall())
            self.assertEqual([], reopened.execute("PRAGMA foreign_key_check").fetchall())
            self.assertEqual(expected, snapshot(reopened))

    def test_keys_and_indices(self):
        self.assertEqual(set(COUNTS), {row[0] for row in self.db.execute(
            "SELECT name FROM sqlite_master WHERE type='table'")})
        indices = {}
        for table in COUNTS:
            info = list(self.db.execute(f"PRAGMA table_info({table})"))
            self.assertTrue(any(row[5] for row in info), table)
            for _, name, _, origin, _ in self.db.execute(f"PRAGMA index_list({table})"):
                if origin == "c":
                    indices[name] = [(r[2], r[3]) for r in self.db.execute(
                        f"PRAGMA index_xinfo({name})") if r[5]]
        self.assertEqual({
            "program_name": [("institute_id", 0), ("name", 0)],
            "entity_name": [("kind", 0), ("name_key", 0)],
            "schedule_received": [("kind", 0), ("owner_id", 0), ("received_at", 1)],
            "schedule_lesson_entry": [("lesson_id", 0)],
        }, indices)

    def test_constraints_reject_invalid_updates(self):
        cases = [
            ("UPDATE study_group SET course=0", "CHECK"),
            ("UPDATE study_group SET kind='TEACHER'", "CHECK"),
            ("UPDATE teacher SET kind='GROUP'", "CHECK"),
            ("UPDATE teacher SET department_id=999", "FOREIGN KEY"),
            ("UPDATE academic_period SET last_day=0", "CHECK"),
            ("UPDATE observed_academic_week SET parity='BOTH'", "CHECK"),
            ("UPDATE observed_academic_week SET number=0", "CHECK"),
            ("UPDATE observed_academic_period SET id=2", "CHECK"),
            ("UPDATE university_sync_state SET id=2", "CHECK"),
            ("UPDATE schedule SET owner_id=999 WHERE id=1", "FOREIGN KEY"),
            ("UPDATE schedule SET slice='201' WHERE id=3", "UNIQUE"),
            ("UPDATE schedule SET received_at=NULL", "NOT NULL"),
            ("UPDATE academic_week SET eios_id=201 WHERE number=2 AND eios_id=202", "UNIQUE"),
            ("UPDATE lesson SET subgroup_id=52 WHERE id=64", "FOREIGN KEY"),
            ("UPDATE lesson SET merge_key='fixture-shared' WHERE id=64", "UNIQUE"),
            ("UPDATE schedule_lesson SET position=0 WHERE schedule_id=2 AND position=1", "UNIQUE"),
            ("UPDATE schedule_lesson SET weekday=7 WHERE schedule_id=2", "FOREIGN KEY"),
            ("INSERT INTO subgroup VALUES (53,11,101,NULL)", "UNIQUE"),
            ("INSERT INTO entity SELECT * FROM entity LIMIT 1", "UNIQUE"),
        ]
        for sql, reason in cases:
            with self.subTest(sql=sql), self.assertRaisesRegex(sqlite3.IntegrityError, reason):
                self.db.execute(sql)

    def test_cascades_and_rollback(self):
        before = snapshot(self.db)
        with self.assertRaises(sqlite3.IntegrityError), self.db:
            self.db.execute("DELETE FROM schedule WHERE id=2")
            for table in ["schedule_day", "schedule_lesson"]:
                self.assertEqual([], self.db.execute(f"SELECT * FROM {table} WHERE schedule_id=2").fetchall())
            self.assertEqual([(4,)], self.db.execute(
                "SELECT schedule_id FROM schedule_lesson WHERE lesson_id=62").fetchall())
            self.db.execute("DELETE FROM lesson WHERE id=62")
        self.assertEqual(before, snapshot(self.db))


if __name__ == "__main__":
    unittest.main()
