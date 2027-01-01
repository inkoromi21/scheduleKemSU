#!/usr/bin/env python3
"""Static architectural boundary checker for Kemsu Schedule (I.3a.27).

Performs lexical + structural Kotlin analysis with a cross-file symbol index
(Python 3.9+ stdlib only, no external dependencies, non-mutating).

Resolves:
  - regular imports and aliased imports (`import a.b.C as Alias`)
  - wildcard imports (`import a.b.*`) against indexed packages and known external symbols
  - fully-qualified names (`a.b.C`, `a.b.C(...)`, `a.b.C.member`)
  - same-package references without imports and scoped nested/local declarations
  - constructor/factory calls, supertypes, typealiases, parameter/property/return types,
    annotations, extension receivers, callable/class references, and string templates (`${...}`, `$id`)
  - ignores line comments, nested block comments, char literals, and plain string literal text

Exit codes:
  0 - all architectural rules passed
  1 - one or more architectural violations detected
  2 - configuration, input, or internal analyzer error (never treated as pass)
"""

from __future__ import annotations

import argparse
from collections import defaultdict
from dataclasses import dataclass, field
import json
from pathlib import Path
import sys
from typing import Dict, Iterable, List, Optional, Sequence, Set, Tuple

EXIT_OK = 0
EXIT_VIOLATIONS = 1
EXIT_ERROR = 2

KNOWN_EXTERNAL_ROOTS = (
    "android.",
    "androidx.",
    "io.ktor.",
    "okhttp3.",
    "java.",
    "javax.",
    "kotlin.",
    "kotlinx.",
    "com.",
    "org.",
    "net.",
)

KOTLIN_KEYWORDS = frozenset(
    {
        "abstract",
        "actual",
        "annotation",
        "as",
        "break",
        "by",
        "catch",
        "class",
        "companion",
        "const",
        "constructor",
        "continue",
        "crossinline",
        "data",
        "delegate",
        "do",
        "dynamic",
        "else",
        "enum",
        "expect",
        "external",
        "false",
        "field",
        "file",
        "final",
        "finally",
        "for",
        "fun",
        "get",
        "if",
        "import",
        "in",
        "infix",
        "init",
        "inline",
        "inner",
        "interface",
        "internal",
        "is",
        "it",
        "lateinit",
        "noinline",
        "null",
        "object",
        "open",
        "operator",
        "out",
        "override",
        "package",
        "param",
        "private",
        "property",
        "protected",
        "public",
        "receiver",
        "reified",
        "return",
        "sealed",
        "set",
        "setparam",
        "super",
        "suspend",
        "tailrec",
        "this",
        "throw",
        "true",
        "try",
        "typealias",
        "typeof",
        "val",
        "value",
        "var",
        "vararg",
        "when",
        "where",
        "while",
    }
)

MODIFIER_KEYWORDS = frozenset(
    {
        "abstract",
        "actual",
        "annotation",
        "companion",
        "const",
        "crossinline",
        "data",
        "enum",
        "expect",
        "external",
        "final",
        "infix",
        "inline",
        "inner",
        "internal",
        "lateinit",
        "noinline",
        "open",
        "operator",
        "out",
        "override",
        "private",
        "protected",
        "public",
        "reified",
        "sealed",
        "suspend",
        "tailrec",
        "value",
        "vararg",
    }
)

VALID_RULE_IDS = frozenset(
    {
        "VM_NO_VM_DEPENDENCY",
        "NO_DATA_DOMAIN_TO_PRESENTATION_UI",
        "VM_NO_DIRECT_INFRA",
        "UI_NO_INFRASTRUCTURE",
        "VIEWMODEL_AND_NAV_BINDING_POINTS",
        "SINGLE_PRODUCTION_CREATION_POINTS",
        "NO_REMOVED_LEGACY_SYMBOLS",
        "PACKAGE_DIRECTION_AND_CYCLES",
        "KMP_PORTABLE_NO_PLATFORM",
    }
)

VIEWMODEL_BASES = frozenset(
    {
        "androidx.lifecycle.ViewModel",
        "androidx.lifecycle.AndroidViewModel",
    }
)

# Default-imported Kotlin / java.lang types that must never be resolved through external wildcards.
KOTLIN_STDLIB_DEFAULT_TYPES = frozenset(
    {
        "Annotation",
        "Any",
        "Array",
        "AutoCloseable",
        "Boolean",
        "BooleanArray",
        "Byte",
        "ByteArray",
        "Char",
        "CharArray",
        "CharSequence",
        "Class",
        "Collection",
        "Comparable",
        "Deprecated",
        "Double",
        "DoubleArray",
        "Enum",
        "Error",
        "Exception",
        "Float",
        "FloatArray",
        "Function",
        "IllegalArgumentException",
        "IllegalStateException",
        "IndexOutOfBoundsException",
        "Int",
        "IntArray",
        "Iterable",
        "JvmField",
        "JvmName",
        "JvmOverloads",
        "JvmStatic",
        "KClass",
        "Lazy",
        "List",
        "Long",
        "LongArray",
        "Map",
        "Math",
        "MutableCollection",
        "MutableIterable",
        "MutableList",
        "MutableMap",
        "MutableSet",
        "NoSuchElementException",
        "Nothing",
        "NullPointerException",
        "Number",
        "NumberFormatException",
        "Object",
        "OptIn",
        "Pair",
        "PublishedApi",
        "RequiresOptIn",
        "Result",
        "Runnable",
        "RuntimeException",
        "Sequence",
        "Set",
        "Short",
        "ShortArray",
        "String",
        "StringBuilder",
        "Suppress",
        "System",
        "Thread",
        "Throwable",
        "Triple",
        "UByte",
        "UInt",
        "ULong",
        "UShort",
        "Unit",
        "UnsupportedOperationException",
        "Volatile",
    }
)

# Known architecturally relevant external symbols that may be imported via external `.*` wildcards.
KNOWN_EXTERNAL_WILDCARD_SYMBOLS: Dict[str, frozenset[str]] = {
    "android.app": frozenset({"Activity", "Application"}),
    "android.content": frozenset({"Context", "Intent", "SharedPreferences"}),
    "android.graphics": frozenset({"Bitmap", "BitmapFactory"}),
    "android.net": frozenset({"ConnectivityManager", "Network", "Uri"}),
    "android.util": frozenset({"Base64", "Log"}),
    "androidx.activity": frozenset({"ComponentActivity", "viewModels"}),
    "androidx.compose.runtime": frozenset({"Composable"}),
    "androidx.lifecycle": frozenset(
        {"AndroidViewModel", "SavedStateHandle", "ViewModel", "ViewModelProvider"}
    ),
    "androidx.lifecycle.viewmodel.compose": frozenset({"viewModel"}),
    "androidx.navigation": frozenset({"NavBackStackEntry", "NavController", "NavHostController"}),
    "androidx.room": frozenset({"Dao", "Database", "Entity", "Room", "RoomDatabase"}),
}


class AnalyzerError(Exception):
    """Raised on configuration, filesystem, or analyzer failures."""


@dataclass(frozen=True)
class Token:
    kind: str  # IDENT, NUMBER, STRING, CHAR, OP, NEWLINE
    text: str
    line: int
    col: int


@dataclass(frozen=True)
class ImportSpec:
    fqn: str
    alias: Optional[str]
    is_wildcard: bool
    line: int

    @property
    def local_name(self) -> Optional[str]:
        if self.is_wildcard:
            return None
        if self.alias:
            return self.alias
        return self.fqn.rsplit(".", 1)[-1]


@dataclass(frozen=True)
class SymbolDecl:
    name: str
    fqn: str
    kind: str  # class, interface, object, fun, val, var, typealias
    file_rel: str
    package: str
    line: int
    visibility: str  # public, internal, private, protected
    is_top_level: bool
    annotations: Tuple[str, ...] = ()
    raw_supertypes: Tuple[str, ...] = ()
    alias_target_raw: Optional[str] = None
    owner_fqn: Optional[str] = None
    is_local: bool = False


@dataclass(frozen=True)
class SymbolRef:
    file_rel: str
    line: int
    raw: str
    fqn: str
    kind: str  # import, type, call, member, callable_ref, class_ref, annotation, identifier
    arg_count: Optional[int] = None
    member_name: Optional[str] = None
    is_supertype: bool = False
    enclosing_top_decl: Optional[str] = None


@dataclass
class ParsedFile:
    file_rel: str
    package: str
    tokens: List[Token]
    imports: List[ImportSpec]
    declarations: List[SymbolDecl]
    body_start_index: int
    references: List[SymbolRef] = field(default_factory=list)


@dataclass(frozen=True)
class Violation:
    rule: str
    file_rel: str
    line: int
    dependency: str
    reason: str

    def format_text(self) -> str:
        loc = f"{self.file_rel}:{self.line}" if self.line > 0 else self.file_rel
        return f"[{self.rule}] {loc} -> {self.dependency} | {self.reason}"

    def to_dict(self) -> Dict[str, object]:
        return {
            "rule": self.rule,
            "file": self.file_rel,
            "line": self.line,
            "dependency": self.dependency,
            "reason": self.reason,
        }


def tokenize_kotlin(source: str) -> List[Token]:
    """Tokenize Kotlin source, stripping comments/plain string text while tokenizing templates."""
    tokens: List[Token] = []
    index = 0
    length = len(source)
    line = 1
    col = 1

    def advance_char() -> str:
        nonlocal index, line, col
        ch = source[index]
        index += 1
        if ch == "\n":
            line += 1
            col = 1
        else:
            col += 1
        return ch

    def scan_string(is_raw: bool) -> None:
        nonlocal index, line, col
        start_line, start_col = line, col
        quote_len = 3 if is_raw else 1
        index += quote_len
        col += quote_len
        tokens.append(Token("STRING", '""""""' if is_raw else '""', start_line, start_col))

        while index < length:
            if is_raw:
                if source[index : index + 3] == '"""':
                    # Consume trailing quotes when 4+ quotes terminate a raw string literal.
                    while index + 3 < length and source[index + 3] == '"':
                        index += 1
                        col += 1
                    index += 3
                    col += 3
                    return
            else:
                if source[index] == '"':
                    index += 1
                    col += 1
                    return
                if source[index] == "\\" and index + 1 < length:
                    # Escaped character (including `\"`, `\\`, `\$`): stays literal text.
                    advance_char()
                    advance_char()
                    continue

            if source[index] == "$":
                if index + 1 < length and source[index + 1] == "{":
                    tpl_line, tpl_col = line, col
                    index += 2
                    col += 2
                    tokens.append(Token("TEMPLATE", "${", tpl_line, tpl_col))
                    scan_tokens(stop_at_rbrace=True)
                    tokens.append(Token("TEMPLATE", "}$", line, col))
                    continue
                if index + 1 < length and (source[index + 1].isalpha() or source[index + 1] == "_"):
                    tpl_line, tpl_col = line, col
                    index += 1
                    col += 1
                    ident_start = index
                    ident_col = col
                    while index < length and (source[index].isalnum() or source[index] == "_"):
                        index += 1
                        col += 1
                    tokens.append(Token("TEMPLATE", "$", tpl_line, tpl_col))
                    tokens.append(Token("IDENT", source[ident_start:index], tpl_line, ident_col))
                    tokens.append(Token("TEMPLATE", "}$", tpl_line, col))
                    continue

            advance_char()

    def scan_tokens(stop_at_rbrace: bool = False) -> None:
        nonlocal index, line, col
        nested_brace_depth = 0
        while index < length:
            ch = source[index]

            if ch == "\r":
                index += 1
                if index < length and source[index] == "\n":
                    index += 1
                tokens.append(Token("NEWLINE", "\n", line, col))
                line += 1
                col = 1
                continue

            if ch == "\n":
                tokens.append(Token("NEWLINE", "\n", line, col))
                index += 1
                line += 1
                col = 1
                continue

            if ch in (" ", "\t", "\f"):
                index += 1
                col += 1
                continue

            # Single-line comment
            if ch == "/" and index + 1 < length and source[index + 1] == "/":
                index += 2
                col += 2
                while index < length and source[index] not in ("\n", "\r"):
                    index += 1
                    col += 1
                continue

            # Nested block comment
            if ch == "/" and index + 1 < length and source[index + 1] == "*":
                depth = 1
                index += 2
                col += 2
                while index < length and depth > 0:
                    if source[index] == "/" and index + 1 < length and source[index + 1] == "*":
                        depth += 1
                        index += 2
                        col += 2
                    elif source[index] == "*" and index + 1 < length and source[index + 1] == "/":
                        depth -= 1
                        index += 2
                        col += 2
                    elif source[index] == "\n":
                        index += 1
                        line += 1
                        col = 1
                    else:
                        index += 1
                        col += 1
                continue

            # String literals (raw triple-quoted or regular) with template tokenization
            if ch == '"' and source[index : index + 3] == '"""':
                scan_string(is_raw=True)
                continue
            if ch == '"':
                scan_string(is_raw=False)
                continue

            # Character literal
            if ch == "'":
                start_line, start_col = line, col
                index += 1
                col += 1
                while index < length and source[index] != "'":
                    if source[index] == "\\" and index + 1 < length:
                        index += 2
                        col += 2
                    elif source[index] == "\n":
                        break
                    else:
                        index += 1
                        col += 1
                if index < length and source[index] == "'":
                    index += 1
                    col += 1
                tokens.append(Token("CHAR", "''", start_line, start_col))
                continue

            # Backticked identifier
            if ch == "`":
                start_line, start_col = line, col
                index += 1
                col += 1
                chars: List[str] = []
                while index < length and source[index] != "`" and source[index] != "\n":
                    chars.append(source[index])
                    index += 1
                    col += 1
                if index < length and source[index] == "`":
                    index += 1
                    col += 1
                tokens.append(Token("IDENT", "".join(chars), start_line, start_col))
                continue

            # Regular identifier
            if ch.isalpha() or ch == "_":
                start = index
                start_col = col
                while index < length and (source[index].isalnum() or source[index] == "_"):
                    index += 1
                    col += 1
                tokens.append(Token("IDENT", source[start:index], line, start_col))
                continue

            # Numeric literal
            if ch.isdigit():
                start = index
                start_col = col
                while index < length and (source[index].isalnum() or source[index] == "_"):
                    index += 1
                    col += 1
                # Consume decimal fraction if followed by digit (not member call like 1.toLong())
                if index + 1 < length and source[index] == "." and source[index + 1].isdigit():
                    index += 1
                    col += 1
                    while index < length and (source[index].isalnum() or source[index] == "_"):
                        index += 1
                        col += 1
                tokens.append(Token("NUMBER", source[start:index], line, start_col))
                continue

            if stop_at_rbrace:
                if ch == "{":
                    nested_brace_depth += 1
                elif ch == "}":
                    if nested_brace_depth == 0:
                        index += 1
                        col += 1
                        return
                    nested_brace_depth -= 1

            # Multi-character operators
            two = source[index : index + 2]
            if two in (
                "::",
                "->",
                "?.",
                "!!",
                "..",
                "==",
                "!=",
                "<=",
                ">=",
                "&&",
                "||",
                "?:",
                "+=",
                "-=",
                "*=",
                "/=",
            ):
                tokens.append(Token("OP", two, line, col))
                index += 2
                col += 2
                continue

            tokens.append(Token("OP", ch, line, col))
            index += 1
            col += 1

    scan_tokens(stop_at_rbrace=False)
    return tokens


def _skip_newlines(tokens: Sequence[Token], idx: int) -> int:
    while idx < len(tokens) and tokens[idx].kind == "NEWLINE":
        idx += 1
    return idx


def _skip_balanced(tokens: Sequence[Token], idx: int, open_op: str, close_op: str) -> int:
    if idx >= len(tokens) or tokens[idx].text != open_op:
        return idx
    depth = 0
    while idx < len(tokens):
        text = tokens[idx].text
        if text == open_op:
            depth += 1
        elif text == close_op:
            depth -= 1
            if depth == 0:
                return idx + 1
        idx += 1
    return idx


def _read_dotted_ident(tokens: Sequence[Token], idx: int) -> Tuple[Optional[str], int]:
    if idx >= len(tokens) or tokens[idx].kind != "IDENT":
        return None, idx
    parts = [tokens[idx].text]
    idx += 1
    while idx + 1 < len(tokens) and tokens[idx].text == ".":
        nxt = tokens[idx + 1]
        if nxt.kind == "IDENT":
            parts.append(nxt.text)
            idx += 2
        elif nxt.text == "*":
            parts.append("*")
            idx += 2
            break
        else:
            break
    return ".".join(parts), idx


def _extract_supertypes(tokens: Sequence[Token], idx: int) -> Tuple[Tuple[str, ...], int]:
    """Read supertype names after `:` in a class/interface/object header."""
    supertypes: List[str] = []
    idx = _skip_newlines(tokens, idx)
    while idx < len(tokens):
        tok = tokens[idx]
        if tok.text in ("{", "where", ";"):
            break
        if tok.kind == "NEWLINE":
            look = _skip_newlines(tokens, idx)
            if look >= len(tokens) or tokens[look].text in ("{", "where") or tokens[look].text in (
                "class",
                "interface",
                "object",
                "fun",
                "val",
                "var",
                "typealias",
                "private",
                "internal",
                "public",
                "protected",
                "@",
            ):
                break
            idx = look
            continue
        if tok.kind == "IDENT":
            name, next_idx = _read_dotted_ident(tokens, idx)
            if name and name not in KOTLIN_KEYWORDS:
                supertypes.append(name)
            idx = next_idx
            # Skip generic args `<...>`, constructor call `(...)`, or `by expr`
            if idx < len(tokens) and tokens[idx].text == "<":
                idx = _skip_balanced(tokens, idx, "<", ">")
            if idx < len(tokens) and tokens[idx].text == "(":
                idx = _skip_balanced(tokens, idx, "(", ")")
            idx = _skip_newlines(tokens, idx)
            if idx < len(tokens) and tokens[idx].text == "by":
                idx += 1
                while idx < len(tokens) and tokens[idx].text not in (",", "{", "where", ";"):
                    if tokens[idx].text == "(":
                        idx = _skip_balanced(tokens, idx, "(", ")")
                    elif tokens[idx].text == "<":
                        idx = _skip_balanced(tokens, idx, "<", ">")
                    else:
                        idx += 1
            idx = _skip_newlines(tokens, idx)
            if idx < len(tokens) and tokens[idx].text == ",":
                idx += 1
                idx = _skip_newlines(tokens, idx)
                continue
            break
        idx += 1
    return tuple(supertypes), idx


def _is_likely_generic_open(tokens: Sequence[Token], idx: int) -> bool:
    """Heuristic to distinguish `<TypeArg>` from comparison `a < b`."""
    if idx >= len(tokens) or tokens[idx].text != "<":
        return False
    depth = 0
    scan = idx
    steps = 0
    while scan < len(tokens) and steps < 80:
        t = tokens[scan]
        if t.text == "<":
            depth += 1
        elif t.text == ">":
            depth -= 1
            if depth == 0:
                return True
        elif t.text in (";", "{", "}", "==", "!=", "&&", "||") or (
            t.kind == "IDENT" and t.text in ("return", "if", "for", "while", "when", "val", "var", "fun")
        ):
            return False
        scan += 1
        steps += 1
    return False


def _count_call_args(tokens: Sequence[Token], open_paren_idx: int) -> int:
    """Count top-level arguments inside `(...)` starting at `open_paren_idx`."""
    if open_paren_idx >= len(tokens) or tokens[open_paren_idx].text != "(":
        return 0
    idx = _skip_newlines(tokens, open_paren_idx + 1)
    if idx < len(tokens) and tokens[idx].text == ")":
        return 0
    depth_paren = 1
    depth_bracket = 0
    depth_brace = 0
    depth_angle = 0
    args = 1
    last_was_comma = False
    while idx < len(tokens) and depth_paren > 0:
        text = tokens[idx].text
        if text == "(":
            depth_paren += 1
            last_was_comma = False
        elif text == ")":
            depth_paren -= 1
            if depth_paren == 0:
                if last_was_comma:
                    args -= 1
                break
            last_was_comma = False
        elif text == "[":
            depth_bracket += 1
            last_was_comma = False
        elif text == "]":
            depth_bracket = max(0, depth_bracket - 1)
            last_was_comma = False
        elif text == "{":
            depth_brace += 1
            last_was_comma = False
        elif text == "}":
            depth_brace = max(0, depth_brace - 1)
            last_was_comma = False
        elif text == "<" and depth_paren == 1 and depth_bracket == 0 and depth_brace == 0 and _is_likely_generic_open(tokens, idx):
            depth_angle += 1
            last_was_comma = False
        elif text == ">" and depth_angle > 0:
            depth_angle -= 1
            last_was_comma = False
        elif (
            text == ","
            and depth_paren == 1
            and depth_bracket == 0
            and depth_brace == 0
            and depth_angle == 0
        ):
            args += 1
            last_was_comma = True
        elif tokens[idx].kind != "NEWLINE":
            last_was_comma = False
        idx += 1
    return args


def parse_kotlin_file(file_rel: str, source: str) -> ParsedFile:
    """Parse package, imports, and top-level/nested declarations from a Kotlin file."""
    tokens = tokenize_kotlin(source)
    package = ""
    imports: List[ImportSpec] = []
    declarations: List[SymbolDecl] = []

    idx = 0
    n = len(tokens)

    # Skip leading file annotations (@file:Suppress(...)) and newlines
    while idx < n:
        idx = _skip_newlines(tokens, idx)
        if idx >= n:
            break
        if tokens[idx].text == "@":
            # Only skip @file:... before package
            if idx + 2 < n and tokens[idx + 1].text == "file" and tokens[idx + 2].text == ":":
                idx += 3
                _, idx = _read_dotted_ident(tokens, idx)
                if idx < n and tokens[idx].text == "(":
                    idx = _skip_balanced(tokens, idx, "(", ")")
                continue
            break
        if tokens[idx].kind == "IDENT" and tokens[idx].text == "package":
            idx += 1
            pkg_name, idx = _read_dotted_ident(tokens, idx)
            if pkg_name:
                package = pkg_name
            if idx < n and tokens[idx].text == ";":
                idx += 1
            continue
        if tokens[idx].kind == "IDENT" and tokens[idx].text == "import":
            imp_line = tokens[idx].line
            idx += 1
            imp_path, idx = _read_dotted_ident(tokens, idx)
            alias: Optional[str] = None
            is_wildcard = False
            if imp_path:
                if imp_path.endswith(".*"):
                    is_wildcard = True
                    imp_path = imp_path[:-2]
                elif idx + 1 < n and tokens[idx].text == "as" and tokens[idx + 1].kind == "IDENT":
                    alias = tokens[idx + 1].text
                    idx += 2
                imports.append(
                    ImportSpec(
                        fqn=imp_path,
                        alias=alias,
                        is_wildcard=is_wildcard,
                        line=imp_line,
                    )
                )
            if idx < n and tokens[idx].text == ";":
                idx += 1
            continue
        break

    body_start_index = idx

    # Pass 1 declaration walk: track brace depth and enclosing type stack
    brace_depth = 0
    # stack of (brace_depth_entered, type_fqn)
    type_stack: List[Tuple[int, str]] = []
    pending_annotations: List[str] = []
    pending_modifiers: List[str] = []

    def current_visibility() -> str:
        for mod in ("private", "internal", "protected", "public"):
            if mod in pending_modifiers:
                return mod
        return "public"

    def make_fqn(name: str) -> str:
        if type_stack:
            return f"{type_stack[-1][1]}.{name}"
        return f"{package}.{name}" if package else name

    scan = body_start_index
    pending_type_fqn_for_brace: Optional[str] = None
    while scan < n:
        tok = tokens[scan]
        if tok.kind == "NEWLINE":
            scan += 1
            continue

        if tok.text == "{":
            brace_depth += 1
            if pending_type_fqn_for_brace is not None:
                type_stack.append((brace_depth, pending_type_fqn_for_brace))
                pending_type_fqn_for_brace = None
            pending_annotations.clear()
            pending_modifiers.clear()
            scan += 1
            continue

        if tok.text == "}":
            if type_stack and type_stack[-1][0] == brace_depth:
                type_stack.pop()
            brace_depth = max(0, brace_depth - 1)
            pending_annotations.clear()
            pending_modifiers.clear()
            pending_type_fqn_for_brace = None
            scan += 1
            continue

        # Only parse declarations at top-level or direct class/object body level
        at_decl_level = brace_depth == 0 or (type_stack and type_stack[-1][0] == brace_depth)

        if at_decl_level and tok.text == "@":
            prev_text = tokens[scan - 1].text if scan > 0 else ""
            if prev_text not in ("this", "return", "break", "continue"):
                scan += 1
                # Optional use-site target (e.g. @get:Suppress)
                if scan + 1 < n and tokens[scan + 1].text == ":":
                    scan += 2
                anno_name, scan = _read_dotted_ident(tokens, scan)
                if anno_name:
                    pending_annotations.append(anno_name)
                if scan < n and tokens[scan].text == "(":
                    scan = _skip_balanced(tokens, scan, "(", ")")
                continue

        if at_decl_level and tok.kind == "IDENT" and tok.text in MODIFIER_KEYWORDS:
            pending_modifiers.append(tok.text)
            scan += 1
            continue

        if at_decl_level and tok.kind == "IDENT" and tok.text in ("class", "interface", "object"):
            decl_kind = tok.text
            decl_line = tok.line
            owner = type_stack[-1][1] if type_stack else None
            scan = _skip_newlines(tokens, scan + 1)
            # Anonymous object `object : SuperType` or `companion object {`
            if decl_kind == "object" and (
                scan >= n or tokens[scan].kind != "IDENT" or tokens[scan].text in (":", "{")
            ):
                is_companion = "companion" in pending_modifiers
                if is_companion and type_stack:
                    comp_fqn = make_fqn("Companion")
                    declarations.append(
                        SymbolDecl(
                            name="Companion",
                            fqn=comp_fqn,
                            kind="object",
                            file_rel=file_rel,
                            package=package,
                            line=decl_line,
                            visibility=current_visibility(),
                            is_top_level=False,
                            annotations=tuple(pending_annotations),
                            owner_fqn=owner,
                        )
                    )
                    pending_type_fqn_for_brace = comp_fqn
                elif scan < n and tokens[scan].text == ":":
                    supertypes, scan = _extract_supertypes(tokens, scan + 1)
                    anon_name = f"<anon@{decl_line}>"
                    anon_fqn = f"{package}.{anon_name}" if package else anon_name
                    declarations.append(
                        SymbolDecl(
                            name=anon_name,
                            fqn=anon_fqn,
                            kind="object",
                            file_rel=file_rel,
                            package=package,
                            line=decl_line,
                            visibility="private",
                            is_top_level=False,
                            raw_supertypes=supertypes,
                            owner_fqn=owner,
                            is_local=True,
                        )
                    )
                pending_annotations.clear()
                pending_modifiers.clear()
                continue

            if scan < n and tokens[scan].kind == "IDENT":
                name = tokens[scan].text
                fqn = make_fqn(name)
                is_top = brace_depth == 0
                vis = current_visibility()
                annos = tuple(pending_annotations)
                scan += 1
                # Skip type params, constructor modifiers/annotations, primary constructor
                if scan < n and tokens[scan].text == "<":
                    scan = _skip_balanced(tokens, scan, "<", ">")
                scan = _skip_newlines(tokens, scan)
                while scan < n and (
                    tokens[scan].text in MODIFIER_KEYWORDS or tokens[scan].text == "@"
                ):
                    if tokens[scan].text == "@":
                        scan += 1
                        _, scan = _read_dotted_ident(tokens, scan)
                        if scan < n and tokens[scan].text == "(":
                            scan = _skip_balanced(tokens, scan, "(", ")")
                    else:
                        scan += 1
                    scan = _skip_newlines(tokens, scan)
                if scan < n and tokens[scan].text == "constructor":
                    scan = _skip_newlines(tokens, scan + 1)
                if scan < n and tokens[scan].text == "(":
                    scan = _skip_balanced(tokens, scan, "(", ")")
                scan = _skip_newlines(tokens, scan)
                supertypes: Tuple[str, ...] = ()
                if scan < n and tokens[scan].text == ":":
                    supertypes, scan = _extract_supertypes(tokens, scan + 1)
                declarations.append(
                    SymbolDecl(
                        name=name,
                        fqn=fqn,
                        kind=decl_kind,
                        file_rel=file_rel,
                        package=package,
                        line=decl_line,
                        visibility=vis,
                        is_top_level=is_top,
                        annotations=annos,
                        raw_supertypes=supertypes,
                        owner_fqn=owner,
                    )
                )
                pending_type_fqn_for_brace = fqn
                pending_annotations.clear()
                pending_modifiers.clear()
                continue

        # Local class or anonymous `object : SuperType` inside a function/lambda body
        if not at_decl_level and tok.kind == "IDENT" and tok.text in ("class", "object"):
            prev_text = tokens[scan - 1].text if scan > 0 else ""
            if prev_text != "::":
                decl_kind = tok.text
                decl_line = tok.line
                owner = type_stack[-1][1] if type_stack else None
                look = _skip_newlines(tokens, scan + 1)
                if decl_kind == "class" and look < n and tokens[look].kind == "IDENT":
                    local_name = tokens[look].text
                    local_fqn = (
                        f"{package}.<local@{decl_line}>.{local_name}"
                        if package
                        else f"<local@{decl_line}>.{local_name}"
                    )
                    scan = look + 1
                    if scan < n and tokens[scan].text == "<":
                        scan = _skip_balanced(tokens, scan, "<", ">")
                    scan = _skip_newlines(tokens, scan)
                    if scan < n and tokens[scan].text == "constructor":
                        scan = _skip_newlines(tokens, scan + 1)
                    if scan < n and tokens[scan].text == "(":
                        scan = _skip_balanced(tokens, scan, "(", ")")
                    scan = _skip_newlines(tokens, scan)
                    local_supers: Tuple[str, ...] = ()
                    if scan < n and tokens[scan].text == ":":
                        local_supers, scan = _extract_supertypes(tokens, scan + 1)
                    declarations.append(
                        SymbolDecl(
                            name=local_name,
                            fqn=local_fqn,
                            kind="class",
                            file_rel=file_rel,
                            package=package,
                            line=decl_line,
                            visibility="private",
                            is_top_level=False,
                            raw_supertypes=local_supers,
                            owner_fqn=owner,
                            is_local=True,
                        )
                    )
                    continue
                if decl_kind == "object" and look < n and tokens[look].text == ":":
                    local_supers, scan = _extract_supertypes(tokens, look + 1)
                    anon_name = f"<anon@{decl_line}>"
                    anon_fqn = f"{package}.{anon_name}" if package else anon_name
                    declarations.append(
                        SymbolDecl(
                            name=anon_name,
                            fqn=anon_fqn,
                            kind="object",
                            file_rel=file_rel,
                            package=package,
                            line=decl_line,
                            visibility="private",
                            is_top_level=False,
                            raw_supertypes=local_supers,
                            owner_fqn=owner,
                            is_local=True,
                        )
                    )
                    continue

        if at_decl_level and tok.kind == "IDENT" and tok.text == "typealias":
            decl_line = tok.line
            vis = current_visibility()
            annos = tuple(pending_annotations)
            scan = _skip_newlines(tokens, scan + 1)
            if scan < n and tokens[scan].kind == "IDENT":
                name = tokens[scan].text
                fqn = make_fqn(name)
                scan += 1
                if scan < n and tokens[scan].text == "<":
                    scan = _skip_balanced(tokens, scan, "<", ">")
                scan = _skip_newlines(tokens, scan)
                target_raw: Optional[str] = None
                if scan < n and tokens[scan].text == "=":
                    scan = _skip_newlines(tokens, scan + 1)
                    target_raw, scan = _read_dotted_ident(tokens, scan)
                declarations.append(
                    SymbolDecl(
                        name=name,
                        fqn=fqn,
                        kind="typealias",
                        file_rel=file_rel,
                        package=package,
                        line=decl_line,
                        visibility=vis,
                        is_top_level=(brace_depth == 0),
                        annotations=annos,
                        alias_target_raw=target_raw,
                        owner_fqn=type_stack[-1][1] if type_stack else None,
                    )
                )
            pending_annotations.clear()
            pending_modifiers.clear()
            continue

        if at_decl_level and tok.kind == "IDENT" and tok.text == "fun":
            decl_line = tok.line
            vis = current_visibility()
            annos = tuple(pending_annotations)
            scan = _skip_newlines(tokens, scan + 1)
            if scan < n and tokens[scan].text == "<":
                scan = _skip_balanced(tokens, scan, "<", ">")
                scan = _skip_newlines(tokens, scan)
            # Handle extension receiver `fun Receiver<T>?.name(`
            dotted, after_dotted = _read_dotted_ident(tokens, scan)
            if dotted:
                scan = after_dotted
                if scan < n and tokens[scan].text == "<":
                    scan = _skip_balanced(tokens, scan, "<", ">")
                if scan < n and tokens[scan].text == "?":
                    scan += 1
                if scan < n and tokens[scan].text == ".":
                    scan += 1
                    if scan < n and tokens[scan].kind == "IDENT":
                        fn_name = tokens[scan].text
                        scan += 1
                    else:
                        fn_name = dotted.rsplit(".", 1)[-1]
                else:
                    fn_name = dotted.rsplit(".", 1)[-1]
                declarations.append(
                    SymbolDecl(
                        name=fn_name,
                        fqn=make_fqn(fn_name),
                        kind="fun",
                        file_rel=file_rel,
                        package=package,
                        line=decl_line,
                        visibility=vis,
                        is_top_level=(brace_depth == 0),
                        annotations=annos,
                    )
                )
            pending_annotations.clear()
            pending_modifiers.clear()
            continue

        if at_decl_level and tok.kind == "IDENT" and tok.text in ("val", "var"):
            decl_kind = tok.text
            decl_line = tok.line
            vis = current_visibility()
            annos = tuple(pending_annotations)
            scan = _skip_newlines(tokens, scan + 1)
            if scan < n and tokens[scan].text == "<":
                scan = _skip_balanced(tokens, scan, "<", ">")
                scan = _skip_newlines(tokens, scan)
            dotted, after_dotted = _read_dotted_ident(tokens, scan)
            if dotted:
                scan = after_dotted
                if scan < n and tokens[scan].text == "<":
                    scan = _skip_balanced(tokens, scan, "<", ">")
                if scan < n and tokens[scan].text == "?":
                    scan += 1
                if scan < n and tokens[scan].text == ".":
                    scan += 1
                    prop_name = tokens[scan].text if (scan < n and tokens[scan].kind == "IDENT") else dotted.rsplit(".", 1)[-1]
                    if scan < n and tokens[scan].kind == "IDENT":
                        scan += 1
                else:
                    prop_name = dotted.rsplit(".", 1)[-1]
                declarations.append(
                    SymbolDecl(
                        name=prop_name,
                        fqn=make_fqn(prop_name),
                        kind=decl_kind,
                        file_rel=file_rel,
                        package=package,
                        line=decl_line,
                        visibility=vis,
                        is_top_level=(brace_depth == 0),
                        annotations=annos,
                    )
                )
            pending_annotations.clear()
            pending_modifiers.clear()
            continue

        # Any other token resets pending modifiers/annotations if not whitespace
        if tok.text not in ("(", ")"):
            pending_annotations.clear()
            pending_modifiers.clear()
            if tok.text in (";", "="):
                pending_type_fqn_for_brace = None
        scan += 1

    return ParsedFile(
        file_rel=file_rel,
        package=package,
        tokens=tokens,
        imports=imports,
        declarations=declarations,
        body_start_index=body_start_index,
    )


class SymbolIndex:
    """Cross-file symbol index built from Pass 1 parsed files."""

    def __init__(
        self,
        parsed_files: Sequence[ParsedFile],
        base_package: str,
        removed_fqns: Iterable[str] = (),
    ) -> None:
        self.base_package = base_package
        self.files: Dict[str, ParsedFile] = {pf.file_rel: pf for pf in parsed_files}
        self.all_packages: Set[str] = {pf.package for pf in parsed_files if pf.package}
        # package -> simple_name -> list[SymbolDecl] (top-level non-private)
        self.pkg_symbols: Dict[str, Dict[str, List[SymbolDecl]]] = defaultdict(
            lambda: defaultdict(list)
        )
        # package -> simple_name -> fqn (removed legacy symbols for same-package resolution)
        self.removed_by_pkg: Dict[str, Dict[str, str]] = defaultdict(dict)
        for rfqn in removed_fqns:
            if "." in rfqn:
                pkg_part, sym_part = rfqn.rsplit(".", 1)
                self.removed_by_pkg[pkg_part][sym_part] = rfqn
        # fqn -> SymbolDecl
        self.by_fqn: Dict[str, SymbolDecl] = {}
        # file_rel -> simple_name -> fqn (top-level declarations inside this file, incl. private)
        self.file_top_symbols: Dict[str, Dict[str, str]] = defaultdict(dict)
        # enclosing_type_fqn -> simple_name -> fqn (nested types scoped to their enclosing type)
        self.nested_types_by_owner: Dict[str, Dict[str, str]] = defaultdict(dict)
        # (file_rel, line, name) -> local_fqn for local classes declared inside function bodies
        self.local_classes_by_site: Dict[Tuple[str, int, str], str] = {}

        for pf in parsed_files:
            for decl in pf.declarations:
                self.by_fqn[decl.fqn] = decl
                if decl.is_local:
                    if decl.kind == "class":
                        self.local_classes_by_site[(pf.file_rel, decl.line, decl.name)] = decl.fqn
                elif decl.is_top_level:
                    self.file_top_symbols[pf.file_rel][decl.name] = decl.fqn
                    if decl.visibility != "private":
                        self.pkg_symbols[pf.package][decl.name].append(decl)
                elif decl.kind in ("class", "interface", "object", "typealias"):
                    owner = decl.owner_fqn or (
                        decl.fqn.rsplit(".", 1)[0] if "." in decl.fqn else ""
                    )
                    if owner:
                        self.nested_types_by_owner[owner][decl.name] = decl.fqn

        def enclosing_chain_for(decl: SymbolDecl) -> Tuple[str, ...]:
            chain: List[str] = []
            cur = decl.owner_fqn
            while cur:
                chain.append(cur)
                parent = self.by_fqn.get(cur)
                cur = parent.owner_fqn if parent else None
            chain.reverse()
            return tuple(chain)

        # Resolve typealiases
        self.typealias_targets: Dict[str, str] = {}
        for pf in parsed_files:
            for decl in pf.declarations:
                if decl.kind == "typealias" and decl.alias_target_raw:
                    resolved = self.resolve_name(
                        pf, decl.alias_target_raw, enclosing_types=enclosing_chain_for(decl)
                    )
                    if resolved:
                        self.typealias_targets[decl.fqn] = resolved

        # Resolve supertypes & discover ViewModel subclasses and Room annotated types
        self.supertypes_by_fqn: Dict[str, Set[str]] = defaultdict(set)
        self.viewmodel_fqns: Set[str] = set()
        self.room_annotated_fqns: Set[str] = set()
        self.composable_files: Set[str] = set()

        for pf in parsed_files:
            for decl in pf.declarations:
                if decl.kind == "fun" and any(
                    a == "Composable" or a.endswith(".Composable") for a in decl.annotations
                ):
                    self.composable_files.add(pf.file_rel)
                if decl.kind in ("class", "interface", "object"):
                    if any(
                        a in ("Dao", "Database", "Entity")
                        or a.endswith((".Dao", ".Database", ".Entity"))
                        for a in decl.annotations
                    ):
                        self.room_annotated_fqns.add(decl.fqn)
                    enclosing = enclosing_chain_for(decl)
                    if not decl.is_local:
                        enclosing = enclosing + (decl.fqn,)
                    for raw_super in decl.raw_supertypes:
                        resolved_super = self.resolve_name(
                            pf, raw_super, enclosing_types=enclosing
                        )
                        if resolved_super:
                            self.supertypes_by_fqn[decl.fqn].add(
                                self.deref_typealias(resolved_super)
                            )

        # Compute transitive ViewModel subclasses
        changed = True
        while changed:
            changed = False
            for fqn, supers in self.supertypes_by_fqn.items():
                if fqn in self.viewmodel_fqns:
                    continue
                if any(s in VIEWMODEL_BASES or s in self.viewmodel_fqns for s in supers):
                    self.viewmodel_fqns.add(fqn)
                    changed = True

    def deref_typealias(self, fqn: str) -> str:
        seen: Set[str] = set()
        cur = fqn
        while cur in self.typealias_targets and cur not in seen:
            seen.add(cur)
            cur = self.typealias_targets[cur]
        return cur

    def resolve_name(
        self,
        pf: ParsedFile,
        raw_name: str,
        enclosing_types: Tuple[str, ...] = (),
        local_types: Optional[Dict[str, str]] = None,
    ) -> Optional[str]:
        """Resolve a simple or dotted name in the lexical context of `pf`."""
        if not raw_name:
            return None

        head, *rest = raw_name.split(".")
        tail = ".".join(rest)

        if not rest:
            # 1a. Local classes declared in enclosing function blocks
            if local_types and head in local_types:
                return local_types[head]
            # 1b. Nested types visible in the current enclosing type chain (innermost first)
            for owner_fqn in reversed(enclosing_types):
                if head in self.nested_types_by_owner[owner_fqn]:
                    return self.nested_types_by_owner[owner_fqn][head]
            # 1c. File-local top-level declarations shadow same-package and wildcards
            if head in self.file_top_symbols[pf.file_rel]:
                return self.file_top_symbols[pf.file_rel][head]
            # 2. Explicit import or import alias
            for imp in pf.imports:
                if not imp.is_wildcard and imp.local_name == head:
                    return imp.fqn
            # 3. Same-package non-private symbols
            if head in self.pkg_symbols[pf.package]:
                return self.pkg_symbols[pf.package][head][0].fqn
            # 3b. Removed legacy symbols that used to live in this package
            if head in self.removed_by_pkg[pf.package]:
                return self.removed_by_pkg[pf.package][head]
            # 4. Wildcard imports (never shadow default Kotlin/JVM stdlib types, never fabricate FQN)
            if head in KOTLIN_STDLIB_DEFAULT_TYPES:
                return None
            wildcard_matches: List[str] = []
            for imp in pf.imports:
                if not imp.is_wildcard:
                    continue
                if imp.fqn in self.pkg_symbols and head in self.pkg_symbols[imp.fqn]:
                    cand = self.pkg_symbols[imp.fqn][head][0].fqn
                    if cand not in wildcard_matches:
                        wildcard_matches.append(cand)
                elif imp.fqn in self.removed_by_pkg and head in self.removed_by_pkg[imp.fqn]:
                    cand = self.removed_by_pkg[imp.fqn][head]
                    if cand not in wildcard_matches:
                        wildcard_matches.append(cand)
                elif (
                    imp.fqn in KNOWN_EXTERNAL_WILDCARD_SYMBOLS
                    and head in KNOWN_EXTERNAL_WILDCARD_SYMBOLS[imp.fqn]
                ):
                    cand = f"{imp.fqn}.{head}"
                    if cand not in wildcard_matches:
                        wildcard_matches.append(cand)
            if len(wildcard_matches) == 1:
                return wildcard_matches[0]
            return None

        # Dotted name:
        # 1. Already fully-qualified (project base package or known external package root)
        if raw_name.startswith(self.base_package + ".") or raw_name.startswith(KNOWN_EXTERNAL_ROOTS):
            return raw_name

        # 2. Head is imported / aliased / scoped nested / file-local / same-package type
        resolved_head = self.resolve_name(
            pf, head, enclosing_types=enclosing_types, local_types=local_types
        )
        if resolved_head:
            return f"{resolved_head}.{tail}"

        return None

    def package_of_fqn(self, fqn: str) -> Optional[str]:
        """Return the project package owning `fqn`, if `fqn` belongs to this project."""
        if not (fqn == self.base_package or fqn.startswith(self.base_package + ".")):
            return None
        if fqn in self.by_fqn:
            return self.by_fqn[fqn].package
        parts = fqn.split(".")
        # Longest matching known project package prefix (strictly shorter than fqn unless wildcard)
        for cut in range(len(parts) - 1, 2, -1):
            cand = ".".join(parts[:cut])
            if cand in self.all_packages:
                return cand
        # Fallback for synthetic/removed subpackages like ru.schedulekemsu.app.ui.state.ScreenState
        # Take package prefix before first UpperCase segment
        pkg_parts: List[str] = []
        for seg in parts:
            if seg and seg[0].isupper():
                break
            pkg_parts.append(seg)
        if len(pkg_parts) >= 3:
            return ".".join(pkg_parts)
        return self.base_package

    def symbol_fqn_prefix(self, fqn: str) -> str:
        """Strip trailing member segments from a resolved FQN (e.g., EiosApi.WEB_PROFILE -> EiosApi)."""
        if fqn in self.by_fqn:
            return fqn
        parts = fqn.split(".")
        for cut in range(len(parts), 0, -1):
            cand = ".".join(parts[:cut])
            if cand in self.by_fqn:
                return cand
        return fqn


def extract_file_references(pf: ParsedFile, index: SymbolIndex) -> List[SymbolRef]:
    """Pass 2: extract resolved symbol references from imports and file body."""
    refs: List[SymbolRef] = []

    # 1. Import directives
    for imp in pf.imports:
        if imp.is_wildcard:
            refs.append(
                SymbolRef(
                    file_rel=pf.file_rel,
                    line=imp.line,
                    raw=f"{imp.fqn}.*",
                    fqn=f"{imp.fqn}.*",
                    kind="import",
                )
            )
        else:
            raw = f"{imp.fqn} as {imp.alias}" if imp.alias else imp.fqn
            deref = index.deref_typealias(imp.fqn)
            refs.append(
                SymbolRef(
                    file_rel=pf.file_rel,
                    line=imp.line,
                    raw=raw,
                    fqn=deref,
                    kind="import",
                )
            )
            if deref != imp.fqn:
                refs.append(
                    SymbolRef(
                        file_rel=pf.file_rel,
                        line=imp.line,
                        raw=raw,
                        fqn=imp.fqn,
                        kind="import",
                    )
                )

    tokens = pf.tokens
    n = len(tokens)
    i = pf.body_start_index

    def prev_non_newline(pos: int) -> Optional[Token]:
        p = pos - 1
        while p >= 0 and tokens[p].kind == "NEWLINE":
            p -= 1
        return tokens[p] if p >= 0 else None

    def next_non_newline(pos: int) -> Tuple[Optional[Token], int]:
        p = pos
        while p < n and tokens[p].kind == "NEWLINE":
            p += 1
        return (tokens[p], p) if p < n else (None, p)

    # Lexical tracking: enclosing types, local classes/values, top-level owner, supertype headers
    in_type_header = False
    in_supertype_clause = False
    paren_depth = 0
    brace_depth = 0
    # stack of (brace_depth_entered, type_fqn)
    type_stack: List[Tuple[int, str]] = []
    pending_type_fqn_for_brace: Optional[str] = None
    header_type_fqn: Optional[str] = None
    enclosing_top_decl: Optional[str] = None
    # stack of local type bindings (name -> local_fqn) per brace scope
    local_type_scopes: List[Dict[str, str]] = [{}]
    # stack of local value/parameter bindings (names) per brace scope
    local_value_scopes: List[Set[str]] = [set()]
    pending_param_names: Set[str] = set()
    expr_body_param_names: Set[str] = set()
    in_fun_header = False
    pending_companion = False

    top_decl_by_line_name: Dict[Tuple[int, str], str] = {
        (d.line, d.name): d.fqn for d in pf.declarations if d.is_top_level
    }

    def current_enclosing_types() -> Tuple[str, ...]:
        chain = [fqn for _, fqn in type_stack]
        if header_type_fqn and (not chain or chain[-1] != header_type_fqn):
            chain.append(header_type_fqn)
        return tuple(chain)

    def current_local_types() -> Dict[str, str]:
        merged: Dict[str, str] = {}
        for scope in local_type_scopes:
            merged.update(scope)
        return merged

    def is_local_value(name: str) -> bool:
        if name in expr_body_param_names:
            return True
        return any(name in scope for scope in local_value_scopes)

    def make_decl_fqn(name: str) -> str:
        if type_stack:
            return f"{type_stack[-1][1]}.{name}"
        return f"{pf.package}.{name}" if pf.package else name

    def is_param_name_position(pos: int, prev: Optional[Token]) -> bool:
        """True if token at `pos` (followed by `:`) is a parameter name inside `(...)`."""
        if prev is None:
            return False
        if prev.text in (
            "(",
            ",",
            "val",
            "var",
            "vararg",
            "noinline",
            "crossinline",
            "private",
            "internal",
            "public",
            "protected",
            "override",
        ):
            return True
        # Annotated parameter: `@Anno name: Type` or `@Anno(...) name: Type`
        if prev.text == ")":
            # Walk back over balanced `(...)` to check for `@Anno`
            scan_back = pos - 1
            while scan_back >= 0 and tokens[scan_back].kind == "NEWLINE":
                scan_back -= 1
            if scan_back >= 0 and tokens[scan_back].text == ")":
                depth_p = 1
                scan_back -= 1
                while scan_back >= 0 and depth_p > 0:
                    if tokens[scan_back].text == ")":
                        depth_p += 1
                    elif tokens[scan_back].text == "(":
                        depth_p -= 1
                    scan_back -= 1
                while scan_back >= 0 and (
                    tokens[scan_back].kind == "IDENT" or tokens[scan_back].text in (".", ":")
                ):
                    scan_back -= 1
                if scan_back >= 0 and tokens[scan_back].text == "@":
                    return True
        if prev.kind == "IDENT":
            # Bare annotation `@Anno name: Type`
            scan_back = pos - 1
            while scan_back >= 0 and tokens[scan_back].kind == "NEWLINE":
                scan_back -= 1
            while scan_back >= 0 and (
                tokens[scan_back].kind == "IDENT" or tokens[scan_back].text in (".", ":")
            ):
                scan_back -= 1
            if scan_back >= 0 and tokens[scan_back].text == "@":
                return True
        return False

    while i < n:
        tok = tokens[i]
        if tok.kind == "NEWLINE":
            if in_supertype_clause and paren_depth == 0:
                nxt, _ = next_non_newline(i + 1)
                if nxt and nxt.text in (
                    "class",
                    "interface",
                    "object",
                    "fun",
                    "val",
                    "var",
                    "typealias",
                    "private",
                    "internal",
                    "public",
                    "protected",
                    "@",
                ):
                    in_type_header = False
                    in_supertype_clause = False
                    header_type_fqn = None
                    pending_type_fqn_for_brace = None
                    pending_param_names.clear()
            if expr_body_param_names and paren_depth == 0 and brace_depth == (
                type_stack[-1][0] if type_stack else 0
            ):
                nxt, _ = next_non_newline(i + 1)
                if nxt and nxt.text in (
                    "class",
                    "interface",
                    "object",
                    "fun",
                    "val",
                    "var",
                    "typealias",
                    "private",
                    "internal",
                    "public",
                    "protected",
                    "@",
                    "}",
                ):
                    expr_body_param_names.clear()
            i += 1
            continue

        if tok.text == "{":
            brace_depth += 1
            if pending_type_fqn_for_brace is not None:
                type_stack.append((brace_depth, pending_type_fqn_for_brace))
                pending_type_fqn_for_brace = None
            local_type_scopes.append({})
            block_values: Set[str] = set()
            if pending_param_names:
                block_values.update(pending_param_names)
                pending_param_names.clear()
            local_value_scopes.append(block_values)
            expr_body_param_names.clear()
            in_type_header = False
            in_supertype_clause = False
            in_fun_header = False
            header_type_fqn = None
            i += 1
            continue

        if tok.text == "}":
            if type_stack and type_stack[-1][0] == brace_depth:
                type_stack.pop()
            if len(local_type_scopes) > 1:
                local_type_scopes.pop()
            if len(local_value_scopes) > 1:
                local_value_scopes.pop()
            brace_depth = max(0, brace_depth - 1)
            if brace_depth == 0:
                enclosing_top_decl = None
            pending_type_fqn_for_brace = None
            header_type_fqn = None
            expr_body_param_names.clear()
            i += 1
            continue

        if tok.text == "(":
            paren_depth += 1
            i += 1
            continue
        if tok.text == ")":
            paren_depth = max(0, paren_depth - 1)
            i += 1
            continue

        if tok.text == "=" and paren_depth == 0 and in_fun_header:
            # Expression-body function `fun check(p: String) = p.length`
            expr_body_param_names = set(pending_param_names)
            pending_param_names.clear()
            in_fun_header = False
            i += 1
            continue

        if tok.text == ";" and paren_depth == 0:
            expr_body_param_names.clear()
            pending_param_names.clear()
            in_fun_header = False
            in_type_header = False
            in_supertype_clause = False
            header_type_fqn = None
            pending_type_fqn_for_brace = None
            i += 1
            continue

        if tok.kind == "IDENT" and tok.text == "companion":
            pending_companion = True
            i += 1
            continue

        if tok.kind == "IDENT" and tok.text in ("class", "interface", "object"):
            prev_raw = prev_non_newline(i)
            if prev_raw and prev_raw.text == "::":
                i += 1
                continue
            at_decl_level = brace_depth == 0 or (type_stack and type_stack[-1][0] == brace_depth)
            in_type_header = True
            in_supertype_clause = False
            pending_param_names.clear()
            expr_body_param_names.clear()
            nxt, nxt_idx = next_non_newline(i + 1)
            if tok.text == "object" and pending_companion and type_stack and (
                nxt is None or nxt.kind != "IDENT" or nxt.text in (":", "{")
            ):
                comp_fqn = make_decl_fqn("Companion")
                pending_type_fqn_for_brace = comp_fqn
                header_type_fqn = comp_fqn
                pending_companion = False
                i += 1
                continue
            pending_companion = False
            if nxt and nxt.kind == "IDENT" and nxt.text not in KOTLIN_KEYWORDS:
                if at_decl_level:
                    decl_fqn = make_decl_fqn(nxt.text)
                    pending_type_fqn_for_brace = decl_fqn
                    header_type_fqn = decl_fqn
                    if brace_depth == 0:
                        enclosing_top_decl = decl_fqn
                else:
                    local_fqn = index.local_classes_by_site.get((pf.file_rel, tok.line, nxt.text))
                    if local_fqn:
                        local_type_scopes[-1][nxt.text] = local_fqn
                i = nxt_idx + 1
                continue
            i += 1
            continue

        if tok.text == ":" and in_type_header and paren_depth == 0:
            in_supertype_clause = True
            i += 1
            continue

        # Skip declaration names after `fun`, `val`, `var`, `typealias`
        if tok.kind == "IDENT" and tok.text in ("fun", "val", "var", "typealias"):
            keyword = tok.text
            pending_companion = False
            at_decl_level = brace_depth == 0 or (type_stack and type_stack[-1][0] == brace_depth)
            if keyword == "fun":
                in_fun_header = True
                pending_param_names.clear()
                expr_body_param_names.clear()
            scan = _skip_newlines(tokens, i + 1)
            if scan < n and tokens[scan].text == "<":
                # Do NOT skip over generic bounds; let loop visit tokens inside `<...>`
                i += 1
                continue
            # If extension receiver `fun Receiver.name`, do NOT skip Receiver!
            if scan < n and tokens[scan].kind == "IDENT":
                decl_name = tokens[scan].text
                after_id = scan + 1
                if brace_depth == 0 and (tok.line, decl_name) in top_decl_by_line_name:
                    enclosing_top_decl = top_decl_by_line_name[(tok.line, decl_name)]
                if after_id < n and tokens[after_id].text in (".", "<", "?"):
                    # Keep receiver visible to normal scanning; record top-level owner if known
                    if brace_depth == 0:
                        for d in pf.declarations:
                            if d.is_top_level and d.line == tok.line and d.kind == keyword:
                                enclosing_top_decl = d.fqn
                                break
                    i += 1
                    continue
                # Plain declaration `fun foo`, `val bar`, `typealias Baz`: skip declared name
                if keyword != "typealias" or (after_id < n and tokens[after_id].text in ("=", "<")):
                    if keyword in ("val", "var") and not at_decl_level and paren_depth == 0:
                        local_value_scopes[-1].add(decl_name)
                    i = after_id
                    continue
            i += 1
            continue

        if tok.kind != "IDENT":
            i += 1
            continue

        # Skip Kotlin keywords
        if tok.text in KOTLIN_KEYWORDS:
            i += 1
            continue

        prev_tok = prev_non_newline(i)
        # Skip labels (`this@Label`, `return@Label`, `break@Label`, `continue@Label`)
        if prev_tok and prev_tok.text == "@":
            prev2 = prev_non_newline(i - 1)
            if prev2 and prev2.text in ("this", "return", "break", "continue"):
                i += 1
                continue

        # Skip member name right after `.` (already handled as part of dotted chain)
        if prev_tok and prev_tok.text in (".", "?."):
            # However, check banned legacy member accesses like `container.legacyRepository`
            member_tok = tok
            nxt_tok, nxt_idx = next_non_newline(i + 1)
            kind = "call" if (nxt_tok and nxt_tok.text == "(") else "member"
            arg_count = (
                _count_call_args(tokens, nxt_idx) if (nxt_tok and nxt_tok.text == "(") else None
            )
            refs.append(
                SymbolRef(
                    file_rel=pf.file_rel,
                    line=member_tok.line,
                    raw=f".{member_tok.text}",
                    fqn=f".{member_tok.text}",
                    kind=kind,
                    arg_count=arg_count,
                    member_name=member_tok.text,
                    enclosing_top_decl=enclosing_top_decl,
                )
            )
            i += 1
            continue

        # Callable ref right after `::` (e.g. `::AuthRepository`, `return ::AuthRepository`)
        if prev_tok and prev_tok.text == "::":
            if tok.text != "class":
                prev2 = prev_non_newline(i - 1)
                is_unbound = (
                    prev2 is None
                    or prev2.kind != "IDENT"
                    or (prev2.text in KOTLIN_KEYWORDS and prev2.text not in ("this", "super"))
                )
                if is_unbound:
                    resolved_fn = index.resolve_name(
                        pf,
                        tok.text,
                        enclosing_types=current_enclosing_types(),
                        local_types=current_local_types(),
                    )
                    if resolved_fn:
                        refs.append(
                            SymbolRef(
                                file_rel=pf.file_rel,
                                line=tok.line,
                                raw=f"::{tok.text}",
                                fqn=index.deref_typealias(resolved_fn),
                                kind="callable_ref",
                                enclosing_top_decl=enclosing_top_decl,
                            )
                        )
                else:
                    # Bound member reference on unresolved receiver (`obj::legacyRepository`)
                    refs.append(
                        SymbolRef(
                            file_rel=pf.file_rel,
                            line=tok.line,
                            raw=f".{tok.text}",
                            fqn=f".{tok.text}",
                            kind="callable_ref",
                            member_name=tok.text,
                            enclosing_top_decl=enclosing_top_decl,
                        )
                    )
            i += 1
            continue

        # Skip parameter/named-argument names:
        #   - `foo(paramName = ...)` -> IDENT preceded by `(` or `,` and followed by `=` inside parens
        #   - `fun bar(@Anno paramName: Type)` -> IDENT followed by `:` inside parens
        nxt_tok, nxt_idx = next_non_newline(i + 1)
        if (
            paren_depth > 0
            and nxt_tok
            and nxt_tok.text == "="
            and prev_tok
            and prev_tok.text in ("(", ",")
        ):
            i += 1
            continue
        if paren_depth > 0 and nxt_tok and nxt_tok.text == ":" and is_param_name_position(i, prev_tok):
            if in_fun_header or in_type_header:
                pending_param_names.add(tok.text)
            i += 1
            continue

        # Read full dotted chain starting at `i`
        chain_line = tok.line
        chain_parts = [tok.text]
        end_idx = i + 1
        while (
            end_idx + 1 < n
            and tokens[end_idx].text == "."
            and tokens[end_idx + 1].kind == "IDENT"
        ):
            chain_parts.append(tokens[end_idx + 1].text)
            end_idx += 2

        raw_chain = ".".join(chain_parts)
        after_tok, after_idx = next_non_newline(end_idx)

        # Determine if this chain is a call (`Name(...)` or `Name<T>(...)`)
        is_call = False
        arg_count: Optional[int] = None
        if after_tok and after_tok.text == "(":
            is_call = True
            arg_count = _count_call_args(tokens, after_idx)
        elif after_tok and after_tok.text == "<" and _is_likely_generic_open(tokens, after_idx):
            after_gen_idx = _skip_balanced(tokens, after_idx, "<", ">")
            after_gen_tok, after_gen_pos = next_non_newline(after_gen_idx)
            if after_gen_tok and after_gen_tok.text == "(":
                is_call = True
                arg_count = _count_call_args(tokens, after_gen_pos)

        is_double_colon = bool(after_tok and after_tok.text == "::")
        is_annotation = bool(prev_tok and prev_tok.text == "@")
        is_type_position = bool(
            in_supertype_clause
            or is_annotation
            or (prev_tok and prev_tok.text in (":", "<", "is", "!is", "as", "as?"))
        )
        is_explicit_fqn = raw_chain.startswith(index.base_package + ".") or raw_chain.startswith(
            KNOWN_EXTERNAL_ROOTS
        )

        # Local value/parameter shadowing: in expression position, a local variable/parameter
        # shadows same-package/imported type names (e.g. `fun f(@Suppress AuthViewModel: String) = AuthViewModel.length`).
        if not is_type_position and not is_explicit_fqn and is_local_value(chain_parts[0]):
            if len(chain_parts) > 1:
                for member in chain_parts[1:]:
                    refs.append(
                        SymbolRef(
                            file_rel=pf.file_rel,
                            line=chain_line,
                            raw=f".{member}",
                            fqn=f".{member}",
                            kind="call" if (is_call and member == chain_parts[-1]) else "member",
                            arg_count=arg_count if member == chain_parts[-1] else None,
                            member_name=member,
                            enclosing_top_decl=enclosing_top_decl,
                        )
                    )
            i = end_idx
            continue

        # Try resolving the chain in the current lexical scope
        resolved = index.resolve_name(
            pf,
            raw_chain,
            enclosing_types=current_enclosing_types(),
            local_types=current_local_types(),
        )

        if resolved:
            # Expand typealias on head or full FQN
            deref = index.deref_typealias(resolved)
            # Also expand typealias on prefix if resolved is `AliasFqn.member`
            if "." in resolved and deref == resolved:
                prefix = index.symbol_fqn_prefix(resolved)
                deref_prefix = index.deref_typealias(prefix)
                if deref_prefix != prefix:
                    deref = deref_prefix + resolved[len(prefix) :]

            if is_double_colon:
                member_tok, member_idx = next_non_newline(after_idx + 1)
                if member_tok and member_tok.text == "class":
                    refs.append(
                        SymbolRef(
                            file_rel=pf.file_rel,
                            line=chain_line,
                            raw=raw_chain,
                            fqn=deref,
                            kind="class_ref",
                            member_name=chain_parts[-1] if len(chain_parts) > 1 else None,
                            is_supertype=(in_supertype_clause and paren_depth == 0),
                            enclosing_top_decl=enclosing_top_decl,
                        )
                    )
                    i = end_idx
                    continue
                if member_tok and member_tok.kind == "IDENT":
                    # Emit receiver type reference (not constructor ref) plus full `Owner::member` callable_ref
                    refs.append(
                        SymbolRef(
                            file_rel=pf.file_rel,
                            line=chain_line,
                            raw=raw_chain,
                            fqn=deref,
                            kind="type",
                            member_name=chain_parts[-1] if len(chain_parts) > 1 else None,
                            is_supertype=(in_supertype_clause and paren_depth == 0),
                            enclosing_top_decl=enclosing_top_decl,
                        )
                    )
                    full_member_fqn = f"{deref}.{member_tok.text}"
                    refs.append(
                        SymbolRef(
                            file_rel=pf.file_rel,
                            line=member_tok.line,
                            raw=f"{raw_chain}::{member_tok.text}",
                            fqn=index.deref_typealias(full_member_fqn),
                            kind="callable_ref",
                            member_name=member_tok.text,
                            enclosing_top_decl=enclosing_top_decl,
                        )
                    )
                    i = member_idx + 1
                    continue

            if is_annotation:
                ref_kind = "annotation"
            elif is_call:
                ref_kind = "call"
            elif prev_tok and prev_tok.text in (":", "<", ",", "is", "!is", "as", "as?"):
                ref_kind = "type"
            elif len(chain_parts) > 1:
                ref_kind = "member"
            else:
                ref_kind = "identifier"

            refs.append(
                SymbolRef(
                    file_rel=pf.file_rel,
                    line=chain_line,
                    raw=raw_chain,
                    fqn=deref,
                    kind=ref_kind,
                    arg_count=arg_count,
                    member_name=chain_parts[-1] if len(chain_parts) > 1 else None,
                    is_supertype=(in_supertype_clause and paren_depth == 0),
                    enclosing_top_decl=enclosing_top_decl,
                )
            )
            i = end_idx
            continue

        # Even if head is an unresolved variable (e.g. `container.legacyRepository`),
        # check trailing member accesses inside `chain_parts[1:]`
        if len(chain_parts) > 1:
            for member in chain_parts[1:]:
                refs.append(
                    SymbolRef(
                        file_rel=pf.file_rel,
                        line=chain_line,
                        raw=f".{member}",
                        fqn=f".{member}",
                        kind="call" if (is_call and member == chain_parts[-1]) else "member",
                        arg_count=arg_count if member == chain_parts[-1] else None,
                        member_name=member,
                        enclosing_top_decl=enclosing_top_decl,
                    )
                )
            i = end_idx
            continue

        i += 1

    return refs


def validate_config(config: Dict[str, object]) -> None:
    """Validate rules.json and reject overly broad or undocumented exceptions."""
    if config.get("schema_version") != 1:
        raise AnalyzerError("Unsupported or missing schema_version in rules config (expected 1).")
    base_package = config.get("base_package")
    if not isinstance(base_package, str) or not base_package:
        raise AnalyzerError("Missing base_package in rules config.")

    exceptions = config.get("exceptions", [])
    if not isinstance(exceptions, list):
        raise AnalyzerError("'exceptions' must be a list.")

    seen_ids: Set[str] = set()
    for exc in exceptions:
        if not isinstance(exc, dict):
            raise AnalyzerError("Each exception entry must be a JSON object.")
        exc_id = exc.get("id")
        rule = exc.get("rule")
        category = exc.get("category")
        file_rel = exc.get("file")
        reason = exc.get("reason")
        if not exc_id or not isinstance(exc_id, str):
            raise AnalyzerError("Exception missing string 'id'.")
        if exc_id in seen_ids:
            raise AnalyzerError(f"Duplicate exception id: {exc_id}")
        seen_ids.add(exc_id)
        if rule not in VALID_RULE_IDS:
            raise AnalyzerError(f"Exception {exc_id} references unknown rule: {rule!r}")
        if category not in ("intended_contract", "temporary_exception"):
            raise AnalyzerError(
                f"Exception {exc_id} has invalid category {category!r} "
                "(must be 'intended_contract' or 'temporary_exception')."
            )
        if not isinstance(file_rel, str) or not file_rel.endswith(".kt") or "*" in file_rel:
            raise AnalyzerError(
                f"Exception {exc_id} must target a single concrete .kt file, got {file_rel!r} "
                "(excluding root package or whole layers is forbidden)."
            )
        if not isinstance(reason, str) or len(reason.strip()) < 10:
            raise AnalyzerError(f"Exception {exc_id} must provide a clear documented 'reason'.")
        if category == "temporary_exception":
            task = exc.get("roadmap_task")
            if not isinstance(task, str) or not task.strip():
                raise AnalyzerError(
                    f"Temporary exception {exc_id} must specify 'roadmap_task'."
                )
        if rule == "PACKAGE_DIRECTION_AND_CYCLES":
            from_pkg = exc.get("from_package")
            to_pkg = exc.get("to_package")
            symbols = exc.get("symbols")
            if not isinstance(from_pkg, str) or not isinstance(to_pkg, str) or not from_pkg or not to_pkg:
                raise AnalyzerError(
                    f"Package exception {exc_id} must specify concrete 'from_package' and 'to_package'."
                )
            if (
                not isinstance(symbols, list)
                or not symbols
                or any(not isinstance(s, str) or "*" in s or not s for s in symbols)
            ):
                raise AnalyzerError(
                    f"Package exception {exc_id} must specify a non-empty list of concrete 'symbols' without wildcards."
                )
        else:
            target = exc.get("target")
            if not isinstance(target, str) or not target or "*" in target:
                raise AnalyzerError(
                    f"Exception {exc_id} must specify a concrete 'target' without wildcards."
                )


def _layer_of_package(pkg: str, base_package: str) -> str:
    if pkg == base_package:
        return "root"
    prefix = base_package + "."
    if not pkg.startswith(prefix):
        return "external"
    rest = pkg[len(prefix) :]
    if rest == "platform.photo" or rest.startswith("platform.photo."):
        return "platform.photo"
    head = rest.split(".", 1)[0]
    if head in ("domain", "data", "room", "presentation", "ui", "di"):
        return head
    return "other"


def _matches_prefix(fqn: str, prefixes: Sequence[str]) -> bool:
    for pref in prefixes:
        if fqn == pref or fqn.startswith(pref + "."):
            return True
    return False


def _photo_boundary(base: str, source: ParsedFile, fqn: str) -> Optional[str]:
    """Only the profile screen and Android codec may call the shared bitmap decoder."""
    photo = f"{base}.platform.photo"
    if _layer_of_package(source.package, base) == "platform.photo":
        if fqn.startswith(".") or _matches_prefix(fqn, (photo, "kotlin", "java.lang")):
            return None
        if _matches_prefix(fqn, ("android.graphics.Bitmap", "android.graphics.BitmapFactory")):
            return None
        if fqn.removeprefix(base + ".") in {
            "MAX_PROFILE_PHOTO_BYTES", "MAX_PROFILE_PHOTO_PX", "detectPhotoImageFormat",
            "calculateBoundedDimensions", "calculatePhotoSampleSize", "ProfileDiagnostics",
            "ProfileDiagnostics.log",
        }:
            return None
        return "Photo decoder must remain independent of other layers and platform APIs."
    if _matches_prefix(fqn, (photo,)):
        path = base.replace(".", "/")
        if fqn != f"{photo}.decodeProfileImageBitmap" or source.file_rel not in {
            f"{path}/data/local/AndroidPhotoCodec.kt",
            f"{path}/ui/profile/ProfileScreen.kt",
        }:
            return "Only AndroidPhotoCodec and ProfileScreen may use the photo decoder."
    return None


def _tarjan_scc(nodes: Iterable[str], adj: Dict[str, Set[str]]) -> List[List[str]]:
    """Return strongly connected components of size > 1 (cycles)."""
    index_counter = [0]
    stack: List[str] = []
    on_stack: Set[str] = set()
    indices: Dict[str, int] = {}
    lowlink: Dict[str, int] = {}
    cycles: List[List[str]] = []

    def strongconnect(node: str) -> None:
        indices[node] = index_counter[0]
        lowlink[node] = index_counter[0]
        index_counter[0] += 1
        stack.append(node)
        on_stack.add(node)

        for nxt in sorted(adj.get(node, ())):
            if nxt not in indices:
                strongconnect(nxt)
                lowlink[node] = min(lowlink[node], lowlink[nxt])
            elif nxt in on_stack:
                lowlink[node] = min(lowlink[node], indices[nxt])

        if lowlink[node] == indices[node]:
            comp: List[str] = []
            while True:
                w = stack.pop()
                on_stack.remove(w)
                comp.append(w)
                if w == node:
                    break
            if len(comp) > 1:
                cycles.append(sorted(comp))

    for node in sorted(set(nodes)):
        if node not in indices:
            strongconnect(node)
    return cycles


@dataclass
class AnalysisResult:
    files_scanned: int
    legacy_extra_files_scanned: int
    packages_scanned: int
    viewmodels_discovered: List[str]
    violations: List[Violation]
    used_exception_ids: Set[str]
    all_exception_ids: Set[str]


def analyze_source_tree(
    main_root: Path,
    config: Dict[str, object],
    extra_legacy_roots: Sequence[Path] = (),
) -> AnalysisResult:
    """Run all 9 architectural checks on `main_root` (and legacy checks on extra roots)."""
    validate_config(config)

    if not main_root.exists() or not main_root.is_dir():
        raise AnalyzerError(f"Main source root does not exist or is not a directory: {main_root}")

    kt_files = sorted(main_root.rglob("*.kt"))
    if not kt_files:
        raise AnalyzerError(f"No Kotlin files found under source root: {main_root}")

    base_package = str(config["base_package"])
    parsed_files: List[ParsedFile] = []
    for path in kt_files:
        rel = path.relative_to(main_root).as_posix()
        try:
            source = path.read_text(encoding="utf-8")
        except OSError as exc:
            raise AnalyzerError(f"Failed to read {path}: {exc}") from exc
        parsed_files.append(parse_kotlin_file(rel, source))

    legacy_cfg: Dict[str, object] = config["removed_legacy_symbols"]  # type: ignore[assignment]
    legacy_fqns: Set[str] = set(legacy_cfg["fqns"])  # type: ignore[arg-type]
    legacy_members: Set[str] = set(legacy_cfg["member_names"])  # type: ignore[arg-type]
    legacy_two_arg: Set[str] = set(legacy_cfg["forbidden_two_arg_calls"])  # type: ignore[arg-type]

    index = SymbolIndex(parsed_files, base_package, removed_fqns=legacy_fqns)
    for pf in parsed_files:
        pf.references = extract_file_references(pf, index)

    # Index exceptions for quick lookup and usage tracking
    exceptions_list: List[Dict[str, object]] = list(config.get("exceptions", []))  # type: ignore[arg-type]
    all_exception_ids: Set[str] = {str(e["id"]) for e in exceptions_list}
    used_exception_ids: Set[str] = set()

    def match_target_exception(rule: str, file_rel: str, fqn: str) -> Optional[str]:
        for exc in exceptions_list:
            if exc["rule"] == rule and exc["file"] == file_rel:
                target = str(exc["target"])
                if fqn == target or fqn.startswith(target + "."):
                    exc_id = str(exc["id"])
                    used_exception_ids.add(exc_id)
                    return exc_id
        return None

    def match_package_exception(
        file_rel: str, from_pkg: str, to_pkg: str, fqn: str
    ) -> Optional[str]:
        base_sym = index.symbol_fqn_prefix(fqn)
        for exc in exceptions_list:
            if (
                exc["rule"] == "PACKAGE_DIRECTION_AND_CYCLES"
                and exc["file"] == file_rel
                and exc["from_package"] == from_pkg
                and exc["to_package"] == to_pkg
            ):
                symbols = exc["symbols"]
                assert isinstance(symbols, list)
                for sym in symbols:
                    if fqn == sym or base_sym == sym or fqn.startswith(sym + "."):
                        exc_id = str(exc["id"])
                        used_exception_ids.add(exc_id)
                        return exc_id
        return None

    entry_cfg: Dict[str, object] = config["entry_and_binding_files"]  # type: ignore[assignment]
    app_file = str(entry_cfg["application"])
    activity_file = str(entry_cfg["activity"])
    nav_file = str(entry_cfg["navigation"])
    di_files: Set[str] = set(entry_cfg["di"])  # type: ignore[arg-type]
    entry_root_files = {app_file, activity_file, nav_file}

    # Navigation file top-level symbols (for forbidding UI/data from touching nav internals)
    nav_pf = index.files.get(nav_file)
    nav_symbols: Set[str] = set()
    if nav_pf:
        for decl in nav_pf.declarations:
            if decl.is_top_level:
                nav_symbols.add(decl.fqn)

    # All discovered ViewModels -> declaring file
    vm_declaring_file: Dict[str, str] = {}
    for vm_fqn in index.viewmodel_fqns:
        decl = index.by_fqn.get(vm_fqn)
        if decl:
            vm_declaring_file[vm_fqn] = decl.file_rel

    single_owner_creation: Dict[str, Set[str]] = {
        fqn: set(files)  # type: ignore[arg-type]
        for fqn, files in config["single_owner_creation_points"].items()  # type: ignore[union-attr]
    }
    # Dynamically include all discovered ViewModels in single-owner creation protection
    for vm_fqn in index.viewmodel_fqns:
        if vm_fqn not in single_owner_creation:
            single_owner_creation[vm_fqn] = set(di_files)

    kmp_cfg: Dict[str, object] = config["kmp_platform_adapters"]  # type: ignore[assignment]
    data_adapter_allowed: Dict[str, List[str]] = {
        str(item["file"]): list(item["allowed_prefixes"])
        for item in kmp_cfg["data_adapters"]  # type: ignore[index]
    }
    root_platform_files: Set[str] = set(kmp_cfg["root_platform_files"])  # type: ignore[arg-type]

    violations: List[Violation] = []
    seen_violations: Set[Tuple[str, str, int, str]] = set()

    def add_violation(rule: str, file_rel: str, line: int, dependency: str, reason: str) -> None:
        key = (rule, file_rel, line, dependency)
        if key not in seen_violations:
            seen_violations.add(key)
            violations.append(Violation(rule, file_rel, line, dependency, reason))

    # Helpers for forbidden prefixes
    presentation_infra_forbidden = (
        f"{base_package}.EiosApi",
        f"{base_package}.EiosOkHttp",
        f"{base_package}.EiosClientIdentity",
        f"{base_package}.EiosSessionManager",
        f"{base_package}.EiosLoginDiagnostics",
        f"{base_package}.LocalData",
        f"{base_package}.UniversityStorage",
        f"{base_package}.UniversityScheduleDb",
        f"{base_package}.PreferencesLimitStore",
        f"{base_package}.room",
        f"{base_package}.data.local",
        f"{base_package}.data.network.EiosAuthorizedClient",
        f"{base_package}.data.network.SessionAuthorizedClient",
        f"{base_package}.data.network.ScheduleRequestGate",
        f"{base_package}.data.schedule.load",
        f"{base_package}.data.schedule.sync",
        f"{base_package}.di",
        f"{base_package}.KemsuApplication",
        "androidx.room",
        "io.ktor",
        "okhttp3",
    )

    ui_infra_forbidden = (
        "androidx.navigation",
        "androidx.lifecycle.ViewModel",
        "androidx.lifecycle.AndroidViewModel",
        "androidx.lifecycle.ViewModelProvider",
        "androidx.lifecycle.SavedStateHandle",
        "androidx.lifecycle.viewmodel",
        "androidx.room",
        "io.ktor",
        "okhttp3",
        f"{base_package}.di",
        f"{base_package}.KemsuApplication",
        f"{base_package}.MainActivity",
        f"{base_package}.data",
        f"{base_package}.room",
        f"{base_package}.EiosApi",
        f"{base_package}.EiosSessionManager",
        f"{base_package}.EiosOkHttp",
        f"{base_package}.EiosClientIdentity",
        f"{base_package}.LocalData",
        f"{base_package}.NetworkCoordinator",
        f"{base_package}.UniversityStorage",
        f"{base_package}.UniversityScheduleDb",
        f"{base_package}.PreferencesLimitStore",
        f"{base_package}.presentation.schedule.operation",
        f"{base_package}.presentation.schedule.loading.ScheduleDayActions",
        f"{base_package}.presentation.search.DirectoryRequests",
    )

    data_domain_forbidden = (
        f"{base_package}.presentation",
        f"{base_package}.ui",
        f"{base_package}.di",
        f"{base_package}.MainActivity",
        f"{base_package}.KemsuApplication",
        "androidx.compose",
        "androidx.navigation",
        "androidx.lifecycle.ViewModel",
        "androidx.lifecycle.AndroidViewModel",
        "androidx.lifecycle.ViewModelProvider",
    )

    # Package graph and cross-package top-level symbol graph for Rule 8 cycle detection
    pkg_adj: Dict[str, Set[str]] = defaultdict(set)
    pkg_edge_evidence: Dict[Tuple[str, str], List[Tuple[str, int, str]]] = defaultdict(list)
    sym_adj: Dict[str, Set[str]] = defaultdict(set)
    sym_nodes: Set[str] = set()
    sym_edge_evidence: Dict[Tuple[str, str], List[Tuple[str, int, str]]] = defaultdict(list)

    def top_level_owner_of(fqn: str) -> Optional[SymbolDecl]:
        decl = index.by_fqn.get(fqn)
        while decl is not None and not decl.is_top_level:
            if decl.owner_fqn:
                decl = index.by_fqn.get(decl.owner_fqn)
            elif "." in decl.fqn:
                decl = index.by_fqn.get(decl.fqn.rsplit(".", 1)[0])
            else:
                decl = None
        return decl

    for pf in parsed_files:
        layer = _layer_of_package(pf.package, base_package)
        declares_vm = any(d.fqn in index.viewmodel_fqns for d in pf.declarations)
        file_own_vms = {d.fqn for d in pf.declarations if d.fqn in index.viewmodel_fqns}
        is_composable_screen_file = (
            layer == "ui"
            or (pf.file_rel in index.composable_files and pf.file_rel not in {activity_file, nav_file})
        )

        # Rule 7: check declarations of removed legacy symbols
        # Rule 6: anonymous/local `object : ViewModel()` outside DI constructs a ViewModel inline
        for decl in pf.declarations:
            if decl.fqn in legacy_fqns:
                add_violation(
                    "NO_REMOVED_LEGACY_SYMBOLS",
                    pf.file_rel,
                    decl.line,
                    decl.fqn,
                    "Declaration reintroduces a removed legacy component.",
                )
            if (
                decl.is_local
                and decl.kind == "object"
                and decl.fqn in index.viewmodel_fqns
                and pf.file_rel not in di_files
            ):
                add_violation(
                    "SINGLE_PRODUCTION_CREATION_POINTS",
                    pf.file_rel,
                    decl.line,
                    decl.fqn,
                    f"Inline anonymous ViewModel instantiation outside {sorted(di_files)}.",
                )

        # Check every resolved reference in `pf`
        for ref in pf.references:
            fqn = ref.fqn
            base_sym = index.symbol_fqn_prefix(fqn)

            # --- Rule 7: NO_REMOVED_LEGACY_SYMBOLS ---
            if not fqn.startswith("."):
                matched_legacy = None
                for lfqn in legacy_fqns:
                    if fqn == lfqn or fqn.startswith(lfqn + ".") or base_sym == lfqn:
                        matched_legacy = lfqn
                        break
                if matched_legacy:
                    add_violation(
                        "NO_REMOVED_LEGACY_SYMBOLS",
                        pf.file_rel,
                        ref.line,
                        f"{ref.raw} -> {fqn}",
                        f"Reference to removed legacy symbol '{matched_legacy}'.",
                    )
                if (
                    ref.kind == "call"
                    and fqn in legacy_two_arg
                    and ref.arg_count == 2
                ):
                    add_violation(
                        "NO_REMOVED_LEGACY_SYMBOLS",
                        pf.file_rel,
                        ref.line,
                        f"{ref.raw}(2 args)",
                        "Two-argument legacy overload of withScheduleRefreshFinished was removed in I.3a.26.",
                    )
            else:
                if ref.member_name in legacy_members:
                    add_violation(
                        "NO_REMOVED_LEGACY_SYMBOLS",
                        pf.file_rel,
                        ref.line,
                        ref.raw,
                        f"Reference to removed legacy member '{ref.member_name}'.",
                    )
                continue

            # --- Rule 1: VM_NO_VM_DEPENDENCY ---
            if declares_vm or layer == "presentation":
                if base_sym in index.viewmodel_fqns and base_sym not in file_own_vms:
                    add_violation(
                        "VM_NO_VM_DEPENDENCY",
                        pf.file_rel,
                        ref.line,
                        f"{ref.raw} -> {base_sym}",
                        "Direct ViewModel-to-ViewModel dependency is forbidden.",
                    )

            # --- Rule 2: NO_DATA_DOMAIN_TO_PRESENTATION_UI ---
            is_data_or_domain_file = (
                layer in ("data", "domain", "room")
                or (layer == "root" and pf.file_rel not in entry_root_files)
            )
            if is_data_or_domain_file:
                if _matches_prefix(fqn, data_domain_forbidden) or base_sym in nav_symbols or base_sym in index.viewmodel_fqns:
                    add_violation(
                        "NO_DATA_DOMAIN_TO_PRESENTATION_UI",
                        pf.file_rel,
                        ref.line,
                        f"{ref.raw} -> {fqn}",
                        "Data/domain/storage layer must not depend on presentation, UI, DI, or navigation.",
                    )

            # --- Rule 3: VM_NO_DIRECT_INFRA ---
            if declares_vm or layer == "presentation":
                if _matches_prefix(fqn, presentation_infra_forbidden) or base_sym in index.room_annotated_fqns:
                    add_violation(
                        "VM_NO_DIRECT_INFRA",
                        pf.file_rel,
                        ref.line,
                        f"{ref.raw} -> {fqn}",
                        "ViewModel/presentation layer must use repositories/owners instead of direct EiosApi, Room/DAO, LocalData, or DI.",
                    )

            # --- Rule 4: UI_NO_INFRASTRUCTURE ---
            if is_composable_screen_file:
                if (
                    _matches_prefix(fqn, ui_infra_forbidden)
                    or base_sym in index.viewmodel_fqns
                    or base_sym in nav_symbols
                    or base_sym in index.room_annotated_fqns
                ):
                    add_violation(
                        "UI_NO_INFRASTRUCTURE",
                        pf.file_rel,
                        ref.line,
                        f"{ref.raw} -> {fqn}",
                        "Screen Composable/UI layer must stay UDF-pure without ViewModel, NavController, repository, or infrastructure dependencies.",
                    )

            # --- Rule 5: VIEWMODEL_AND_NAV_BINDING_POINTS ---
            if _matches_prefix(fqn, ("androidx.navigation",)):
                if pf.file_rel != nav_file:
                    add_violation(
                        "VIEWMODEL_AND_NAV_BINDING_POINTS",
                        pf.file_rel,
                        ref.line,
                        f"{ref.raw} -> {fqn}",
                        f"Navigation Compose APIs and NavController are allowed only in {nav_file}.",
                    )

            if _matches_prefix(
                fqn,
                (
                    "androidx.lifecycle.ViewModelProvider",
                    "androidx.lifecycle.viewmodel.compose",
                    "androidx.activity.viewModels",
                ),
            ):
                if pf.file_rel not in ({activity_file, nav_file} | di_files):
                    add_violation(
                        "VIEWMODEL_AND_NAV_BINDING_POINTS",
                        pf.file_rel,
                        ref.line,
                        f"{ref.raw} -> {fqn}",
                        f"ViewModelProvider / ViewModel acquisition is allowed only in {activity_file}, {nav_file}, and DI.",
                    )

            if _matches_prefix(fqn, (f"{base_package}.di.AppContainer",)):
                if pf.file_rel not in ({app_file, activity_file} | di_files):
                    add_violation(
                        "VIEWMODEL_AND_NAV_BINDING_POINTS",
                        pf.file_rel,
                        ref.line,
                        f"{ref.raw} -> {fqn}",
                        f"AppContainer access is allowed only in {app_file}, {activity_file}, and DI.",
                    )

            if _matches_prefix(fqn, (f"{base_package}.KemsuApplication",)):
                if pf.file_rel not in {app_file, activity_file}:
                    add_violation(
                        "VIEWMODEL_AND_NAV_BINDING_POINTS",
                        pf.file_rel,
                        ref.line,
                        f"{ref.raw} -> {fqn}",
                        f"KemsuApplication access is allowed only in {app_file} and {activity_file}.",
                    )

            if base_sym in index.viewmodel_fqns:
                allowed_vm_files = {vm_declaring_file.get(base_sym, ""), activity_file, nav_file} | di_files
                if pf.file_rel not in allowed_vm_files:
                    add_violation(
                        "VIEWMODEL_AND_NAV_BINDING_POINTS",
                        pf.file_rel,
                        ref.line,
                        f"{ref.raw} -> {base_sym}",
                        "ViewModel references are restricted to their declaring file, DI factories, and Activity/Navigation bindings.",
                    )
                if pf.file_rel == activity_file and base_sym == f"{base_package}.presentation.schedule.external.ExternalScheduleViewModel":
                    add_violation(
                        "VIEWMODEL_AND_NAV_BINDING_POINTS",
                        pf.file_rel,
                        ref.line,
                        f"{ref.raw} -> {base_sym}",
                        "ExternalScheduleViewModel must be scoped to NavBackStackEntry in ScheduleNavigation.kt, never Activity.",
                    )

            if pf.file_rel in di_files:
                if _matches_prefix(
                    fqn,
                    (
                        f"{base_package}.MainActivity",
                        "android.app.Activity",
                        "androidx.activity",
                        "androidx.navigation",
                        f"{base_package}.ui",
                    ),
                ):
                    add_violation(
                        "VIEWMODEL_AND_NAV_BINDING_POINTS",
                        pf.file_rel,
                        ref.line,
                        f"{ref.raw} -> {fqn}",
                        "Process-scoped AppContainer must not hold Activity, NavController, or UI references.",
                    )

            # --- Rule 6: SINGLE_PRODUCTION_CREATION_POINTS ---
            if ref.kind in ("call", "callable_ref") and not ref.is_supertype:
                created_owner: Optional[str] = None
                if fqn in single_owner_creation:
                    created_owner = fqn
                elif (
                    fqn == f"{base_package}.di.AppContainer.create"
                    and f"{base_package}.di.AppContainer" in single_owner_creation
                ):
                    created_owner = f"{base_package}.di.AppContainer"
                elif (
                    fqn
                    in (
                        f"{base_package}.room.UniversityRoomDatabase.openApplication",
                        f"{base_package}.room.UniversityRoomDatabase.openInMemory",
                    )
                    and f"{base_package}.room.UniversityRoomDatabase" in single_owner_creation
                ):
                    created_owner = f"{base_package}.room.UniversityRoomDatabase"

                if created_owner is not None:
                    allowed_creators = single_owner_creation[created_owner]
                    if pf.file_rel not in allowed_creators:
                        if not match_target_exception(
                            "SINGLE_PRODUCTION_CREATION_POINTS", pf.file_rel, created_owner
                        ):
                            dep_label = (
                                f"{ref.raw}(...) -> {created_owner}"
                                if ref.kind == "call"
                                else f"{ref.raw} -> {created_owner}"
                            )
                            add_violation(
                                "SINGLE_PRODUCTION_CREATION_POINTS",
                                pf.file_rel,
                                ref.line,
                                dep_label,
                                f"Alternative production instantiation of single-owner component '{created_owner}' outside {sorted(allowed_creators)}.",
                            )

            # --- Rule 8: PACKAGE_DIRECTION_AND_CYCLES ---
            photo_error = _photo_boundary(base_package, pf, fqn)
            if photo_error:
                add_violation("PACKAGE_DIRECTION_AND_CYCLES", pf.file_rel, ref.line, fqn, photo_error)
            target_pkg = index.package_of_fqn(fqn)
            if target_pkg and target_pkg != pf.package:
                # Special handling: BuildConfig / R in root are generated Android resources, not source cycles
                if fqn in (f"{base_package}.R", f"{base_package}.BuildConfig") or fqn.startswith(
                    (f"{base_package}.R.", f"{base_package}.BuildConfig.")
                ):
                    pass
                else:
                    target_layer = _layer_of_package(target_pkg, base_package)
                    # Check layer direction violations
                    forbidden_direction_reason: Optional[str] = None
                    if layer == "domain" and target_layer in ("data", "room", "presentation", "ui", "di"):
                        forbidden_direction_reason = f"Domain package '{pf.package}' must not depend on {target_layer} package '{target_pkg}'."
                    elif layer == "room" and target_layer in ("data", "presentation", "ui", "di"):
                        forbidden_direction_reason = f"Room package '{pf.package}' must not depend on {target_layer} package '{target_pkg}'."
                    elif layer == "data" and target_layer in ("presentation", "ui", "di", "room"):
                        forbidden_direction_reason = f"Data package '{pf.package}' must not depend on {target_layer} package '{target_pkg}'."
                    elif layer == "presentation" and target_layer in ("ui", "di", "room"):
                        forbidden_direction_reason = f"Presentation package '{pf.package}' must not depend on {target_layer} package '{target_pkg}'."
                    elif layer == "ui" and target_layer in ("data", "di", "room"):
                        forbidden_direction_reason = f"UI package '{pf.package}' must not depend on {target_layer} package '{target_pkg}'."
                    elif layer == "di" and target_layer in ("ui", "room"):
                        forbidden_direction_reason = f"DI package '{pf.package}' must not depend on {target_layer} package '{target_pkg}'."

                    if forbidden_direction_reason:
                        if not match_package_exception(pf.file_rel, pf.package, target_pkg, fqn):
                            add_violation(
                                "PACKAGE_DIRECTION_AND_CYCLES",
                                pf.file_rel,
                                ref.line,
                                f"{pf.package} -> {target_pkg} ({fqn})",
                                forbidden_direction_reason,
                            )

                    # Add to package cycle graph unless covered by a concrete narrow exception
                    if not match_package_exception(pf.file_rel, pf.package, target_pkg, fqn):
                        pkg_adj[pf.package].add(target_pkg)
                        pkg_edge_evidence[(pf.package, target_pkg)].append(
                            (pf.file_rel, ref.line, fqn)
                        )

                    # Track cross-package top-level symbol edges regardless of package exceptions
                    # so EXC-ARCH08-* / EXC-PKG-ROOT-* cannot mask a new direct class/symbol cycle.
                    if ref.kind != "import" and ref.enclosing_top_decl:
                        target_top = top_level_owner_of(base_sym)
                        if (
                            target_top is not None
                            and target_top.package != pf.package
                            and target_top.fqn != ref.enclosing_top_decl
                        ):
                            sym_nodes.add(ref.enclosing_top_decl)
                            sym_nodes.add(target_top.fqn)
                            sym_adj[ref.enclosing_top_decl].add(target_top.fqn)
                            sym_edge_evidence[(ref.enclosing_top_decl, target_top.fqn)].append(
                                (pf.file_rel, ref.line, fqn)
                            )

            # --- Rule 9: KMP_PORTABLE_NO_PLATFORM ---
            is_portable_file = (
                layer in ("domain", "data", "presentation")
                or (layer == "root" and pf.file_rel not in root_platform_files)
            )
            if is_portable_file:
                kmp_forbidden: Optional[str] = None
                if fqn.startswith("android."):
                    allowed_prefs = data_adapter_allowed.get(pf.file_rel, [])
                    if not _matches_prefix(fqn, allowed_prefs):
                        kmp_forbidden = "Android SDK dependency in KMP-portable logic."
                elif fqn in (f"{base_package}.BuildConfig", f"{base_package}.R") or fqn.startswith(
                    (f"{base_package}.BuildConfig.", f"{base_package}.R.")
                ):
                    kmp_forbidden = "Android BuildConfig/R dependency in KMP-portable logic."
                elif fqn.startswith("okhttp3."):
                    kmp_forbidden = "OkHttp platform dependency in KMP-portable logic."
                elif _matches_prefix(
                    fqn, ("androidx.room", "androidx.navigation", "androidx.activity", "androidx.compose")
                ):
                    kmp_forbidden = "AndroidX UI/Room/Navigation dependency in KMP-portable logic."
                elif layer == "domain" and (fqn.startswith("androidx.") or fqn.startswith("io.ktor.")):
                    kmp_forbidden = "Framework/network dependency in pure domain logic."

                if kmp_forbidden:
                    if not match_target_exception("KMP_PORTABLE_NO_PLATFORM", pf.file_rel, fqn):
                        add_violation(
                            "KMP_PORTABLE_NO_PLATFORM",
                            pf.file_rel,
                            ref.line,
                            f"{ref.raw} -> {fqn}",
                            kmp_forbidden,
                        )

    # Structural ownership checks for Rule 5 on MainActivity, ScheduleNavigation, AppContainer
    _check_binding_ownership_invariants(
        index=index,
        base_package=base_package,
        activity_file=activity_file,
        nav_file=nav_file,
        di_files=di_files,
        add_violation=add_violation,
    )

    # Rule 8: Tarjan SCC cycle detection on non-exempted package graph
    cycles = _tarjan_scc(index.all_packages, pkg_adj)
    for cycle in cycles:
        cycle_set = set(cycle)
        cycle_label = " <-> ".join(cycle)
        for src_pkg in cycle:
            for dst_pkg in sorted(pkg_adj.get(src_pkg, ())):
                if dst_pkg in cycle_set:
                    evidences = pkg_edge_evidence.get((src_pkg, dst_pkg), [])
                    if evidences:
                        ev_file, ev_line, ev_fqn = evidences[0]
                        add_violation(
                            "PACKAGE_DIRECTION_AND_CYCLES",
                            ev_file,
                            ev_line,
                            f"{src_pkg} -> {dst_pkg} ({ev_fqn})",
                            f"Unexempted package dependency cycle detected: [{cycle_label}].",
                        )

    # Rule 8b: Direct cross-package top-level symbol cycles (never masked by package exceptions)
    symbol_cycles = _tarjan_scc(sym_nodes, sym_adj)
    for sym_cycle in symbol_cycles:
        sym_cycle_set = set(sym_cycle)
        sym_label = " <-> ".join(s.rsplit(".", 1)[-1] for s in sym_cycle)
        for src_sym in sym_cycle:
            for dst_sym in sorted(sym_adj.get(src_sym, ())):
                if dst_sym in sym_cycle_set:
                    evidences = sym_edge_evidence.get((src_sym, dst_sym), [])
                    if evidences:
                        ev_file, ev_line, ev_fqn = evidences[0]
                        add_violation(
                            "PACKAGE_DIRECTION_AND_CYCLES",
                            ev_file,
                            ev_line,
                            f"{src_sym} -> {dst_sym} ({ev_fqn})",
                            f"Direct cross-package symbol cycle detected (not maskable by package exceptions): [{sym_label}].",
                        )

    # Optional extra roots (e.g. test, testShared, androidTest) for Rule 7 (legacy symbols)
    extra_count = 0
    for extra_root in extra_legacy_roots:
        if not extra_root.exists() or not extra_root.is_dir():
            raise AnalyzerError(f"Extra legacy root does not exist: {extra_root}")
        extra_files = sorted(extra_root.rglob("*.kt"))
        extra_parsed: List[ParsedFile] = []
        for path in extra_files:
            rel = f"{extra_root.as_posix()}/{path.relative_to(extra_root).as_posix()}"
            extra_parsed.append(parse_kotlin_file(rel, path.read_text(encoding="utf-8")))
        extra_count += len(extra_parsed)
        extra_index = SymbolIndex(
            parsed_files + extra_parsed, base_package, removed_fqns=legacy_fqns
        )
        for epf in extra_parsed:
            epf.references = extract_file_references(epf, extra_index)
            for decl in epf.declarations:
                if decl.fqn in legacy_fqns:
                    add_violation(
                        "NO_REMOVED_LEGACY_SYMBOLS",
                        epf.file_rel,
                        decl.line,
                        decl.fqn,
                        "Test declaration reintroduces a removed legacy component.",
                    )
            for ref in epf.references:
                fqn = ref.fqn
                if fqn.startswith("."):
                    if ref.member_name in legacy_members:
                        add_violation(
                            "NO_REMOVED_LEGACY_SYMBOLS",
                            epf.file_rel,
                            ref.line,
                            ref.raw,
                            f"Reference to removed legacy member '{ref.member_name}'.",
                        )
                    continue
                base_sym = extra_index.symbol_fqn_prefix(fqn)
                for lfqn in legacy_fqns:
                    if fqn == lfqn or fqn.startswith(lfqn + ".") or base_sym == lfqn:
                        add_violation(
                            "NO_REMOVED_LEGACY_SYMBOLS",
                            epf.file_rel,
                            ref.line,
                            f"{ref.raw} -> {fqn}",
                            f"Reference to removed legacy symbol '{lfqn}'.",
                        )
                        break
                if ref.kind == "call" and fqn in legacy_two_arg and ref.arg_count == 2:
                    add_violation(
                        "NO_REMOVED_LEGACY_SYMBOLS",
                        epf.file_rel,
                        ref.line,
                        f"{ref.raw}(2 args)",
                        "Two-argument legacy overload of withScheduleRefreshFinished was removed in I.3a.26.",
                    )

    violations.sort(key=lambda v: (v.rule, v.file_rel, v.line, v.dependency))

    return AnalysisResult(
        files_scanned=len(parsed_files),
        legacy_extra_files_scanned=extra_count,
        packages_scanned=len(index.all_packages),
        viewmodels_discovered=sorted(index.viewmodel_fqns),
        violations=violations,
        used_exception_ids=used_exception_ids,
        all_exception_ids=all_exception_ids,
    )


def _resolve_chain_at(
    pf: ParsedFile, index: SymbolIndex, idx: int
) -> Tuple[Optional[str], int]:
    """Resolve a simple or dotted identifier starting at `idx` (skipping member tails)."""
    toks = pf.tokens
    if idx >= len(toks) or toks[idx].kind != "IDENT":
        return None, idx + 1
    if idx > 0 and toks[idx - 1].text == ".":
        return None, idx + 1
    dotted, end_idx = _read_dotted_ident(toks, idx)
    if not dotted:
        return None, idx + 1
    resolved = index.resolve_name(pf, dotted)
    if resolved:
        resolved = index.deref_typealias(resolved)
    return resolved, end_idx


def _extract_provider_target_range(
    toks: Sequence[Token], pos: int
) -> Optional[Tuple[int, int]]:
    """Return token range `(start, end)` of `[...]` or `.get(...)` immediately at `pos`."""
    pos = _skip_newlines(toks, pos)
    if pos < len(toks) and toks[pos].text == "[":
        return (pos + 1, _skip_balanced(toks, pos, "[", "]"))
    if (
        pos + 2 < len(toks)
        and toks[pos].text == "."
        and toks[pos + 1].text == "get"
        and toks[pos + 2].text == "("
    ):
        return (pos + 3, _skip_balanced(toks, pos + 2, "(", ")"))
    return None


def _statement_rhs_idents(toks: Sequence[Token], eq_idx: int) -> Tuple[Set[str], int]:
    """Collect non-named-arg identifiers from a `= <expr>` RHS up to statement end."""
    n = len(toks)
    idents: Set[str] = set()
    scan = _skip_newlines(toks, eq_idx + 1)
    paren_d = 0
    bracket_d = 0
    brace_d = 0
    continuation_ops = {".", "?.", "?:", "&&", "||", "+", "-", "*", "/", "=", "->"}
    while scan < n:
        t = toks[scan]
        if t.kind == "NEWLINE":
            if paren_d == 0 and bracket_d == 0 and brace_d == 0:
                prev_idx = scan - 1
                while prev_idx > eq_idx and toks[prev_idx].kind == "NEWLINE":
                    prev_idx -= 1
                nxt_idx = _skip_newlines(toks, scan + 1)
                prev_continues = prev_idx > eq_idx and toks[prev_idx].text in continuation_ops
                nxt_continues = nxt_idx < n and toks[nxt_idx].text in (".", "?.", "?:", "&&", "||")
                if not prev_continues and not nxt_continues:
                    break
            scan += 1
            continue
        if t.text in (";", "}") and paren_d == 0 and bracket_d == 0 and brace_d == 0:
            break
        if t.text == "(":
            paren_d += 1
        elif t.text == ")":
            paren_d = max(0, paren_d - 1)
        elif t.text == "[":
            bracket_d += 1
        elif t.text == "]":
            bracket_d = max(0, bracket_d - 1)
        elif t.text == "{":
            brace_d += 1
        elif t.text == "}":
            brace_d = max(0, brace_d - 1)
        elif t.kind == "IDENT" and t.text not in KOTLIN_KEYWORDS:
            # Exclude named argument labels `<param> =` inside parentheses
            nxt = _skip_newlines(toks, scan + 1)
            prev_i = scan - 1
            while prev_i >= 0 and toks[prev_i].kind == "NEWLINE":
                prev_i -= 1
            is_named_arg = (
                paren_d > 0
                and nxt < n
                and toks[nxt].text == "="
                and prev_i >= 0
                and toks[prev_i].text in ("(", ",")
            )
            if not is_named_arg:
                idents.add(t.text)
        scan += 1
    return idents, scan


def _check_binding_ownership_invariants(
    index: SymbolIndex,
    base_package: str,
    activity_file: str,
    nav_file: str,
    di_files: Set[str],
    add_violation,
) -> None:
    """Check structural ownership/scoping invariants in Activity, Navigation, and DI."""
    external_vm = f"{base_package}.presentation.schedule.external.ExternalScheduleViewModel"
    subgroup_vm = f"{base_package}.presentation.profile.SubgroupViewModel"

    def scan_target_range_for_vms(
        pf: ParsedFile, target_range: Tuple[int, int]
    ) -> List[str]:
        toks = pf.tokens
        found: List[str] = []
        scan = target_range[0]
        limit = min(target_range[1], len(toks))
        while scan < limit:
            vm_cand, scan_end = _resolve_chain_at(pf, index, scan)
            if vm_cand and vm_cand in index.viewmodel_fqns:
                found.append(vm_cand)
            scan = max(scan + 1, scan_end)
        return found

    def find_assigned_provider_var(pf: ParsedFile, val_idx: int) -> Optional[str]:
        """Return var name if `val/var <name> = ViewModelProvider(...)` binds a provider."""
        toks = pf.tokens
        n = len(toks)
        name_idx = _skip_newlines(toks, val_idx + 1)
        if name_idx >= n or toks[name_idx].kind != "IDENT":
            return None
        var_name = toks[name_idx].text
        eq_scan = _skip_newlines(toks, name_idx + 1)
        if eq_scan < n and toks[eq_scan].text == ":":
            eq_scan += 1
            while eq_scan < n and toks[eq_scan].text not in ("=", "\n", ";", "{"):
                if toks[eq_scan].text == "<":
                    eq_scan = _skip_balanced(toks, eq_scan, "<", ">")
                else:
                    eq_scan += 1
        if eq_scan >= n or toks[eq_scan].text != "=":
            return None
        rhs_idx = _skip_newlines(toks, eq_scan + 1)
        rhs_resolved, rhs_end = _resolve_chain_at(pf, index, rhs_idx)
        if rhs_resolved != "androidx.lifecycle.ViewModelProvider":
            return None
        after_call = _skip_newlines(toks, rhs_end)
        if after_call >= n or toks[after_call].text != "(":
            return None
        after_args = _skip_balanced(toks, after_call, "(", ")")
        if _extract_provider_target_range(toks, after_args) is not None:
            return None
        return var_name

    # 1. ScheduleNavigation.kt: ViewModelProvider(...) (direct or via local variable, including alias)
    #    may only acquire ExternalScheduleViewModel.
    nav_pf = index.files.get(nav_file)
    if nav_pf is not None:
        toks = nav_pf.tokens
        n = len(toks)
        idx = nav_pf.body_start_index
        provider_vars_stack: List[Set[str]] = [set()]
        while idx < n:
            tok = toks[idx]
            if tok.text == "{":
                provider_vars_stack.append(set())
                idx += 1
                continue
            if tok.text == "}":
                if len(provider_vars_stack) > 1:
                    provider_vars_stack.pop()
                idx += 1
                continue

            # Track `val/var <p> = ViewModelProvider(...)` (resolving aliases/FQNs)
            if tok.kind == "IDENT" and tok.text in ("val", "var"):
                bound_var = find_assigned_provider_var(nav_pf, idx)
                if bound_var:
                    provider_vars_stack[-1].add(bound_var)
                idx += 1
                continue

            # Check `<provider_var>[...]` or `<provider_var>.get(...)`
            if tok.kind == "IDENT" and any(tok.text in scope for scope in provider_vars_stack):
                prev_i = idx - 1
                while prev_i >= 0 and toks[prev_i].kind == "NEWLINE":
                    prev_i -= 1
                if prev_i < 0 or toks[prev_i].text not in (".", "?."):
                    target_range = _extract_provider_target_range(toks, idx + 1)
                    if target_range is not None:
                        for vm_cand in scan_target_range_for_vms(nav_pf, target_range):
                            if vm_cand != external_vm:
                                add_violation(
                                    "VIEWMODEL_AND_NAV_BINDING_POINTS",
                                    nav_file,
                                    tok.line,
                                    f"{tok.text}[{vm_cand}]",
                                    "Only ExternalScheduleViewModel may be acquired via ViewModelProvider in ScheduleNavigation.kt; Activity-scoped ViewModels belong to MainActivity.",
                                )
                        idx = target_range[1]
                        continue

            resolved, end_idx = _resolve_chain_at(nav_pf, index, idx)
            if resolved == "androidx.lifecycle.ViewModelProvider":
                line = tok.line
                after_call = _skip_newlines(toks, end_idx)
                if after_call < n and toks[after_call].text == "(":
                    after_args = _skip_balanced(toks, after_call, "(", ")")
                    target_range = _extract_provider_target_range(toks, after_args)
                    if target_range is not None:
                        for vm_cand in scan_target_range_for_vms(nav_pf, target_range):
                            if vm_cand != external_vm:
                                add_violation(
                                    "VIEWMODEL_AND_NAV_BINDING_POINTS",
                                    nav_file,
                                    line,
                                    f"ViewModelProvider(...)[{vm_cand}]",
                                    "Only ExternalScheduleViewModel may be acquired via ViewModelProvider in ScheduleNavigation.kt; Activity-scoped ViewModels belong to MainActivity.",
                                )
            idx = max(idx + 1, end_idx)

    # 2. MainActivity.kt: SubgroupViewModel acquisition via ViewModelProvider (direct, aliased,
    #    or via local provider variable) must occur inside an enclosing `by lazy { ... }` block.
    act_pf = index.files.get(activity_file)
    if act_pf is not None:
        toks = act_pf.tokens
        n = len(toks)
        idx = act_pf.body_start_index
        lazy_brace_stack: List[bool] = []
        pending_lazy_brace = False
        provider_vars_stack = [set()]

        while idx < n:
            tok = toks[idx]
            if tok.text == "{":
                lazy_brace_stack.append(pending_lazy_brace)
                pending_lazy_brace = False
                provider_vars_stack.append(set())
                idx += 1
                continue
            if tok.text == "}":
                if lazy_brace_stack:
                    lazy_brace_stack.pop()
                if len(provider_vars_stack) > 1:
                    provider_vars_stack.pop()
                pending_lazy_brace = False
                idx += 1
                continue
            if tok.text in (";", "=") or (
                tok.kind == "IDENT" and tok.text in ("val", "var", "fun", "class", "interface", "object")
            ):
                pending_lazy_brace = False

            # Detect `by lazy { ... }` or `by lazy(...) { ... }` on the current declaration
            if tok.kind == "IDENT" and tok.text == "by":
                nxt_i = _skip_newlines(toks, idx + 1)
                if nxt_i < n and toks[nxt_i].kind == "IDENT" and toks[nxt_i].text == "lazy":
                    after_lazy = _skip_newlines(toks, nxt_i + 1)
                    if after_lazy < n and toks[after_lazy].text == "(":
                        after_lazy = _skip_newlines(
                            toks, _skip_balanced(toks, after_lazy, "(", ")")
                        )
                    if after_lazy < n and toks[after_lazy].text == "{":
                        pending_lazy_brace = True
                idx += 1
                continue

            # Track `val/var <p> = ViewModelProvider(...)` in MainActivity
            if tok.kind == "IDENT" and tok.text in ("val", "var"):
                bound_var = find_assigned_provider_var(act_pf, idx)
                if bound_var:
                    provider_vars_stack[-1].add(bound_var)
                idx += 1
                continue

            # Check `<provider_var>[SubgroupViewModel::class.java]` / `.get(...)`
            if tok.kind == "IDENT" and any(tok.text in scope for scope in provider_vars_stack):
                prev_i = idx - 1
                while prev_i >= 0 and toks[prev_i].kind == "NEWLINE":
                    prev_i -= 1
                if prev_i < 0 or toks[prev_i].text not in (".", "?."):
                    target_range = _extract_provider_target_range(toks, idx + 1)
                    if target_range is not None:
                        if subgroup_vm in scan_target_range_for_vms(act_pf, target_range):
                            if not any(lazy_brace_stack):
                                add_violation(
                                    "VIEWMODEL_AND_NAV_BINDING_POINTS",
                                    activity_file,
                                    tok.line,
                                    subgroup_vm,
                                    "SubgroupViewModel must be bound lazily (`by lazy`) in MainActivity.",
                                )
                        idx = target_range[1]
                        continue

            # Check direct `<ViewModelProvider>(...)[SubgroupViewModel::class.java]` / `.get(...)`
            resolved, end_idx = _resolve_chain_at(act_pf, index, idx)
            if resolved == "androidx.lifecycle.ViewModelProvider":
                line = tok.line
                after_call = _skip_newlines(toks, end_idx)
                if after_call < n and toks[after_call].text == "(":
                    after_args = _skip_balanced(toks, after_call, "(", ")")
                    target_range = _extract_provider_target_range(toks, after_args)
                    if target_range is not None:
                        if subgroup_vm in scan_target_range_for_vms(act_pf, target_range):
                            if not any(lazy_brace_stack):
                                add_violation(
                                    "VIEWMODEL_AND_NAV_BINDING_POINTS",
                                    activity_file,
                                    line,
                                    subgroup_vm,
                                    "SubgroupViewModel must be bound lazily (`by lazy`) in MainActivity.",
                                )
            idx = max(idx + 1, end_idx)

    # 3. DI files: must not pass `containerScope` (directly or via intra-file alias/helper)
    #    to any ViewModel constructor.
    for di_file in di_files:
        di_pf = index.files.get(di_file)
        if di_pf is None:
            continue
        toks = di_pf.tokens
        n = len(toks)
        idx = di_pf.body_start_index
        scope_aliases_stack: List[Set[str]] = [{"containerScope"}]
        paren_depth = 0

        def all_scope_aliases() -> Set[str]:
            merged: Set[str] = set()
            for scope in scope_aliases_stack:
                merged.update(scope)
            return merged

        while idx < n:
            tok = toks[idx]
            if tok.text == "{":
                scope_aliases_stack.append(set())
                idx += 1
                continue
            if tok.text == "}":
                if len(scope_aliases_stack) > 1:
                    scope_aliases_stack.pop()
                idx += 1
                continue
            if tok.text == "(":
                paren_depth += 1
                idx += 1
                continue
            if tok.text == ")":
                paren_depth = max(0, paren_depth - 1)
                idx += 1
                continue

            # Track `val/var <alias> = <expr referencing containerScope or alias>`
            if paren_depth == 0 and tok.kind == "IDENT" and tok.text in ("val", "var"):
                name_idx = _skip_newlines(toks, idx + 1)
                if name_idx < n and toks[name_idx].kind == "IDENT":
                    var_name = toks[name_idx].text
                    eq_scan = _skip_newlines(toks, name_idx + 1)
                    if eq_scan < n and toks[eq_scan].text == ":":
                        eq_scan += 1
                        while eq_scan < n and toks[eq_scan].text not in ("=", "\n", ";", "{"):
                            if toks[eq_scan].text == "<":
                                eq_scan = _skip_balanced(toks, eq_scan, "<", ">")
                            else:
                                eq_scan += 1
                    if eq_scan < n and toks[eq_scan].text == "=":
                        rhs_idents, _ = _statement_rhs_idents(toks, eq_scan)
                        if rhs_idents & all_scope_aliases():
                            scope_aliases_stack[-1].add(var_name)
                idx += 1
                continue

            # Track reassignment `<alias> = <expr referencing containerScope or alias>`
            if (
                paren_depth == 0
                and tok.kind == "IDENT"
                and tok.text not in KOTLIN_KEYWORDS
            ):
                nxt_eq = _skip_newlines(toks, idx + 1)
                if nxt_eq < n and toks[nxt_eq].text == "=":
                    prev_i = idx - 1
                    while prev_i >= 0 and toks[prev_i].kind == "NEWLINE":
                        prev_i -= 1
                    if prev_i < 0 or toks[prev_i].text not in (".", "?."):
                        rhs_idents, _ = _statement_rhs_idents(toks, nxt_eq)
                        if rhs_idents & all_scope_aliases():
                            scope_aliases_stack[-1].add(tok.text)

            # Track expression-body helper `fun <helper>(...) = containerScope`
            if paren_depth == 0 and tok.kind == "IDENT" and tok.text == "fun":
                name_idx = _skip_newlines(toks, idx + 1)
                if name_idx < n and toks[name_idx].kind == "IDENT":
                    fn_name = toks[name_idx].text
                    scan_fn = _skip_newlines(toks, name_idx + 1)
                    if scan_fn < n and toks[scan_fn].text == "(":
                        scan_fn = _skip_balanced(toks, scan_fn, "(", ")")
                    scan_fn = _skip_newlines(toks, scan_fn)
                    if scan_fn < n and toks[scan_fn].text == ":":
                        scan_fn += 1
                        while scan_fn < n and toks[scan_fn].text not in ("=", "{", "\n", ";"):
                            scan_fn += 1
                    if scan_fn < n and toks[scan_fn].text == "=":
                        rhs_idents, _ = _statement_rhs_idents(toks, scan_fn)
                        if rhs_idents & all_scope_aliases():
                            scope_aliases_stack[-1].add(fn_name)
                idx += 1
                continue

            resolved, end_idx = _resolve_chain_at(di_pf, index, idx)
            if resolved and resolved in index.viewmodel_fqns:
                after = _skip_newlines(toks, end_idx)
                if after < n and toks[after].text == "(":
                    end_paren = _skip_balanced(toks, after, "(", ")")
                    # Collect call argument identifiers (excluding named parameter labels `<name> =`)
                    call_idents: Set[str] = set()
                    arg_i = after + 1
                    while arg_i < end_paren - 1:
                        arg_tok = toks[arg_i]
                        if arg_tok.kind == "IDENT" and arg_tok.text not in KOTLIN_KEYWORDS:
                            nxt_i = _skip_newlines(toks, arg_i + 1)
                            prev_i = arg_i - 1
                            while prev_i > after and toks[prev_i].kind == "NEWLINE":
                                prev_i -= 1
                            is_label = (
                                nxt_i < end_paren
                                and toks[nxt_i].text == "="
                                and toks[prev_i].text in ("(", ",")
                            )
                            if not is_label:
                                call_idents.add(arg_tok.text)
                        arg_i += 1
                    leaked = sorted(call_idents & all_scope_aliases())
                    if leaked:
                        add_violation(
                            "VIEWMODEL_AND_NAV_BINDING_POINTS",
                            di_file,
                            tok.line,
                            f"{resolved}(..., {leaked[0]})",
                            "ViewModels must not share containerScope; each ViewModel instance requires its own scope.",
                        )
            idx = max(idx + 1, end_idx)


def format_report(result: AnalysisResult, check_unused_exceptions: bool) -> str:
    lines: List[str] = [
        "Kemsu Schedule Architecture Check",
        f"Scanned main Kotlin files: {result.files_scanned}",
        f"Scanned extra legacy source files: {result.legacy_extra_files_scanned}",
        f"Scanned packages: {result.packages_scanned}",
        f"Discovered ViewModels ({len(result.viewmodels_discovered)}): "
        + ", ".join(vm.rsplit(".", 1)[-1] for vm in result.viewmodels_discovered),
        f"Configured exceptions used: {len(result.used_exception_ids)}/{len(result.all_exception_ids)}",
    ]
    unused = sorted(result.all_exception_ids - result.used_exception_ids)
    if unused:
        lines.append(f"Unused configured exceptions ({len(unused)}): {', '.join(unused)}")
    if result.violations:
        lines.append(f"Violations ({len(result.violations)}):")
        for v in result.violations:
            lines.append(f"  - {v.format_text()}")
    elif check_unused_exceptions and unused:
        lines.append("Result: FAIL (unused exceptions detected with --fail-on-unused-exceptions)")
    else:
        lines.append("Result: PASS (0 violations)")
    return "\n".join(lines) + "\n"


def load_config(config_path: Path) -> Dict[str, object]:
    if not config_path.exists() or not config_path.is_file():
        raise AnalyzerError(f"Rules config file not found: {config_path}")
    try:
        data = json.loads(config_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise AnalyzerError(f"Failed to parse rules config {config_path}: {exc}") from exc
    if not isinstance(data, dict):
        raise AnalyzerError(f"Rules config root must be a JSON object: {config_path}")
    return data


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="Check architectural boundaries for Kemsu Schedule."
    )
    parser.add_argument(
        "--main-root",
        type=Path,
        default=Path("app/src/main/java"),
        help="Path to main Kotlin source root (default: app/src/main/java).",
    )
    parser.add_argument(
        "--config",
        type=Path,
        default=Path("config/architecture/rules.json"),
        help="Path to declarative rules and narrow exceptions JSON config.",
    )
    parser.add_argument(
        "--extra-legacy-root",
        action="append",
        type=Path,
        default=[],
        help="Additional source roots to check for removed legacy symbols (Rule 7).",
    )
    parser.add_argument(
        "--report",
        type=Path,
        default=None,
        help="Optional path to write a plain-text report.",
    )
    parser.add_argument(
        "--json-report",
        type=Path,
        default=None,
        help="Optional path to write a JSON report.",
    )
    parser.add_argument(
        "--fail-on-unused-exceptions",
        action="store_true",
        help="Fail with exit code 1 if any configured exception was not matched.",
    )

    args = parser.parse_args(argv)
    try:
        config = load_config(args.config)
        result = analyze_source_tree(
            main_root=args.main_root,
            config=config,
            extra_legacy_roots=args.extra_legacy_root,
        )
        unused = sorted(result.all_exception_ids - result.used_exception_ids)
        report_text = format_report(result, args.fail_on_unused_exceptions)
        sys.stdout.write(report_text)

        if args.report is not None:
            args.report.parent.mkdir(parents=True, exist_ok=True)
            args.report.write_text(report_text, encoding="utf-8")

        if args.json_report is not None:
            args.json_report.parent.mkdir(parents=True, exist_ok=True)
            payload = {
                "files_scanned": result.files_scanned,
                "legacy_extra_files_scanned": result.legacy_extra_files_scanned,
                "packages_scanned": result.packages_scanned,
                "viewmodels_discovered": result.viewmodels_discovered,
                "used_exception_ids": sorted(result.used_exception_ids),
                "unused_exception_ids": unused,
                "violations": [v.to_dict() for v in result.violations],
            }
            args.json_report.write_text(
                json.dumps(payload, indent=2, ensure_ascii=False) + "\n",
                encoding="utf-8",
            )

        if result.violations:
            return EXIT_VIOLATIONS
        if args.fail_on_unused_exceptions and unused:
            return EXIT_VIOLATIONS
        return EXIT_OK
    except AnalyzerError as exc:
        sys.stderr.write(f"[ARCHITECTURE_CHECK_ERROR] {exc}\n")
        return EXIT_ERROR
    except Exception as exc:  # noqa: BLE001
        sys.stderr.write(f"[ARCHITECTURE_CHECK_INTERNAL_ERROR] {type(exc).__name__}: {exc}\n")
        return EXIT_ERROR


if __name__ == "__main__":
    raise SystemExit(main())
