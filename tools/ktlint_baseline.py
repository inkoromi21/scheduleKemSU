"""Safe, evidence-based ktlint baseline maintenance CLI for Kemsu Schedule.

Supports three explicit modes:
  - snapshot: captures working-copy Kotlin source files, matching baseline entries,
    SHA-256 checksums, and diagnostic configuration before refactoring.
  - analyze: compares snapshotted files, current working-copy files, baseline.xml,
    and ktlintCheckFull checkstyle XML output without modifying any files.
  - apply: validates checksums/freshness/completeness and atomically updates only
    explicitly allowed <file> blocks in baseline.xml when zero new or ambiguous
    findings exist, creating a local backup first.

Standard library only (Python 3.9+). Never applies to detekt baselines.
"""

from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
import difflib
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sys
import tempfile
from typing import Dict, Iterable, List, Optional, Sequence, Set, Tuple
import xml.etree.ElementTree as ET
from xml.sax.saxutils import escape

TOOL_VERSION = "1.0.0"
SCHEMA_VERSION = 1

DEFAULT_BASELINE_REL = "config/ktlint/baseline.xml"
DEFAULT_REPORT_REL = "build/reports/ktlint/ktlint-full.xml"
DEFAULT_EDITORCONFIG_REL = ".editorconfig"
DEFAULT_BUILD_GRADLE_REL = "build.gradle.kts"

EXIT_OK = 0
EXIT_FINDINGS_BLOCKED = 2
EXIT_VALIDATION_ERROR = 3

CONTEXT_RADIUS = 2
MIN_ANCHORED_EQUAL_BLOCK = 3


class BaselineToolError(Exception):
    """Raised when inputs, snapshots, XML reports, or safety checks fail."""

    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code
        self.message = message


@dataclass(frozen=True, order=True)
class KtlintError:
    """Single ktlint error coordinate and rule identifier."""

    line: int
    column: int
    source: str

    def to_dict(self) -> Dict[str, object]:
        return {"line": self.line, "column": self.column, "source": self.source}

    @classmethod
    def from_dict(cls, data: Dict[str, object]) -> "KtlintError":
        return cls(
            line=int(data["line"]),  # type: ignore[arg-type]
            column=int(data["column"]),  # type: ignore[arg-type]
            source=str(data["source"]),
        )


@dataclass(frozen=True)
class ClassifiedFinding:
    """Detailed classification record for a finding or disappeared entry."""

    category: str
    file_path: str
    line: int
    column: int
    source: str
    old_line: Optional[int] = None
    reason: str = ""
    line_text: str = ""


@dataclass
class FileAnalysis:
    """Per-file classification breakdown."""

    path: str
    mode: str  # existing | new | deleted | moved
    source_path: Optional[str] = None
    old_baseline_count: int = 0
    new_report_count: int = 0
    unchanged_historical: List[ClassifiedFinding] = field(default_factory=list)
    shifted_historical: List[ClassifiedFinding] = field(default_factory=list)
    disappeared_historical: List[ClassifiedFinding] = field(default_factory=list)
    new_violations: List[ClassifiedFinding] = field(default_factory=list)
    ambiguous: List[ClassifiedFinding] = field(default_factory=list)

    @property
    def surviving_historical(self) -> List[KtlintError]:
        entries = [
            KtlintError(item.line, item.column, item.source)
            for item in (self.unchanged_historical + self.shifted_historical)
        ]
        entries.sort()
        return entries

    @property
    def can_apply(self) -> bool:
        return not self.new_violations and not self.ambiguous

    def summary_dict(self) -> Dict[str, object]:
        return {
            "path": self.path,
            "mode": self.mode,
            "source_path": self.source_path,
            "old_baseline_count": self.old_baseline_count,
            "new_report_count": self.new_report_count,
            "unchanged_historical": len(self.unchanged_historical),
            "shifted_historical": len(self.shifted_historical),
            "disappeared_historical": len(self.disappeared_historical),
            "new_violations": len(self.new_violations),
            "ambiguous": len(self.ambiguous),
            "surviving_historical": len(self.surviving_historical),
            "new_details": [asdict(item) for item in self.new_violations],
            "ambiguous_details": [asdict(item) for item in self.ambiguous],
        }


@dataclass
class AnalysisReport:
    """Complete deterministic analysis result across all target files."""

    tool_version: str
    snapshot_dir: str
    root_dir: str
    baseline_path: str
    report_path: str
    baseline_sha256: str
    report_sha256: str
    baseline_total_before: int
    baseline_total_after_if_applied: int
    files: List[FileAnalysis]
    warnings: List[str] = field(default_factory=list)

    @property
    def total_unchanged(self) -> int:
        return sum(len(item.unchanged_historical) for item in self.files)

    @property
    def total_shifted(self) -> int:
        return sum(len(item.shifted_historical) for item in self.files)

    @property
    def total_disappeared(self) -> int:
        return sum(len(item.disappeared_historical) for item in self.files)

    @property
    def total_new(self) -> int:
        return sum(len(item.new_violations) for item in self.files)

    @property
    def total_ambiguous(self) -> int:
        return sum(len(item.ambiguous) for item in self.files)

    @property
    def apply_allowed(self) -> bool:
        return self.total_new == 0 and self.total_ambiguous == 0 and bool(self.files)

    def to_dict(self) -> Dict[str, object]:
        return {
            "tool_version": self.tool_version,
            "snapshot_dir": self.snapshot_dir,
            "root_dir": self.root_dir,
            "baseline_path": self.baseline_path,
            "report_path": self.report_path,
            "baseline_sha256": self.baseline_sha256,
            "report_sha256": self.report_sha256,
            "baseline_total_before": self.baseline_total_before,
            "baseline_total_after_if_applied": self.baseline_total_after_if_applied,
            "totals": {
                "unchanged_historical": self.total_unchanged,
                "shifted_historical": self.total_shifted,
                "disappeared_historical": self.total_disappeared,
                "new_violations": self.total_new,
                "ambiguous": self.total_ambiguous,
            },
            "apply_allowed": self.apply_allowed,
            "warnings": self.warnings,
            "files": [item.summary_dict() for item in self.files],
        }


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    return sha256_bytes(path.read_bytes())


def normalize_rel_path(raw_path: str, root: Path) -> str:
    """Normalize a user-provided path to a POSIX path relative to root."""
    candidate = Path(raw_path)
    if candidate.is_absolute():
        resolved = candidate.resolve()
        try:
            rel = resolved.relative_to(root.resolve())
        except ValueError as error:
            raise BaselineToolError(
                "PATH_OUTSIDE_ROOT",
                f"Path '{raw_path}' is outside project root '{root}'.",
            ) from error
    else:
        resolved = (root / candidate).resolve()
        try:
            rel = resolved.relative_to(root.resolve())
        except ValueError as error:
            raise BaselineToolError(
                "PATH_OUTSIDE_ROOT",
                f"Path '{raw_path}' escapes project root '{root}'.",
            ) from error
    posix = rel.as_posix()
    if not posix or posix == ".":
        raise BaselineToolError("INVALID_PATH", f"Invalid file path: '{raw_path}'.")
    return posix


def detect_ktlint_version(root: Path) -> Optional[str]:
    build_gradle = root / DEFAULT_BUILD_GRADLE_REL
    if not build_gradle.is_file():
        return None
    text = build_gradle.read_text(encoding="utf-8", errors="replace")
    match = re.search(r'com\.pinterest\.ktlint:ktlint-cli:([^"\']+)', text)
    return match.group(1) if match else None


def parse_baseline_xml(path: Path) -> Dict[str, List[KtlintError]]:
    """Parse ktlint baseline.xml strictly, validating schema and attributes."""
    if not path.is_file():
        raise BaselineToolError("MISSING_BASELINE", f"Baseline file not found: '{path}'.")
    raw = path.read_text(encoding="utf-8")
    if not raw.strip():
        raise BaselineToolError("EMPTY_BASELINE", f"Baseline file is empty: '{path}'.")
    try:
        root_el = ET.fromstring(raw)
    except ET.ParseError as error:
        raise BaselineToolError(
            "MALFORMED_BASELINE_XML",
            f"Malformed baseline XML '{path}': {error}",
        ) from error
    if root_el.tag != "baseline":
        raise BaselineToolError(
            "INVALID_BASELINE_ROOT",
            f"Expected <baseline> root in '{path}', got <{root_el.tag}>.",
        )

    entries_by_file: Dict[str, List[KtlintError]] = {}
    for file_el in root_el.findall("file"):
        name = file_el.attrib.get("name")
        if not name:
            raise BaselineToolError(
                "INVALID_BASELINE_FILE",
                f"Baseline <file> element missing 'name' attribute in '{path}'.",
            )
        norm_name = name.replace("\\", "/")
        if norm_name in entries_by_file:
            raise BaselineToolError(
                "DUPLICATE_BASELINE_FILE",
                f"Duplicate <file name=\"{norm_name}\"> block in '{path}'.",
            )
        errors: List[KtlintError] = []
        for err_el in file_el.findall("error"):
            try:
                line = int(err_el.attrib["line"])
                col = int(err_el.attrib["column"])
                source = err_el.attrib["source"]
            except (KeyError, ValueError) as error:
                raise BaselineToolError(
                    "INVALID_BASELINE_ERROR",
                    f"Malformed <error> entry in baseline '{path}' for '{norm_name}'.",
                ) from error
            if line <= 0 or col <= 0 or not source:
                raise BaselineToolError(
                    "INVALID_BASELINE_ERROR",
                    f"Invalid coordinates or rule in baseline '{path}' for '{norm_name}'.",
                )
            errors.append(KtlintError(line=line, column=col, source=source))
        entries_by_file[norm_name] = errors
    return entries_by_file


def parse_checkstyle_report(path: Path, root: Path) -> Dict[str, List[KtlintError]]:
    """Parse ktlintCheckFull checkstyle XML report strictly."""
    if not path.is_file():
        raise BaselineToolError(
            "MISSING_REPORT",
            f"Diagnostic ktlint XML report not found: '{path}'. Run ./gradlew ktlintCheckFull first.",
        )
    raw = path.read_text(encoding="utf-8")
    if not raw.strip():
        raise BaselineToolError(
            "EMPTY_REPORT",
            f"Diagnostic ktlint XML report is empty: '{path}'. ktlint execution may have failed.",
        )
    try:
        root_el = ET.fromstring(raw)
    except ET.ParseError as error:
        raise BaselineToolError(
            "MALFORMED_REPORT_XML",
            f"Malformed or truncated checkstyle XML '{path}': {error}",
        ) from error
    if root_el.tag != "checkstyle":
        raise BaselineToolError(
            "INVALID_REPORT_ROOT",
            f"Expected <checkstyle> root in '{path}', got <{root_el.tag}>.",
        )

    resolved_root = root.resolve()
    root_prefix = resolved_root.as_posix().rstrip("/") + "/"
    entries_by_file: Dict[str, List[KtlintError]] = {}
    for file_el in root_el.findall("file"):
        raw_name = file_el.attrib.get("name")
        if not raw_name:
            raise BaselineToolError(
                "INVALID_REPORT_FILE",
                f"Report <file> element missing 'name' attribute in '{path}'.",
            )
        norm_raw = raw_name.replace("\\", "/")
        if norm_raw.startswith(root_prefix):
            rel_name = norm_raw[len(root_prefix):]
        elif Path(raw_name).is_absolute():
            try:
                rel_name = Path(raw_name).resolve().relative_to(resolved_root).as_posix()
            except ValueError:
                # Ignore files outside the root if any; still keep POSIX path for diagnostics.
                rel_name = norm_raw
        else:
            rel_name = norm_raw.lstrip("./")

        errors: List[KtlintError] = []
        for err_el in file_el.findall("error"):
            try:
                line = int(err_el.attrib["line"])
                col = int(err_el.attrib["column"])
                source = err_el.attrib["source"]
            except (KeyError, ValueError) as error:
                raise BaselineToolError(
                    "INVALID_REPORT_ERROR",
                    f"Malformed <error> entry in report '{path}' for '{rel_name}'.",
                ) from error
            if line <= 0 or col <= 0 or not source:
                raise BaselineToolError(
                    "INVALID_REPORT_ERROR",
                    f"Invalid coordinates or rule in report '{path}' for '{rel_name}'.",
                )
            errors.append(KtlintError(line=line, column=col, source=source))
        entries_by_file.setdefault(rel_name, []).extend(errors)
    return entries_by_file


def create_snapshot(
    root: Path,
    snapshot_dir: Path,
    files: Sequence[str],
    baseline_rel: str = DEFAULT_BASELINE_REL,
    editorconfig_rel: str = DEFAULT_EDITORCONFIG_REL,
    overwrite: bool = False,
) -> Dict[str, object]:
    """Capture working-copy files, matching baseline entries, and checksums."""
    if not files:
        raise BaselineToolError("NO_FILES", "At least one Kotlin file must be passed to snapshot.")
    if snapshot_dir.exists():
        if not overwrite:
            raise BaselineToolError(
                "SNAPSHOT_EXISTS",
                f"Snapshot directory already exists: '{snapshot_dir}'. Use --overwrite to replace.",
            )
        shutil.rmtree(snapshot_dir)

    baseline_path = root / baseline_rel
    baseline_data = parse_baseline_xml(baseline_path)
    baseline_hash = sha256_file(baseline_path)
    baseline_total = sum(len(items) for items in baseline_data.values())

    normalized_files: List[str] = []
    seen: Set[str] = set()
    for raw_file in files:
        rel = normalize_rel_path(raw_file, root)
        if rel in seen:
            raise BaselineToolError("DUPLICATE_FILE", f"Duplicate file in --files: '{rel}'.")
        if not rel.endswith(".kt") and not rel.endswith(".kts"):
            raise BaselineToolError(
                "NON_KOTLIN_FILE",
                f"Only Kotlin files (.kt/.kts) can be snapshotted, got '{rel}'.",
            )
        disk_path = root / rel
        if not disk_path.is_file():
            raise BaselineToolError("MISSING_SOURCE_FILE", f"Source file not found: '{disk_path}'.")
        seen.add(rel)
        normalized_files.append(rel)

    files_dir = snapshot_dir / "files"
    files_dir.mkdir(parents=True, exist_ok=True)
    shutil.copy2(baseline_path, snapshot_dir / "baseline.xml")

    editorconfig_path = root / editorconfig_rel
    editorconfig_hash = sha256_file(editorconfig_path) if editorconfig_path.is_file() else None

    file_records: List[Dict[str, object]] = []
    for index, rel in enumerate(sorted(normalized_files)):
        disk_path = root / rel
        content_bytes = disk_path.read_bytes()
        safe_name = f"{index:03d}_{Path(rel).name}"
        snap_file_rel = f"files/{safe_name}"
        (snapshot_dir / snap_file_rel).write_bytes(content_bytes)
        lines = content_bytes.decode("utf-8").splitlines()
        old_entries = baseline_data.get(rel, [])
        file_records.append(
            {
                "path": rel,
                "snapshot_file": snap_file_rel,
                "sha256": sha256_bytes(content_bytes),
                "line_count": len(lines),
                "baseline_entries": [entry.to_dict() for entry in old_entries],
            }
        )

    manifest: Dict[str, object] = {
        "tool_version": TOOL_VERSION,
        "schema_version": SCHEMA_VERSION,
        "created_at_utc": datetime.now(timezone.utc).isoformat(),
        "project_root": str(root.resolve()),
        "ktlint_version": detect_ktlint_version(root),
        "baseline_path": baseline_rel,
        "baseline_sha256": baseline_hash,
        "baseline_file_count": len(baseline_data),
        "baseline_total_entries": baseline_total,
        "editorconfig_path": editorconfig_rel,
        "editorconfig_sha256": editorconfig_hash,
        "files": file_records,
    }
    manifest_path = snapshot_dir / "manifest.json"
    manifest_path.write_text(
        json.dumps(manifest, indent=2, ensure_ascii=False, sort_keys=False) + "\n",
        encoding="utf-8",
    )
    return manifest


def load_and_verify_snapshot(snapshot_dir: Path) -> Dict[str, object]:
    """Load manifest.json and verify checksums of all stored snapshot artifacts."""
    manifest_path = snapshot_dir / "manifest.json"
    if not manifest_path.is_file():
        raise BaselineToolError(
            "MISSING_SNAPSHOT",
            f"Snapshot manifest not found: '{manifest_path}'.",
        )
    try:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except json.JSONDecodeError as error:
        raise BaselineToolError(
            "CORRUPT_MANIFEST",
            f"Corrupt snapshot manifest '{manifest_path}': {error}",
        ) from error

    if manifest.get("schema_version") != SCHEMA_VERSION:
        raise BaselineToolError(
            "UNSUPPORTED_SCHEMA",
            f"Unsupported snapshot schema_version: {manifest.get('schema_version')}.",
        )

    snap_baseline = snapshot_dir / "baseline.xml"
    if not snap_baseline.is_file():
        raise BaselineToolError(
            "CORRUPT_SNAPSHOT",
            f"Snapshot baseline copy missing: '{snap_baseline}'.",
        )
    if sha256_file(snap_baseline) != manifest.get("baseline_sha256"):
        raise BaselineToolError(
            "CORRUPT_SNAPSHOT",
            f"Snapshot baseline copy checksum mismatch in '{snapshot_dir}'.",
        )

    records = manifest.get("files")
    if not isinstance(records, list) or not records:
        raise BaselineToolError("CORRUPT_MANIFEST", "Snapshot manifest contains no files.")
    for record in records:
        snap_file = snapshot_dir / str(record["snapshot_file"])
        if not snap_file.is_file():
            raise BaselineToolError(
                "CORRUPT_SNAPSHOT",
                f"Missing snapshotted file '{snap_file}' for '{record.get('path')}'.",
            )
        if sha256_file(snap_file) != record.get("sha256"):
            raise BaselineToolError(
                "CORRUPT_SNAPSHOT",
                f"Checksum mismatch for snapshotted file '{record.get('path')}'.",
            )
    return manifest


def _context_window(lines: Sequence[str], line_no: int, radius: int = CONTEXT_RADIUS) -> Tuple[str, ...]:
    """Return surrounding lines [line_no - radius .. line_no + radius] (1-indexed)."""
    idx = line_no - 1
    start = max(0, idx - radius)
    end = min(len(lines), idx + radius + 1)
    prefix = ("<BOF>",) * max(0, radius - idx)
    suffix = ("<EOF>",) * max(0, (idx + radius + 1) - len(lines))
    return prefix + tuple(lines[start:end]) + suffix


def _build_line_mapping(
    old_lines: Sequence[str],
    new_lines: Sequence[str],
) -> Tuple[Dict[int, int], Dict[int, int]]:
    """Map 1-indexed equal lines new_line -> old_line and new_line -> equal_block_len."""
    matcher = difflib.SequenceMatcher(None, old_lines, new_lines, autojunk=False)
    new_to_old: Dict[int, int] = {}
    block_len_by_new: Dict[int, int] = {}
    for tag, i1, i2, j1, j2 in matcher.get_opcodes():
        if tag == "equal":
            block_len = i2 - i1
            for offset in range(block_len):
                new_line = j1 + offset + 1
                old_line = i1 + offset + 1
                new_to_old[new_line] = old_line
                block_len_by_new[new_line] = block_len
    return new_to_old, block_len_by_new


def _classify_existing_or_moved_file(
    target_path: str,
    mode: str,
    source_path: Optional[str],
    old_lines: Sequence[str],
    new_lines: Sequence[str],
    old_entries: Sequence[KtlintError],
    new_entries: Sequence[KtlintError],
    old_sha256: str,
    new_sha256: str,
) -> FileAnalysis:
    """Conservatively classify every finding using rule, coords, line text, and context."""
    analysis = FileAnalysis(
        path=target_path,
        mode=mode,
        source_path=source_path,
        old_baseline_count=len(old_entries),
        new_report_count=len(new_entries),
    )

    old_counts: Dict[str, int] = {}
    for text in old_lines:
        old_counts[text] = old_counts.get(text, 0) + 1
    new_counts: Dict[str, int] = {}
    for text in new_lines:
        new_counts[text] = new_counts.get(text, 0) + 1

    # Index old baseline entries by exact (line, column, source) and by (line, source)
    old_exact_counts: Dict[KtlintError, int] = {}
    old_by_line_and_rule: Dict[Tuple[int, str], List[int]] = {}
    for entry in old_entries:
        old_exact_counts[entry] = old_exact_counts.get(entry, 0) + 1
        old_by_line_and_rule.setdefault((entry.line, entry.source), []).append(entry.column)

    # Index old context windows for repeated-block ambiguity checks
    old_windows: Dict[Tuple[str, ...], List[int]] = {}
    for line_no in range(1, len(old_lines) + 1):
        win = _context_window(old_lines, line_no)
        old_windows.setdefault(win, []).append(line_no)

    new_to_old, block_len_by_new = _build_line_mapping(old_lines, new_lines)
    matched_old_lines: Set[int] = set(new_to_old.values())
    file_identical = (mode == "existing" and old_sha256 == new_sha256)

    consumed_old: Dict[KtlintError, int] = {}

    for finding in sorted(new_entries):
        line_text = new_lines[finding.line - 1] if 1 <= finding.line <= len(new_lines) else ""
        if finding.line not in new_to_old:
            analysis.new_violations.append(
                ClassifiedFinding(
                    category="new",
                    file_path=target_path,
                    line=finding.line,
                    column=finding.column,
                    source=finding.source,
                    reason="line added or modified",
                    line_text=line_text,
                )
            )
            continue

        old_line = new_to_old[finding.line]
        old_key = KtlintError(line=old_line, column=finding.column, source=finding.source)
        available = old_exact_counts.get(old_key, 0) - consumed_old.get(old_key, 0)

        if available <= 0:
            if (old_line, finding.source) in old_by_line_and_rule:
                reason = "unchanged line but column shifted compared to old baseline"
            else:
                reason = "finding appeared on unchanged line without matching old baseline entry"
            analysis.ambiguous.append(
                ClassifiedFinding(
                    category="ambiguous",
                    file_path=target_path,
                    line=finding.line,
                    column=finding.column,
                    source=finding.source,
                    old_line=old_line,
                    reason=reason,
                    line_text=line_text,
                )
            )
            continue

        # Exact (old_line, column, source) exists on an identical line in an equal block.
        # Now verify context conservatively for repeated lines.
        if not file_identical:
            is_unique_line = (old_counts.get(line_text, 0) == 1 and new_counts.get(line_text, 0) == 1)
            block_len = block_len_by_new[finding.line]
            old_win = _context_window(old_lines, old_line)
            new_win = _context_window(new_lines, finding.line)
            old_imm = _context_window(old_lines, old_line, radius=1)
            new_imm = _context_window(new_lines, finding.line, radius=1)

            ambiguous_reason: Optional[str] = None
            if not is_unique_line:
                if block_len < MIN_ANCHORED_EQUAL_BLOCK and old_imm != new_imm:
                    ambiguous_reason = (
                        "repeated identical line with changed adjacent context "
                        f"(equal block length={block_len})"
                    )
                elif mode == "moved" and block_len < MIN_ANCHORED_EQUAL_BLOCK:
                    ambiguous_reason = (
                        "moved repeated line lacks sufficient surrounding context anchor "
                        f"(equal block length={block_len})"
                    )
                else:
                    # Check if identical 5-line context appeared elsewhere in old file,
                    # was edited/deleted there, and had different baseline history.
                    same_win_old_lines = old_windows.get(old_win, [])
                    if len(same_win_old_lines) > 1:
                        unmatched_siblings = [
                            ln for ln in same_win_old_lines if ln not in matched_old_lines
                        ]
                        sibling_has_diff_history = any(
                            (
                                KtlintError(ln, finding.column, finding.source)
                                in old_exact_counts
                            )
                            != True
                            for ln in same_win_old_lines
                        )
                        if unmatched_siblings and sibling_has_diff_history:
                            ambiguous_reason = (
                                "duplicate identical context block with differing baseline history"
                            )
                        elif old_win != new_win and block_len < MIN_ANCHORED_EQUAL_BLOCK:
                            ambiguous_reason = (
                                "repeated line in ambiguous duplicated context with surrounding edit"
                            )

            if ambiguous_reason is not None:
                analysis.ambiguous.append(
                    ClassifiedFinding(
                        category="ambiguous",
                        file_path=target_path,
                        line=finding.line,
                        column=finding.column,
                        source=finding.source,
                        old_line=old_line,
                        reason=ambiguous_reason,
                        line_text=line_text,
                    )
                )
                continue

        consumed_old[old_key] = consumed_old.get(old_key, 0) + 1
        if mode == "existing" and finding.line == old_line:
            analysis.unchanged_historical.append(
                ClassifiedFinding(
                    category="unchanged_historical",
                    file_path=target_path,
                    line=finding.line,
                    column=finding.column,
                    source=finding.source,
                    old_line=old_line,
                    line_text=line_text,
                )
            )
        else:
            analysis.shifted_historical.append(
                ClassifiedFinding(
                    category="shifted_historical",
                    file_path=target_path,
                    line=finding.line,
                    column=finding.column,
                    source=finding.source,
                    old_line=old_line,
                    line_text=line_text,
                )
            )

    # Disappeared entries = old baseline entries not matched to surviving historical entries.
    remaining_old: Dict[KtlintError, int] = {}
    for entry in old_entries:
        remaining_old[entry] = remaining_old.get(entry, 0) + 1
    for entry, count in consumed_old.items():
        remaining_old[entry] = max(0, remaining_old.get(entry, 0) - count)
    for entry in sorted(remaining_old.keys()):
        for _ in range(remaining_old[entry]):
            old_text = old_lines[entry.line - 1] if 1 <= entry.line <= len(old_lines) else ""
            analysis.disappeared_historical.append(
                ClassifiedFinding(
                    category="disappeared_historical",
                    file_path=target_path,
                    line=entry.line,
                    column=entry.column,
                    source=entry.source,
                    old_line=entry.line,
                    reason="removed or fixed",
                    line_text=old_text,
                )
            )

    return analysis


def parse_move_specs(move_specs: Sequence[str], root: Path) -> Dict[str, str]:
    """Parse --move old=new pairs into {new_rel: old_rel}."""
    moves: Dict[str, str] = {}
    used_sources: Set[str] = set()
    for spec in move_specs:
        if "=" not in spec:
            raise BaselineToolError(
                "INVALID_MOVE_SPEC",
                f"Invalid --move specification '{spec}'. Expected OLD_PATH=NEW_PATH.",
            )
        raw_old, raw_new = spec.split("=", 1)
        old_rel = normalize_rel_path(raw_old, root)
        new_rel = normalize_rel_path(raw_new, root)
        if old_rel == new_rel:
            raise BaselineToolError("INVALID_MOVE_SPEC", f"--move source equals target: '{old_rel}'.")
        if new_rel in moves:
            raise BaselineToolError("DUPLICATE_MOVE_TARGET", f"Duplicate --move target: '{new_rel}'.")
        if old_rel in used_sources:
            raise BaselineToolError("DUPLICATE_MOVE_SOURCE", f"Duplicate --move source: '{old_rel}'.")
        moves[new_rel] = old_rel
        used_sources.add(old_rel)
    return moves


def analyze(
    root: Path,
    snapshot_dir: Path,
    baseline_rel: Optional[str] = None,
    report_rel: str = DEFAULT_REPORT_REL,
    files: Optional[Sequence[str]] = None,
    move_specs: Sequence[str] = (),
    new_files: Sequence[str] = (),
    check_mtime: bool = True,
) -> AnalysisReport:
    """Compare snapshot, current sources, current baseline, and ktlintCheckFull report."""
    manifest = load_and_verify_snapshot(snapshot_dir)
    effective_baseline_rel = baseline_rel or str(manifest["baseline_path"])
    baseline_path = root / effective_baseline_rel
    report_path = root / report_rel

    current_baseline = parse_baseline_xml(baseline_path)
    current_baseline_sha = sha256_file(baseline_path)
    if current_baseline_sha != manifest["baseline_sha256"]:
        raise BaselineToolError(
            "BASELINE_DRIFT",
            "Current baseline.xml checksum does not match snapshot baseline_sha256. "
            "Either baseline was already updated or modified externally; take a fresh snapshot.",
        )

    # Verify .editorconfig did not drift silently since snapshot.
    ec_rel = manifest.get("editorconfig_path")
    ec_expected = manifest.get("editorconfig_sha256")
    if ec_rel:
        ec_path = root / str(ec_rel)
        ec_actual = sha256_file(ec_path) if ec_path.is_file() else None
        if ec_actual != ec_expected:
            raise BaselineToolError(
                "CONFIG_DRIFT",
                f"EditorConfig '{ec_rel}' changed since snapshot. Re-snapshot before updating baseline.",
            )

    report_entries = parse_checkstyle_report(report_path, root)
    report_sha = sha256_file(report_path)
    report_mtime_ns = report_path.stat().st_mtime_ns
    manifest_mtime_ns = (snapshot_dir / "manifest.json").stat().st_mtime_ns

    snap_by_path: Dict[str, Dict[str, object]] = {
        str(rec["path"]): rec for rec in manifest["files"]  # type: ignore[index]
    }
    moves_new_to_old = parse_move_specs(move_specs, root)
    move_sources = set(moves_new_to_old.values())
    for new_rel, old_rel in moves_new_to_old.items():
        if old_rel not in snap_by_path:
            raise BaselineToolError(
                "UNSNAPSHOTTED_MOVE_SOURCE",
                f"--move source '{old_rel}' is not present in snapshot '{snapshot_dir}'.",
            )
        if not (root / new_rel).is_file():
            raise BaselineToolError(
                "MISSING_MOVE_TARGET",
                f"--move target '{new_rel}' does not exist on disk.",
            )

    explicit_new: List[str] = [normalize_rel_path(item, root) for item in new_files]
    for nf in explicit_new:
        if nf in snap_by_path:
            raise BaselineToolError(
                "NEW_FILE_IN_SNAPSHOT",
                f"File '{nf}' listed in --new-files already exists in snapshot.",
            )
        if nf in moves_new_to_old:
            raise BaselineToolError(
                "CONFLICTING_NEW_FILE",
                f"File '{nf}' cannot be listed in both --new-files and --move.",
            )

    if files:
        target_snap_paths = [normalize_rel_path(item, root) for item in files]
        for rel in target_snap_paths:
            if rel not in snap_by_path:
                raise BaselineToolError(
                    "UNSNAPSHOTTED_FILE",
                    f"Target file '{rel}' is not present in snapshot '{snapshot_dir}'.",
                )
    else:
        target_snap_paths = sorted(snap_by_path.keys())

    # Freshness check: report must not predate snapshot or any analyzed existing source file.
    if check_mtime:
        if report_mtime_ns < manifest_mtime_ns:
            raise BaselineToolError(
                "STALE_REPORT",
                f"Report '{report_path}' is older than snapshot manifest. Re-run ktlintCheckFull.",
            )
        files_to_check_mtime = list(target_snap_paths) + list(moves_new_to_old.keys()) + explicit_new
        for rel in files_to_check_mtime:
            disk_file = root / rel
            if disk_file.is_file() and disk_file.stat().st_mtime_ns > report_mtime_ns:
                raise BaselineToolError(
                    "STALE_REPORT",
                    f"Source file '{rel}' was modified after report '{report_path}'. "
                    "Re-run ktlintCheckFull before analyze/apply.",
                )

    # Completeness check: untouched baseline files that exist on disk and have entries
    # must still appear in ktlintCheckFull output (guards against partial or filtered reports).
    touched_paths = set(target_snap_paths) | set(moves_new_to_old.keys()) | move_sources | set(explicit_new)
    missing_untouched: List[str] = []
    for base_file, base_entries in current_baseline.items():
        if base_file in touched_paths or not base_entries:
            continue
        if (root / base_file).is_file() and base_file not in report_entries:
            missing_untouched.append(base_file)
    if missing_untouched:
        sample = ", ".join(sorted(missing_untouched)[:5])
        raise BaselineToolError(
            "INCOMPLETE_REPORT",
            f"Report '{report_path}' is missing {len(missing_untouched)} untouched baseline file(s) "
            f"(e.g. {sample}). Ensure you passed full ktlintCheckFull output, not a filtered/partial report.",
        )

    analyses: List[FileAnalysis] = []

    # 1. Existing or deleted snapshotted files
    for rel in sorted(target_snap_paths):
        rec = snap_by_path[rel]
        snap_file = snapshot_dir / str(rec["snapshot_file"])
        old_bytes = snap_file.read_bytes()
        old_lines = old_bytes.decode("utf-8").splitlines()
        old_entries = [KtlintError.from_dict(item) for item in rec["baseline_entries"]]  # type: ignore[index]
        disk_path = root / rel

        if not disk_path.is_file():
            # File was deleted (possibly moved via --move).
            if rel in report_entries and report_entries[rel]:
                raise BaselineToolError(
                    "STALE_REPORT",
                    f"Deleted file '{rel}' still has entries in report '{report_path}'. Re-run ktlintCheckFull.",
                )
            disappeared = [
                ClassifiedFinding(
                    category="disappeared_historical",
                    file_path=rel,
                    line=entry.line,
                    column=entry.column,
                    source=entry.source,
                    old_line=entry.line,
                    reason="file moved" if rel in move_sources else "file deleted",
                    line_text=old_lines[entry.line - 1] if 1 <= entry.line <= len(old_lines) else "",
                )
                for entry in sorted(old_entries)
            ]
            analyses.append(
                FileAnalysis(
                    path=rel,
                    mode="deleted",
                    old_baseline_count=len(old_entries),
                    new_report_count=0,
                    disappeared_historical=disappeared,
                )
            )
            continue

        new_bytes = disk_path.read_bytes()
        new_lines = new_bytes.decode("utf-8").splitlines()
        new_entries = report_entries.get(rel, [])
        analyses.append(
            _classify_existing_or_moved_file(
                target_path=rel,
                mode="existing",
                source_path=rel,
                old_lines=old_lines,
                new_lines=new_lines,
                old_entries=old_entries,
                new_entries=new_entries,
                old_sha256=str(rec["sha256"]),
                new_sha256=sha256_bytes(new_bytes),
            )
        )

    # 2. Explicitly moved destination files (--move old=new)
    for new_rel in sorted(moves_new_to_old.keys()):
        old_rel = moves_new_to_old[new_rel]
        rec = snap_by_path[old_rel]
        snap_file = snapshot_dir / str(rec["snapshot_file"])
        old_bytes = snap_file.read_bytes()
        old_lines = old_bytes.decode("utf-8").splitlines()
        old_entries = [KtlintError.from_dict(item) for item in rec["baseline_entries"]]  # type: ignore[index]
        new_bytes = (root / new_rel).read_bytes()
        new_lines = new_bytes.decode("utf-8").splitlines()
        new_entries = report_entries.get(new_rel, [])
        analyses.append(
            _classify_existing_or_moved_file(
                target_path=new_rel,
                mode="moved",
                source_path=old_rel,
                old_lines=old_lines,
                new_lines=new_lines,
                old_entries=old_entries,
                new_entries=new_entries,
                old_sha256=str(rec["sha256"]),
                new_sha256=sha256_bytes(new_bytes),
            )
        )

    # 3. Explicitly checked new files (must have 0 ktlint violations)
    #    Plus automatic detection of any undeclared files in report_entries not present in baseline.
    detected_untracked = sorted(
        rel
        for rel, errs in report_entries.items()
        if errs
        and rel not in current_baseline
        and rel not in touched_paths
        and (root / rel).is_file()
    )
    all_new_files = sorted(set(explicit_new) | set(detected_untracked))
    for nf in all_new_files:
        disk_path = root / nf
        if not disk_path.is_file():
            raise BaselineToolError("MISSING_SOURCE_FILE", f"New file not found: '{disk_path}'.")
        new_lines = disk_path.read_text(encoding="utf-8").splitlines()
        new_entries = report_entries.get(nf, [])
        reason = (
            "new file must comply with CODE_STYLE.md with 0 baseline entries"
            if nf in explicit_new
            else "untracked file with ktlint violations not present in baseline"
        )
        new_findings = [
            ClassifiedFinding(
                category="new",
                file_path=nf,
                line=entry.line,
                column=entry.column,
                source=entry.source,
                reason=reason,
                line_text=new_lines[entry.line - 1] if 1 <= entry.line <= len(new_lines) else "",
            )
            for entry in sorted(new_entries)
        ]
        analyses.append(
            FileAnalysis(
                path=nf,
                mode="new",
                old_baseline_count=0,
                new_report_count=len(new_entries),
                new_violations=new_findings,
            )
        )

    baseline_total_before = sum(len(items) for items in current_baseline.values())
    projected_total = baseline_total_before
    for item in analyses:
        if item.mode == "moved":
            # Destination did not previously hold baseline entries (unless overwriting existing).
            prev_dest = len(current_baseline.get(item.path, []))
            projected_total += len(item.surviving_historical) - prev_dest
        elif item.mode == "new":
            continue
        else:
            projected_total += len(item.surviving_historical) - item.old_baseline_count

    return AnalysisReport(
        tool_version=TOOL_VERSION,
        snapshot_dir=str(snapshot_dir),
        root_dir=str(root.resolve()),
        baseline_path=effective_baseline_rel,
        report_path=report_rel,
        baseline_sha256=current_baseline_sha,
        report_sha256=report_sha,
        baseline_total_before=baseline_total_before,
        baseline_total_after_if_applied=projected_total,
        files=analyses,
    )


def _format_file_block(rel_path: str, entries: Sequence[KtlintError]) -> str:
    escaped_name = escape(rel_path, {'"': "&quot;"})
    lines = [f'    <file name="{escaped_name}">']
    for entry in sorted(entries):
        escaped_src = escape(entry.source, {'"': "&quot;"})
        lines.append(
            f'        <error line="{entry.line}" column="{entry.column}" source="{escaped_src}" />'
        )
    lines.append("    </file>")
    return "\n".join(lines)


def _rewrite_baseline_surgically(
    raw_xml: str,
    updates: Dict[str, List[KtlintError]],
) -> str:
    """Update only specified <file> blocks in baseline XML, leaving all others byte-for-byte intact."""
    line_ending = "\r\n" if "\r\n" in raw_xml else "\n"
    normalized = raw_xml.replace("\r\n", "\n")

    # Replace or delete existing blocks for target files.
    remaining_inserts: Dict[str, List[KtlintError]] = {}
    for rel_path, entries in updates.items():
        escaped_name = re.escape(escape(rel_path, {'"': "&quot;"}))
        block_pattern = re.compile(
            r'    <file name="' + escaped_name + r'">\n(?:.*?\n)?    </file>\n?',
            re.DOTALL,
        )
        match = block_pattern.search(normalized)
        if match is not None:
            if entries:
                replacement = _format_file_block(rel_path, entries) + "\n"
            else:
                replacement = ""
            normalized = normalized[:match.start()] + replacement + normalized[match.end():]
        elif entries:
            remaining_inserts[rel_path] = entries

    # Insert any new blocks (only possible for explicit --move targets with proven historical entries)
    # in alphabetical order among existing <file> blocks.
    for rel_path in sorted(remaining_inserts.keys()):
        block_text = _format_file_block(rel_path, remaining_inserts[rel_path]) + "\n"
        insert_pos: Optional[int] = None
        for match in re.finditer(r'    <file name="([^"]+)">', normalized):
            if match.group(1) > rel_path:
                insert_pos = match.start()
                break
        if insert_pos is None:
            closing_pos = normalized.rfind("</baseline>")
            if closing_pos == -1:
                raise BaselineToolError("MALFORMED_BASELINE_XML", "Missing </baseline> closing tag.")
            insert_pos = closing_pos
        normalized = normalized[:insert_pos] + block_text + normalized[insert_pos:]

    return normalized.replace("\n", line_ending)


def _atomic_write_text(path: Path, content: str) -> None:
    """Atomically write UTF-8 content to path using temp file + fsync + os.replace."""
    parent = path.parent
    parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=f".{path.name}.", suffix=".tmp", dir=str(parent))
    tmp_path = Path(tmp_name)
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="") as handle:
            handle.write(content)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(str(tmp_path), str(path))
    except Exception:
        if tmp_path.exists():
            tmp_path.unlink()
        raise


def apply_updates(
    root: Path,
    snapshot_dir: Path,
    baseline_rel: Optional[str] = None,
    report_rel: str = DEFAULT_REPORT_REL,
    files: Optional[Sequence[str]] = None,
    move_specs: Sequence[str] = (),
    new_files: Sequence[str] = (),
    backup_path: Optional[Path] = None,
    check_mtime: bool = True,
) -> Tuple[AnalysisReport, Path, str]:
    """Validate everything via analyze() and surgically apply proven historical updates."""
    analysis = analyze(
        root=root,
        snapshot_dir=snapshot_dir,
        baseline_rel=baseline_rel,
        report_rel=report_rel,
        files=files,
        move_specs=move_specs,
        new_files=new_files,
        check_mtime=check_mtime,
    )
    if not analysis.apply_allowed:
        raise BaselineToolError(
            "APPLY_BLOCKED",
            f"Refusing to update baseline: found {analysis.total_new} new and "
            f"{analysis.total_ambiguous} ambiguous violation(s). Fix them in code first.",
        )

    baseline_path = root / analysis.baseline_path
    before_parsed = parse_baseline_xml(baseline_path)
    raw_before = baseline_path.read_text(encoding="utf-8")

    # Never touch baseline for brand-new files.
    updates: Dict[str, List[KtlintError]] = {}
    for item in analysis.files:
        if item.mode == "new":
            continue
        updates[item.path] = item.surviving_historical

    rewritten = _rewrite_baseline_surgically(raw_before, updates)

    # Validate rewritten XML in memory before touching disk.
    try:
        ET.fromstring(rewritten)
    except ET.ParseError as error:
        raise BaselineToolError(
            "INTERNAL_XML_ERROR",
            f"Generated baseline XML failed validation: {error}",
        ) from error

    # Create local backup before modifying baseline.xml.
    if backup_path is None:
        stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
        backup_path = snapshot_dir / f"baseline.backup.{stamp}.xml"
    backup_path.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(baseline_path, backup_path)

    _atomic_write_text(baseline_path, rewritten)

    # Post-write integrity check: untouched files must be identical, target counts exact.
    after_parsed = parse_baseline_xml(baseline_path)
    for untouched_file, entries in before_parsed.items():
        if untouched_file in updates:
            continue
        if after_parsed.get(untouched_file) != entries:
            raise BaselineToolError(
                "POST_WRITE_MISMATCH",
                f"Untouched file '{untouched_file}' changed unexpectedly; backup at '{backup_path}'.",
            )
    after_total = sum(len(entries) for entries in after_parsed.values())
    if after_total != analysis.baseline_total_after_if_applied:
        raise BaselineToolError(
            "POST_WRITE_COUNT_MISMATCH",
            f"Expected {analysis.baseline_total_after_if_applied} baseline entries after apply, "
            f"got {after_total}; backup at '{backup_path}'.",
        )
    return analysis, backup_path, sha256_file(baseline_path)


def format_human_report(report: AnalysisReport) -> str:
    """Render deterministic human-readable analysis summary."""
    lines = [
        f"ktlint_baseline v{report.tool_version}",
        f"  baseline: {report.baseline_path} ({report.baseline_total_before} -> "
        f"{report.baseline_total_after_if_applied}, "
        f"delta={report.baseline_total_after_if_applied - report.baseline_total_before:+d})",
        f"  report:   {report.report_path}",
        f"  totals:   unchanged={report.total_unchanged} shifted={report.total_shifted} "
        f"disappeared={report.total_disappeared} new={report.total_new} "
        f"ambiguous={report.total_ambiguous}",
        f"  apply_allowed: {'YES' if report.apply_allowed else 'NO'}",
        "",
        "Per-file breakdown:",
    ]
    for item in report.files:
        origin = f" (from {item.source_path})" if item.mode == "moved" and item.source_path else ""
        lines.append(
            f"  - [{item.mode}] {item.path}{origin}: "
            f"old={item.old_baseline_count} report={item.new_report_count} "
            f"unchanged={len(item.unchanged_historical)} shifted={len(item.shifted_historical)} "
            f"disappeared={len(item.disappeared_historical)} new={len(item.new_violations)} "
            f"ambiguous={len(item.ambiguous)}"
        )
        for detail in item.new_violations[:20]:
            lines.append(
                f"      NEW       L{detail.line}:{detail.column} {detail.source} "
                f"({detail.reason})"
            )
        if len(item.new_violations) > 20:
            lines.append(f"      ... and {len(item.new_violations) - 20} more NEW finding(s)")
        for detail in item.ambiguous[:20]:
            old_ref = f" (old L{detail.old_line})" if detail.old_line is not None else ""
            lines.append(
                f"      AMBIGUOUS L{detail.line}:{detail.column}{old_ref} {detail.source} "
                f"({detail.reason})"
            )
        if len(item.ambiguous) > 20:
            lines.append(f"      ... and {len(item.ambiguous) - 20} more AMBIGUOUS finding(s)")
    return "\n".join(lines)


def build_parser() -> argparse.ArgumentParser:
    default_root = Path(__file__).resolve().parents[1]
    parser = argparse.ArgumentParser(
        prog="ktlint_baseline.py",
        description="Safe evidence-based ktlint baseline maintenance CLI (Python stdlib only).",
    )
    parser.add_argument("--version", action="version", version=f"%(prog)s {TOOL_VERSION}")

    subparsers = parser.add_subparsers(dest="command", required=True)

    # snapshot
    snap = subparsers.add_parser("snapshot", help="Save pre-refactoring file and baseline snapshot.")
    snap.add_argument("--root", type=Path, default=default_root, help="Project root directory.")
    snap.add_argument("--snapshot", type=Path, required=True, help="Snapshot directory to create.")
    snap.add_argument("--baseline", default=DEFAULT_BASELINE_REL, help="Relative path to baseline.xml.")
    snap.add_argument(
        "--editorconfig",
        default=DEFAULT_EDITORCONFIG_REL,
        help="Relative path to .editorconfig.",
    )
    snap.add_argument("--files", nargs="+", required=True, help="Kotlin files to snapshot.")
    snap.add_argument("--overwrite", action="store_true", help="Overwrite existing snapshot directory.")

    # analyze & apply share most options
    for name, help_text in [
        ("analyze", "Classify findings against snapshot without modifying baseline.xml."),
        ("apply", "Validate and atomically update allowed <file> blocks in baseline.xml."),
    ]:
        sub = subparsers.add_parser(name, help=help_text)
        sub.add_argument("--root", type=Path, default=default_root, help="Project root directory.")
        sub.add_argument("--snapshot", type=Path, required=True, help="Existing snapshot directory.")
        sub.add_argument("--baseline", default=None, help="Override relative path to baseline.xml.")
        sub.add_argument("--report", default=DEFAULT_REPORT_REL, help="Relative path to ktlint-full.xml.")
        sub.add_argument(
            "--files",
            nargs="+",
            default=None,
            help="Optional subset of snapshotted files to analyze/update.",
        )
        sub.add_argument(
            "--move",
            action="append",
            default=[],
            metavar="OLD=NEW",
            help="Explicitly map a snapshotted file to a moved/extracted target path.",
        )
        sub.add_argument(
            "--new-files",
            nargs="+",
            default=[],
            help="Explicitly verify newly created files have 0 ktlint violations.",
        )
        sub.add_argument("--json-out", type=Path, default=None, help="Write JSON report to path.")
        if name == "apply":
            sub.add_argument(
                "--backup",
                type=Path,
                default=None,
                help="Explicit backup path for baseline.xml before writing.",
            )

    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        if args.command == "snapshot":
            manifest = create_snapshot(
                root=args.root,
                snapshot_dir=args.snapshot,
                files=args.files,
                baseline_rel=args.baseline,
                editorconfig_rel=args.editorconfig,
                overwrite=args.overwrite,
            )
            print(
                f"Snapshot saved to {args.snapshot}: "
                f"{len(manifest['files'])} file(s), "  # type: ignore[arg-type]
                f"baseline={manifest['baseline_total_entries']} entries "
                f"(sha256={str(manifest['baseline_sha256'])[:12]}...)"
            )
            return EXIT_OK

        if args.command == "analyze":
            report = analyze(
                root=args.root,
                snapshot_dir=args.snapshot,
                baseline_rel=args.baseline,
                report_rel=args.report,
                files=args.files,
                move_specs=args.move,
                new_files=args.new_files,
            )
            print(format_human_report(report))
            if args.json_out is not None:
                args.json_out.parent.mkdir(parents=True, exist_ok=True)
                args.json_out.write_text(
                    json.dumps(report.to_dict(), indent=2, ensure_ascii=False) + "\n",
                    encoding="utf-8",
                )
            return EXIT_OK if report.apply_allowed else EXIT_FINDINGS_BLOCKED

        if args.command == "apply":
            report, backup_path, new_sha = apply_updates(
                root=args.root,
                snapshot_dir=args.snapshot,
                baseline_rel=args.baseline,
                report_rel=args.report,
                files=args.files,
                move_specs=args.move,
                new_files=args.new_files,
                backup_path=args.backup,
            )
            print(format_human_report(report))
            print(
                f"\nApplied cleanly: backup={backup_path}, "
                f"new_baseline_sha256={new_sha[:12]}..."
            )
            if args.json_out is not None:
                payload = report.to_dict()
                payload["applied"] = True
                payload["backup_path"] = str(backup_path)
                payload["new_baseline_sha256"] = new_sha
                args.json_out.parent.mkdir(parents=True, exist_ok=True)
                args.json_out.write_text(
                    json.dumps(payload, indent=2, ensure_ascii=False) + "\n",
                    encoding="utf-8",
                )
            return EXIT_OK
    except BaselineToolError as error:
        print(f"ERROR [{error.code}]: {error.message}", file=sys.stderr)
        return EXIT_VALIDATION_ERROR
    return EXIT_VALIDATION_ERROR


if __name__ == "__main__":
    raise SystemExit(main())
