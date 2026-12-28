"""Automated unit tests for tools/ktlint_baseline.py (Python stdlib unittest)."""

from __future__ import annotations

import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from typing import Dict, List, Sequence, Tuple

sys.path.insert(0, str(Path(__file__).resolve().parent))
import ktlint_baseline as kb  # noqa: E402


def _make_baseline_xml(entries_by_file: Dict[str, Sequence[Tuple[int, int, str]]]) -> str:
    lines = ['<?xml version="1.0" encoding="utf-8"?>', '<baseline version="1.0">']
    for rel_path in sorted(entries_by_file.keys()):
        entries = entries_by_file[rel_path]
        if not entries:
            continue
        lines.append(f'    <file name="{rel_path}">')
        for line, col, source in entries:
            lines.append(f'        <error line="{line}" column="{col}" source="{source}" />')
        lines.append("    </file>")
    lines.append("</baseline>")
    return "\n".join(lines) + "\n"


def _make_checkstyle_xml(
    root: Path,
    entries_by_file: Dict[str, Sequence[Tuple[int, int, str]]],
) -> str:
    lines = ['<?xml version="1.0" encoding="utf-8"?>', '<checkstyle version="8.0">']
    for rel_path in sorted(entries_by_file.keys()):
        entries = entries_by_file[rel_path]
        if not entries:
            continue
        abs_path = (root / rel_path).resolve().as_posix()
        lines.append(f'    <file name="{abs_path}">')
        for line, col, source in entries:
            lines.append(
                f'        <error line="{line}" column="{col}" severity="error" '
                f'message="msg" source="{source}" />'
            )
        lines.append("    </file>")
    lines.append("</checkstyle>")
    return "\n".join(lines) + "\n"


class KtlintBaselineToolTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        (self.root / "config/ktlint").mkdir(parents=True)
        (self.root / "build/reports/ktlint").mkdir(parents=True)
        (self.root / "app/src/main/java/pkg").mkdir(parents=True)
        (self.root / ".editorconfig").write_text(
            "[*.kt]\nindent_size = 2\ncontinuation_indent_size = 2\n",
            encoding="utf-8",
        )
        self.snapshot_dir = self.root / "build/snap"
        self.baseline_path = self.root / kb.DEFAULT_BASELINE_REL
        self.report_path = self.root / kb.DEFAULT_REPORT_REL

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _write_kt(self, rel_path: str, content: str, mtime: float = 1_700_000_000.0) -> Path:
        full = self.root / rel_path
        full.parent.mkdir(parents=True, exist_ok=True)
        full.write_text(content, encoding="utf-8")
        os.utime(full, (mtime, mtime))
        return full

    def _write_baseline(self, entries: Dict[str, Sequence[Tuple[int, int, str]]]) -> None:
        self.baseline_path.write_text(_make_baseline_xml(entries), encoding="utf-8")

    def _write_report(
        self,
        entries: Dict[str, Sequence[Tuple[int, int, str]]],
        mtime: float = 1_700_000_200.0,
    ) -> None:
        self.report_path.write_text(_make_checkstyle_xml(self.root, entries), encoding="utf-8")
        os.utime(self.report_path, (mtime, mtime))

    def _take_snapshot(self, files: Sequence[str], mtime: float = 1_700_000_050.0) -> None:
        kb.create_snapshot(self.root, self.snapshot_dir, files)
        os.utime(self.snapshot_dir / "manifest.json", (mtime, mtime))

    def test_unchanged_file_preserves_all_entries_as_unchanged_historical(self) -> None:
        rel = "app/src/main/java/pkg/Legacy.kt"
        self._write_kt(rel, "package pkg\n\nclass Legacy {\n    val a = 1\n    val b = 2\n}\n")
        entries = {rel: [(4, 1, "standard:indent"), (5, 1, "standard:indent")]}
        self._write_baseline(entries)
        self._take_snapshot([rel])
        self._write_report(entries)

        report = kb.analyze(self.root, self.snapshot_dir)
        self.assertTrue(report.apply_allowed)
        self.assertEqual(2, report.total_unchanged)
        self.assertEqual(0, report.total_shifted)
        self.assertEqual(0, report.total_disappeared)
        self.assertEqual(0, report.total_new)
        self.assertEqual(0, report.total_ambiguous)

    def test_added_and_deleted_lines_shift_historical_entries_and_remove_disappeared(self) -> None:
        rel = "app/src/main/java/pkg/Legacy.kt"
        untouched = "app/src/main/java/pkg/Other.kt"
        self._write_kt(
            rel,
            "package pkg\n\nclass Legacy {\n    val removed = 0\n    val keepA = 1\n"
            "    val keepB = 2\n    val keepC = 3\n}\n",
        )
        self._write_kt(untouched, "package pkg\n\nclass Other {\n    val x = 1\n}\n")
        self._write_baseline(
            {
                rel: [
                    (4, 1, "standard:indent"),
                    (5, 1, "standard:indent"),
                    (6, 1, "standard:indent"),
                    (7, 1, "standard:indent"),
                ],
                untouched: [(4, 1, "standard:indent")],
            }
        )
        self._take_snapshot([rel])

        # Add 2 clean lines at top, delete 'removed', shift keepA/keepB/keepC by +1 line.
        self._write_kt(
            rel,
            "package pkg\n\n// Added header\n// Second line\nclass Legacy {\n"
            "    val keepA = 1\n    val keepB = 2\n    val keepC = 3\n}\n",
            mtime=1_700_000_100.0,
        )
        self._write_report(
            {
                rel: [
                    (6, 1, "standard:indent"),
                    (7, 1, "standard:indent"),
                    (8, 1, "standard:indent"),
                ],
                untouched: [(4, 1, "standard:indent")],
            }
        )

        report = kb.analyze(self.root, self.snapshot_dir)
        self.assertTrue(report.apply_allowed)
        self.assertEqual(0, report.total_unchanged)
        self.assertEqual(3, report.total_shifted)
        self.assertEqual(1, report.total_disappeared)
        self.assertEqual(0, report.total_new)
        self.assertEqual(0, report.total_ambiguous)
        self.assertEqual(5, report.baseline_total_before)
        self.assertEqual(4, report.baseline_total_after_if_applied)

    def test_modified_line_with_same_rule_is_classified_as_new(self) -> None:
        rel = "app/src/main/java/pkg/Legacy.kt"
        self._write_kt(rel, "package pkg\n\nclass Legacy {\n    val oldName = 1\n}\n")
        self._write_baseline({rel: [(4, 1, "standard:indent")]})
        self._take_snapshot([rel])

        # Modify the line content while keeping the exact same line number, column, and rule!
        self._write_kt(
            rel,
            "package pkg\n\nclass Legacy {\n    val newName = 2\n}\n",
            mtime=1_700_000_100.0,
        )
        self._write_report({rel: [(4, 1, "standard:indent")]})

        report = kb.analyze(self.root, self.snapshot_dir)
        self.assertFalse(report.apply_allowed)
        self.assertEqual(1, report.total_new)
        self.assertEqual(1, report.total_disappeared)
        self.assertEqual(0, report.total_unchanged)

        # apply must refuse and leave baseline untouched
        before_bytes = self.baseline_path.read_bytes()
        with self.assertRaises(kb.BaselineToolError) as ctx:
            kb.apply_updates(self.root, self.snapshot_dir)
        self.assertEqual("APPLY_BLOCKED", ctx.exception.code)
        self.assertEqual(before_bytes, self.baseline_path.read_bytes())

    def test_repeated_identical_lines_anchored_by_context_shift_safely(self) -> None:
        rel = "app/src/main/java/pkg/Repeated.kt"
        self._write_kt(
            rel,
            "package pkg\n\nclass Repeated {\n    fun first() {\n        val a = 1\n    }\n"
            "    fun second() {\n        val b = 2\n    }\n}\n",
        )
        self._write_baseline({rel: [(6, 1, "standard:indent"), (9, 1, "standard:indent")]})
        self._take_snapshot([rel])

        # Insert clean comment above; both repeated '    }' stay inside multi-line unchanged blocks.
        self._write_kt(
            rel,
            "package pkg\n\n// Added comment\nclass Repeated {\n    fun first() {\n"
            "        val a = 1\n    }\n    fun second() {\n        val b = 2\n    }\n}\n",
            mtime=1_700_000_100.0,
        )
        self._write_report({rel: [(7, 1, "standard:indent"), (10, 1, "standard:indent")]})

        report = kb.analyze(self.root, self.snapshot_dir)
        self.assertTrue(report.apply_allowed)
        self.assertEqual(2, report.total_shifted)
        self.assertEqual(0, report.total_ambiguous)

    def test_repeated_identical_line_with_changed_adjacent_context_is_ambiguous(self) -> None:
        rel = "app/src/main/java/pkg/Repeated.kt"
        self._write_kt(
            rel,
            "package pkg\n\nclass Repeated {\n    fun a() {\n        return\n    }\n"
            "    fun b() {\n        return\n    }\n}\n",
        )
        self._write_baseline({rel: [(5, 1, "standard:indent")]})
        self._take_snapshot([rel])

        # Rewrite both lines immediately around the repeated '        return' so equal block len=1.
        self._write_kt(
            rel,
            "package pkg\n\nclass Repeated {\n    fun c() {\n        return\n    }\n"
            "    fun d() {\n        return\n    }\n}\n",
            mtime=1_700_000_100.0,
        )
        self._write_report({rel: [(5, 1, "standard:indent")]})

        report = kb.analyze(self.root, self.snapshot_dir)
        self.assertFalse(report.apply_allowed)
        self.assertEqual(1, report.total_ambiguous)
        self.assertEqual(0, report.total_unchanged)

    def test_duplicated_identical_context_blocks_with_differing_history_are_ambiguous(self) -> None:
        rel = "app/src/main/java/pkg/DupBlocks.kt"
        block = "    fun f() {\n        step1()\n        step2()\n        step3()\n    }\n"
        self._write_kt(rel, "package pkg\n\nclass DupBlocks {\n" + block + block + "}\n")
        # Only the FIRST identical block had a baseline error on line 6 ('        step2()');
        # the SECOND identical block (line 11) did NOT.
        self._write_baseline({rel: [(6, 1, "standard:indent")]})
        self._take_snapshot([rel])

        # Delete one of the two identical blocks; impossible to prove which copy survived.
        self._write_kt(
            rel,
            "package pkg\n\nclass DupBlocks {\n" + block + "}\n",
            mtime=1_700_000_100.0,
        )
        self._write_report({rel: [(6, 1, "standard:indent")]})

        report = kb.analyze(self.root, self.snapshot_dir)
        self.assertFalse(report.apply_allowed)
        self.assertEqual(1, report.total_ambiguous)

    def test_column_shift_or_cascade_on_unchanged_line_is_ambiguous(self) -> None:
        rel = "app/src/main/java/pkg/Cascade.kt"
        self._write_kt(
            rel,
            "package pkg\n\nclass Cascade {\n    val keep = 1\n    val other = 2\n}\n",
        )
        self._write_baseline({rel: [(4, 5, "standard:argument-list-wrapping")]})
        self._take_snapshot([rel])

        # Column shifted from 5 to 7 on unchanged line 4, plus cascade rule on unchanged line 5.
        self._write_report(
            {
                rel: [
                    (4, 7, "standard:argument-list-wrapping"),
                    (5, 1, "standard:indent"),
                ]
            }
        )

        report = kb.analyze(self.root, self.snapshot_dir)
        self.assertFalse(report.apply_allowed)
        self.assertEqual(2, report.total_ambiguous)

    def test_new_file_violations_are_detected_explicitly_and_automatically(self) -> None:
        existing = "app/src/main/java/pkg/Existing.kt"
        new_clean = "app/src/main/java/pkg/CleanNew.kt"
        new_dirty = "app/src/main/java/pkg/DirtyNew.kt"
        self._write_kt(existing, "package pkg\n\nclass Existing {\n    val a = 1\n}\n")
        self._write_baseline({existing: [(4, 1, "standard:indent")]})
        self._take_snapshot([existing])

        self._write_kt(new_clean, "package pkg\n\nclass CleanNew\n", mtime=1_700_000_100.0)
        self._write_kt(
            new_dirty,
            "package pkg\n\nclass DirtyNew {\n    val bad = 1\n}\n",
            mtime=1_700_000_100.0,
        )
        self._write_report(
            {
                existing: [(4, 1, "standard:indent")],
                new_dirty: [(4, 1, "standard:indent")],
            }
        )

        # Even without passing --new-files DirtyNew.kt, automatic untracked detection blocks apply!
        report_auto = kb.analyze(self.root, self.snapshot_dir, new_files=[new_clean])
        self.assertFalse(report_auto.apply_allowed)
        self.assertEqual(1, report_auto.total_new)

        # Once DirtyNew.kt is fixed (0 errors), clean new file passes and apply succeeds.
        self._write_report({existing: [(4, 1, "standard:indent")]})
        report_clean = kb.analyze(self.root, self.snapshot_dir, new_files=[new_clean, new_dirty])
        self.assertTrue(report_clean.apply_allowed)
        self.assertEqual(0, report_clean.total_new)

    def test_explicit_move_and_file_deletion_update_baseline_safely(self) -> None:
        old_rel = "app/src/main/java/pkg/OldName.kt"
        new_rel = "app/src/main/java/pkg/NewName.kt"
        del_rel = "app/src/main/java/pkg/Deleted.kt"
        untouched = "app/src/main/java/pkg/ZUntouched.kt"
        body = "package pkg\n\nclass Moved {\n    val a = 1\n    val b = 2\n    val c = 3\n}\n"
        self._write_kt(old_rel, body)
        self._write_kt(del_rel, "package pkg\n\nclass Deleted {\n    val d = 1\n}\n")
        self._write_kt(untouched, "package pkg\n\nclass ZUntouched {\n    val z = 1\n}\n")
        self._write_baseline(
            {
                del_rel: [(4, 1, "standard:indent")],
                old_rel: [(4, 1, "standard:indent"), (5, 1, "standard:indent")],
                untouched: [(4, 1, "standard:indent")],
            }
        )
        self._take_snapshot([old_rel, del_rel])

        # Move OldName.kt -> NewName.kt with 1 clean line added on top; delete Deleted.kt.
        (self.root / old_rel).unlink()
        (self.root / del_rel).unlink()
        self._write_kt(new_rel, "// Moved header\n" + body, mtime=1_700_000_100.0)
        self._write_report(
            {
                new_rel: [(5, 1, "standard:indent"), (6, 1, "standard:indent")],
                untouched: [(4, 1, "standard:indent")],
            }
        )

        report, backup_path, _ = kb.apply_updates(
            self.root,
            self.snapshot_dir,
            move_specs=[f"{old_rel}={new_rel}"],
        )
        self.assertTrue(report.apply_allowed)
        self.assertTrue(backup_path.is_file())
        parsed = kb.parse_baseline_xml(self.baseline_path)
        self.assertNotIn(old_rel, parsed)
        self.assertNotIn(del_rel, parsed)
        self.assertEqual(
            [kb.KtlintError(5, 1, "standard:indent"), kb.KtlintError(6, 1, "standard:indent")],
            parsed[new_rel],
        )
        self.assertEqual([kb.KtlintError(4, 1, "standard:indent")], parsed[untouched])

    def test_apply_preserves_untouched_blocks_creates_backup_and_rejects_repeat_apply(self) -> None:
        target = "app/src/main/java/pkg/Target.kt"
        untouched_a = "app/src/main/java/pkg/AAlpha.kt"
        untouched_z = "app/src/main/java/pkg/ZOmega.kt"
        self._write_kt(target, "package pkg\n\nclass Target {\n    val a = 1\n    val b = 2\n}\n")
        self._write_kt(untouched_a, "package pkg\n\nclass AAlpha {\n    val a = 1\n}\n")
        self._write_kt(untouched_z, "package pkg\n\nclass ZOmega {\n    val z = 1\n}\n")
        self._write_baseline(
            {
                untouched_a: [(4, 1, "standard:indent")],
                target: [(4, 1, "standard:indent"), (5, 1, "standard:indent")],
                untouched_z: [(4, 1, "standard:indent")],
            }
        )
        original_baseline_text = self.baseline_path.read_text(encoding="utf-8")
        self._take_snapshot([target])

        # Fix line 4 in Target.kt so its violation disappears.
        self._write_kt(
            target,
            "package pkg\n\nclass Target {\n  val a = 1\n    val b = 2\n}\n",
            mtime=1_700_000_100.0,
        )
        self._write_report(
            {
                untouched_a: [(4, 1, "standard:indent")],
                target: [(5, 1, "standard:indent")],
                untouched_z: [(4, 1, "standard:indent")],
            }
        )

        backup_target = self.root / "build/custom-backup.xml"
        report, backup_path, _ = kb.apply_updates(
            self.root,
            self.snapshot_dir,
            backup_path=backup_target,
        )
        self.assertTrue(report.apply_allowed)
        self.assertEqual(backup_target, backup_path)
        self.assertEqual(original_baseline_text, backup_path.read_text(encoding="utf-8"))

        # Untouched blocks remain exact, no leftover .tmp files exist.
        after_text = self.baseline_path.read_text(encoding="utf-8")
        self.assertIn(f'    <file name="{untouched_a}">\n        <error line="4" column="1" source="standard:indent" />\n    </file>', after_text)
        self.assertIn(f'    <file name="{untouched_z}">\n        <error line="4" column="1" source="standard:indent" />\n    </file>', after_text)
        tmp_leftovers = list(self.baseline_path.parent.glob("*.tmp"))
        self.assertEqual([], tmp_leftovers)

        # Second apply with the same snapshot must fail cleanly with BASELINE_DRIFT.
        with self.assertRaises(kb.BaselineToolError) as ctx:
            kb.apply_updates(self.root, self.snapshot_dir)
        self.assertEqual("BASELINE_DRIFT", ctx.exception.code)

    def test_malformed_empty_and_incomplete_xml_reports_are_rejected(self) -> None:
        rel = "app/src/main/java/pkg/Legacy.kt"
        other = "app/src/main/java/pkg/Other.kt"
        self._write_kt(rel, "package pkg\n\nclass Legacy {\n    val a = 1\n}\n")
        self._write_kt(other, "package pkg\n\nclass Other {\n    val b = 1\n}\n")
        self._write_baseline(
            {
                rel: [(4, 1, "standard:indent")],
                other: [(4, 1, "standard:indent")],
            }
        )
        self._take_snapshot([rel])

        # 1. Empty report
        self.report_path.write_text("", encoding="utf-8")
        os.utime(self.report_path, (1_700_000_200.0, 1_700_000_200.0))
        with self.assertRaises(kb.BaselineToolError) as ctx:
            kb.analyze(self.root, self.snapshot_dir)
        self.assertEqual("EMPTY_REPORT", ctx.exception.code)

        # 2. Truncated / malformed XML
        self.report_path.write_text("<checkstyle><file name='x'", encoding="utf-8")
        os.utime(self.report_path, (1_700_000_200.0, 1_700_000_200.0))
        with self.assertRaises(kb.BaselineToolError) as ctx:
            kb.analyze(self.root, self.snapshot_dir)
        self.assertEqual("MALFORMED_REPORT_XML", ctx.exception.code)

        # 3. Wrong root tag
        self.report_path.write_text("<baseline version='1.0'></baseline>", encoding="utf-8")
        os.utime(self.report_path, (1_700_000_200.0, 1_700_000_200.0))
        with self.assertRaises(kb.BaselineToolError) as ctx:
            kb.analyze(self.root, self.snapshot_dir)
        self.assertEqual("INVALID_REPORT_ROOT", ctx.exception.code)

        # 4. Incomplete report missing untouched baseline file 'Other.kt' (e.g., filtered ktlint-check.xml)
        self._write_report({rel: [(4, 1, "standard:indent")]})
        with self.assertRaises(kb.BaselineToolError) as ctx:
            kb.analyze(self.root, self.snapshot_dir)
        self.assertEqual("INCOMPLETE_REPORT", ctx.exception.code)

    def test_stale_report_config_drift_and_corrupt_snapshot_are_rejected(self) -> None:
        rel = "app/src/main/java/pkg/Legacy.kt"
        self._write_kt(rel, "package pkg\n\nclass Legacy {\n    val a = 1\n}\n")
        self._write_baseline({rel: [(4, 1, "standard:indent")]})
        self._take_snapshot([rel])

        # 1. Source modified AFTER report -> STALE_REPORT
        self._write_report({rel: [(4, 1, "standard:indent")]}, mtime=1_700_000_100.0)
        self._write_kt(rel, "package pkg\n\nclass Legacy {\n    val a = 1\n}\n", mtime=1_700_000_300.0)
        with self.assertRaises(kb.BaselineToolError) as ctx:
            kb.analyze(self.root, self.snapshot_dir)
        self.assertEqual("STALE_REPORT", ctx.exception.code)

        # Restore fresh report mtime, then modify .editorconfig -> CONFIG_DRIFT
        self._write_report({rel: [(4, 1, "standard:indent")]}, mtime=1_700_000_400.0)
        (self.root / ".editorconfig").write_text("[*.kt]\nindent_size = 4\n", encoding="utf-8")
        with self.assertRaises(kb.BaselineToolError) as ctx:
            kb.analyze(self.root, self.snapshot_dir)
        self.assertEqual("CONFIG_DRIFT", ctx.exception.code)

        # Restore .editorconfig, then corrupt snapshotted file -> CORRUPT_SNAPSHOT
        (self.root / ".editorconfig").write_text(
            "[*.kt]\nindent_size = 2\ncontinuation_indent_size = 2\n",
            encoding="utf-8",
        )
        manifest = json.loads((self.snapshot_dir / "manifest.json").read_text(encoding="utf-8"))
        snap_file = self.snapshot_dir / manifest["files"][0]["snapshot_file"]
        snap_file.write_text("tampered", encoding="utf-8")
        with self.assertRaises(kb.BaselineToolError) as ctx:
            kb.analyze(self.root, self.snapshot_dir)
        self.assertEqual("CORRUPT_SNAPSHOT", ctx.exception.code)

    def test_cli_exit_codes_and_json_output(self) -> None:
        rel = "app/src/main/java/pkg/Legacy.kt"
        self._write_kt(rel, "package pkg\n\nclass Legacy {\n    val a = 1\n}\n")
        self._write_baseline({rel: [(4, 1, "standard:indent")]})

        snap_rc = kb.main(
            [
                "snapshot",
                "--root",
                str(self.root),
                "--snapshot",
                str(self.snapshot_dir),
                "--files",
                rel,
            ]
        )
        self.assertEqual(kb.EXIT_OK, snap_rc)
        os.utime(self.snapshot_dir / "manifest.json", (1_700_000_050.0, 1_700_000_050.0))

        # Introduce a new violation -> analyze exits with EXIT_FINDINGS_BLOCKED (2)
        self._write_kt(
            rel,
            "package pkg\n\nclass Legacy {\n    val changed = 99\n}\n",
            mtime=1_700_000_100.0,
        )
        self._write_report({rel: [(4, 1, "standard:indent")]})
        json_out = self.root / "build/analyze.json"
        analyze_rc = kb.main(
            [
                "analyze",
                "--root",
                str(self.root),
                "--snapshot",
                str(self.snapshot_dir),
                "--json-out",
                str(json_out),
            ]
        )
        self.assertEqual(kb.EXIT_FINDINGS_BLOCKED, analyze_rc)
        payload = json.loads(json_out.read_text(encoding="utf-8"))
        self.assertFalse(payload["apply_allowed"])
        self.assertEqual(1, payload["totals"]["new_violations"])


if __name__ == "__main__":
    unittest.main()
