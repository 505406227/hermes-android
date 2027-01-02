"""Guard MainActivity.Root and recursive app/src/main/**/Root*.kt files."""

from __future__ import annotations

import argparse
import bisect
from collections import Counter
import dataclasses
import json
import os
from pathlib import Path
import re
import subprocess

SOURCE = "app/src/main/java/app/hermes/android/MainActivity.kt"
MAX_LINES = 12_564
MILESTONE = 500
FINAL_RANGE = (150, 300)
STATE_TARGET = 9

ROOT_FILE_MAX_LINES = 1000
ROOT_FILE_MAX_COMPOSABLES = 8
ROOT_FILE_MAX_REMEMBERED_STATES = 0

# Only direct dispatch to a screen is exempt. A subject named "page" alone
# does not make a profile lookup or permission check a navigation decision.
ROUTES = {"page": "HermesWorkspace", "pane": "SplitSecondaryPane", "tab": "HomeTab"}

RUNTIME_PKG = "androidx.compose.runtime"
SAVEABLE_PKG = "androidx.compose.runtime.saveable"
SNAPSHOTS_PKG = "androidx.compose.runtime.snapshots"

COMPOSE_COMPOSABLE_PACKAGES = {RUNTIME_PKG: frozenset({"Composable"})}
COMPOSE_REMEMBER_PACKAGES = {
    RUNTIME_PKG: frozenset({"remember"}),
    SAVEABLE_PKG: frozenset({"rememberSaveable", "rememberSerializable"}),
}
COMPOSE_STATE_FACTORY_PACKAGES = {
    RUNTIME_PKG: frozenset({
        "mutableStateOf", "mutableIntStateOf", "mutableLongStateOf", "mutableFloatStateOf",
        "mutableDoubleStateOf", "mutableStateListOf", "mutableStateMapOf", "mutableStateSetOf",
    }),
    SNAPSHOTS_PKG: frozenset({"SnapshotStateList", "SnapshotStateMap", "SnapshotStateSet"}),
}
SCOPE_CALLS = frozenset({"run", "let", "also", "apply", "with", "runCatching"})
EXT_SCOPE_CALLS = SCOPE_CALLS - {"with"}
KOTLIN_TOP_LEVEL_SCOPE_CALLS = frozenset({"run", "with", "runCatching"})
KOTLIN_SCOPE_FQNS = frozenset(f"kotlin.{name}" for name in SCOPE_CALLS)
KOTLIN_EXT_SCOPE_FQNS = frozenset(f"kotlin.{name}" for name in EXT_SCOPE_CALLS)
def _fqns(table: dict[str, frozenset[str]]) -> frozenset[str]:
    return frozenset(f"{p}.{n}" for p, ns in table.items() for n in ns)


COMPOSE_COMPOSABLE_FQNS = _fqns(COMPOSE_COMPOSABLE_PACKAGES)
COMPOSE_REMEMBER_FQNS = _fqns(COMPOSE_REMEMBER_PACKAGES)
COMPOSE_STATE_FACTORY_FQNS = _fqns(COMPOSE_STATE_FACTORY_PACKAGES)

_IDENT_RE = re.compile(r"`[^`\r\n]+`|\w+")
_IDENT_SEG_RE = re.compile(r"^(?:`([^`\r\n]+)`|([A-Za-z_][A-Za-z0-9_]*))$")


@dataclasses.dataclass(frozen=True, slots=True)
class ImportTable:
    explicit: dict[str, set[str]]
    wildcards: set[str]
    file_package: str


@dataclasses.dataclass(frozen=True, slots=True)
class RootFileViolation:
    path: str
    line: int
    kind: str
    message: str


@dataclasses.dataclass(slots=True)
class RootFileResult:
    path: str
    lines: int
    composables: int = 0
    state_sites: int = 0
    violations: list[RootFileViolation] = dataclasses.field(default_factory=list)


@dataclasses.dataclass(slots=True)
class RootScanSummary:
    results: list[RootFileResult]
    total_files: int
    total_lines: int
    total_composables: int
    line_files: int
    composable_files: int
    state_files: int
    syntax_files: int
    failing_files: int
    state_sites: int


def _load_parser_class():
    if __package__:
        from .feature_audit.ui_source import Parser
    else:
        from feature_audit.ui_source import Parser
    return Parser


def _line_index(text: str) -> list[int]:
    return [0, *(m.end() for m in re.finditer("\n", text))]


def _line_number(lines: list[int], offset: int) -> int:
    return 1 if offset < 0 else bisect.bisect_right(lines, offset)


def _unquote(name: str) -> str:
    s = name.strip()
    return s[1:-1] if len(s) >= 2 and s[0] == s[-1] == "`" else s


def _skip_comment(text: str, i: int, n: int) -> int:
    if text.startswith("//", i):
        return n if (nl := text.find("\n", i + 2)) < 0 else nl + 1
    if not text.startswith("/*", i):
        return i
    depth, i = 1, i + 2
    while i < n and depth:
        if text.startswith("/*", i):
            depth, i = depth + 1, i + 2
        elif text.startswith("*/", i):
            depth, i = depth - 1, i + 2
        else:
            i += 1
    return i


def _skip_literal(text: str, i: int, n: int) -> int:
    if (nxt := _skip_comment(text, i, n)) != i:
        return nxt
    if text.startswith('"""', i):
        end = text.find('"""', i + 3)
        if end < 0:
            return n
        i = end + 3
        while i < n and text[i] == '"':
            i += 1
        return i
    quote = text[i]
    if quote not in ('"', "'"):
        return i
    i += 1
    while i < n:
        ch = text[i]
        if ch == "\\":
            i += 2
        elif quote == '"' and text.startswith("${", i):
            depth, i = 1, i + 2
            while i < n and depth:
                if (nxt := _skip_literal(text, i, n)) != i:
                    i = nxt
                else:
                    depth += (text[i] == "{") - (text[i] == "}")
                    i += 1
        elif ch == quote:
            return i + 1
        else:
            i += 1
    return n


def _skip_ws(text: str, i: int, n: int) -> int:
    while i < n:
        if (nxt := _skip_comment(text, i, n)) != i:
            i = nxt
        elif text[i].isspace():
            i += 1
        else:
            break
    return i


def _strip_text(text: str, *, comments_only: bool = False, strip_backticks: bool = False) -> str:
    out: list[str] = []
    i, n = 0, len(text)
    while i < n:
        if (nxt := _skip_comment(text, i, n)) != i:
            out.append(" ")
            i = nxt
        elif text[i] == "`":
            end = text.find("`", i + 1)
            if end >= 0 and "\n" not in text[i:end] and "\r" not in text[i:end]:
                out.append(" " if strip_backticks else text[i : end + 1])
                i = end + 1
            else:
                out.append(text[i])
                i += 1
        elif not comments_only and (nxt := _skip_literal(text, i, n)) != i:
            out.append(" ")
            i = nxt
        else:
            out.append(text[i])
            i += 1
    return "".join(out)


def _read_dotted_ident(text: str, i: int, n: int, *, allow_target_reset: bool = False) -> tuple[list[str], int]:
    parts: list[str] = []
    i = _skip_ws(text, i, n)
    while i < n and (match := _IDENT_RE.match(text, i)):
        parts.append(match.group(0).strip("`"))
        i = _skip_ws(text, match.end(), n)
        if allow_target_reset and i < n and text[i] == ":":
            parts.clear()
            i = _skip_ws(text, i + 1, n)
        elif i < n and text[i] == ".":
            i = _skip_ws(text, i + 1, n)
        else:
            break
    return parts, i


def _function_annotations(source: str, start: int, end: int) -> list[str]:
    """Return annotation names (qualified when written qualified) before `fun`."""
    if start < 0 or end <= start or end > len(source):
        return []
    text, i, n, depth, out = source[start:end], 0, end - start, 0, []
    while i < n:
        if (nxt := _skip_literal(text, i, n)) != i:
            i = nxt
            continue
        ch = text[i]
        if ch in "([<":
            depth, i = depth + 1, i + 1
        elif ch in ")]>":
            depth, i = max(0, depth - 1), i + 1
        elif depth == 0 and ch == "@":
            parts, i = _read_dotted_ident(text, i + 1, n, allow_target_reset=True)
            if parts:
                out.append(".".join(parts))
        elif depth == 0 and (ch in "_`" or ch.isalpha()):
            match = _IDENT_RE.match(text, i)
            if match and match.group(0) == "fun":
                break
            i = match.end() if match else i + 1
        else:
            i += 1
    return out


def build_import_table(nodes: list) -> ImportTable:
    explicit: dict[str, set[str]] = {}
    wildcards: set[str] = set()
    file_package = ""
    for node in nodes:
        if node[0] == "K" and len(node) >= 4:
            file_package = node[3] or ""
        elif node[0] == "U" and len(node) >= 6 and node[3]:
            fq, alias, is_all = node[3], node[4], bool(node[5])
            if is_all:
                wildcards.add(fq)
            else:
                explicit.setdefault(_unquote(alias) if alias else fq.rsplit(".", 1)[-1], set()).add(fq)
    return ImportTable(explicit=explicit, wildcards=wildcards, file_package=file_package)


def _resolves_to(name: str, imports: ImportTable, pkg_members: dict[str, frozenset[str]], fqns: frozenset[str]) -> bool:
    if name in imports.explicit:
        return bool(imports.explicit[name] & fqns)
    if name in pkg_members.get(imports.file_package, ()):
        return True
    return any(pkg in imports.wildcards and name in members for pkg, members in pkg_members.items())


def _normalize_receiver(raw: str) -> str:
    compact = _strip_text(raw, comments_only=True).strip()
    if not compact:
        return ""
    parts: list[str] = []
    for seg in compact.split("."):
        if not (m := _IDENT_SEG_RE.fullmatch(seg.strip())):
            return ""
        parts.append(m.group(1) or m.group(2))
    return ".".join(parts)


def _is_compose_call(
    source: str, callee: str, recv_start: int, recv_end: int, imports: ImportTable,
    pkg_members: dict[str, frozenset[str]], fqns: frozenset[str],
) -> bool:
    name = _unquote(callee)
    if recv_start < 0:
        return _resolves_to(name, imports, pkg_members, fqns)
    receiver = "" if recv_end < recv_start else _normalize_receiver(source[recv_start:recv_end])
    return bool(receiver) and f"{receiver}.{name}" in fqns


def _is_scope_call(source: str, callee: str, recv_start: int, recv_end: int, imports: ImportTable) -> bool:
    name = _unquote(callee)
    explicit = imports.explicit.get(name)
    if recv_start < 0:
        return bool(explicit & KOTLIN_SCOPE_FQNS) if explicit else name in SCOPE_CALLS
    if recv_end < recv_start:
        return False
    receiver = _normalize_receiver(source[recv_start:recv_end])
    if receiver == "kotlin" and name in KOTLIN_TOP_LEVEL_SCOPE_CALLS:
        return True
    if explicit:
        return bool(explicit & KOTLIN_EXT_SCOPE_FQNS)
    return name in EXT_SCOPE_CALLS


def _is_lambda_prefix(prefix: str) -> bool:
    i, n = 0, len(prefix)
    while i < n:
        i = _skip_ws(prefix, i, n)
        if i >= n:
            break
        if prefix[i] == "(":
            i += 1
        elif prefix[i] == "@":
            parts, i = _read_dotted_ident(prefix, i + 1, n)
            if not parts:
                return False
            i = _skip_ws(prefix, i, n)
            if i < n and prefix[i] == "(":
                depth, i = 1, i + 1
                while i < n and depth:
                    if (nxt := _skip_literal(prefix, i, n)) != i:
                        i = nxt
                    else:
                        depth += (prefix[i] == "(") - (prefix[i] == ")")
                        i += 1
                if depth:
                    return False
        elif match := _IDENT_RE.match(prefix, i):
            i = _skip_ws(prefix, match.end(), n)
            if i >= n or prefix[i] != "@":
                return False
            i += 1
        else:
            return False
    return True


def _is_lambda_wrapper(source: str, wrap_start: int, wrap_end: int, b_start: int, b_end: int) -> bool:
    return (
        wrap_start <= b_start
        and b_end <= wrap_end
        and _is_lambda_prefix(source[wrap_start:b_start])
        and not _strip_text(source[b_end:wrap_end], comments_only=True).strip(" \t\r\n)")
    )


def _direct_arg_lambda(source: str, args: list | tuple, b_start: int, b_end: int) -> bool:
    return any(
        (a_start == b_start and a_end == b_end) or _is_lambda_wrapper(source, a_start, a_end, b_start, b_end)
        for _, a_start, a_end, *_ in args
    )


def _opaque_spans(
    source: str, rc_start: int, rc_end: int, rc_args: list | tuple,
    lambdas: list[tuple[int, int]], functions: list[tuple[int, int]],
    scope_calls: list[tuple[int, int, list | tuple]],
    invoke_calls: list[tuple[int, int]] | tuple[tuple[int, int], ...] = (),
) -> list[tuple[int, int]]:
    # Local/anonymous functions always defer execution; lambdas are transparent only when passed
    # directly to `remember*` or to a scope call whose own enclosing context is transparent, or
    # when immediately invoked (`{ ... }()`, `({ ... })()`, `{ ... }.invoke()`, `({ ... }).invoke()`).
    opaque = [(s, e) for s, e in functions if rc_start < s and e <= rc_end]
    scopes = [(s, e, a) for s, e, a in scope_calls if rc_start < s and e <= rc_end]
    invokes = [(s, e) for s, e in invoke_calls if rc_start < s and e <= rc_end]
    inner_bs = sorted((p for p in lambdas if rc_start < p[0] and p[1] <= rc_end), key=lambda p: (p[0], -p[1]))
    for bs, be in inner_bs:
        if any(os < bs and be <= oe for os, oe in opaque) or not (
            _direct_arg_lambda(source, rc_args, bs, be)
            or any(_is_lambda_wrapper(source, ws, we, bs, be) for ws, we in invokes)
            or any(
                not any(os < cs and ce <= oe for os, oe in opaque) and _direct_arg_lambda(source, ca, bs, be)
                for cs, ce, ca in scopes
            )
        ):
            opaque.append((bs, be))
    return opaque


def _count_composables(nodes: list, source: str, imports: ImportTable) -> int:
    count = 0
    for node in nodes:
        if node[0] != "F" or len(node) <= 6 or not node[6]:
            continue
        raw = _function_annotations(source, node[1], node[2])
        names = raw if len(raw) == len(node[6]) else node[6]
        count += any(
            (name in COMPOSE_COMPOSABLE_FQNS) if "." in name
            else _resolves_to(name, imports, COMPOSE_COMPOSABLE_PACKAGES, COMPOSE_COMPOSABLE_FQNS)
            for name in names
        )
    return count


def _find_remember_state_violations(
    nodes: list, source: str, rel_path: str, line_starts: list[int], imports: ImportTable,
) -> list[RootFileViolation]:
    remember_calls, state_calls, scope_calls, invoke_calls, lambdas, functions, delegated_vars = (
        [], [], [], [], [], [], [],
    )
    for node in nodes:
        kind = node[0]
        if kind == "C":
            cs, ce, callee, rs, re_ = node[1:6]
            args = node[6] if len(node) > 6 else ()
            if _is_compose_call(source, callee, rs, re_, imports, COMPOSE_REMEMBER_PACKAGES, COMPOSE_REMEMBER_FQNS):
                remember_calls.append((rs if rs >= 0 else cs, cs, ce, callee, args))
            if _is_compose_call(
                source, callee, rs, re_, imports, COMPOSE_STATE_FACTORY_PACKAGES, COMPOSE_STATE_FACTORY_FQNS,
            ):
                state_calls.append((cs, ce, callee))
            if _is_scope_call(source, callee, rs, re_, imports):
                scope_calls.append((cs, ce, args))
            if rs < 0 and "{" in callee:
                invoke_calls.append((cs, cs + len(callee)))
            elif rs >= 0 and re_ >= rs and _unquote(callee) == "invoke":
                invoke_calls.append((rs, re_))
        elif kind == "B":
            lambdas.append((node[1], node[2]))
        elif kind == "F":
            functions.append((node[1], node[2]))
        elif kind == "D" and node[1] >= 0 and node[5] > node[1] and node[6] > node[5]:
            hdr = _strip_text(source[node[1] : node[5]], strip_backticks=True)
            if re.search(r"\bvar\b", hdr) and re.search(r"\bby\s*$", hdr):
                delegated_vars.append((node[5], node[6]))

    flagged: dict[tuple[int, int], RootFileViolation] = {}
    for eff, rs, re_, r_name, r_args in remember_calls:
        key = (rs, re_)
        nested = [(ss, se, sn) for ss, se, sn in state_calls if rs < ss and se <= re_]
        if nested:
            opaque = _opaque_spans(source, rs, re_, r_args, lambdas, functions, scope_calls, invoke_calls)
            hit = next((sn for ss, se, sn in nested if not any(os < ss and se <= oe for os, oe in opaque)), None)
            if hit is not None:
                flagged[key] = RootFileViolation(
                    rel_path, _line_number(line_starts, eff), "state", f"{_unquote(r_name)} encloses {_unquote(hit)}",
                )
                continue
        if any(
            ist <= eff < iend and (eff == ist or all(c.isspace() or c == "(" for c in _strip_text(source[ist:eff])))
            for ist, iend in delegated_vars
        ):
            flagged[key] = RootFileViolation(
                rel_path, _line_number(line_starts, eff), "state", f"var ... by {_unquote(r_name)}",
            )
    return sorted(flagged.values(), key=lambda v: (v.line, v.message))


def normalize_text(text: str) -> str:
    return text.removeprefix("\ufeff").replace("\r\n", "\n").replace("\r", "\n")


def read_normalized_text(path: Path) -> str:
    return normalize_text(path.read_text(encoding="utf-8-sig"))


def discover_root_files(repo: Path) -> list[Path]:
    root_dir = repo / "app" / "src" / "main"
    return sorted(p for p in root_dir.rglob("Root*.kt") if p.is_file()) if root_dir.is_dir() else []


def analyze_root_file(nodes: list, source: str, rel_path: str) -> RootFileResult:
    line_count, line_starts = len(source.splitlines()), _line_index(source)
    result = RootFileResult(path=rel_path, lines=line_count)
    if line_count > ROOT_FILE_MAX_LINES:
        result.violations.append(
            RootFileViolation(rel_path, 1, "line", f"{line_count} lines exceeds limit {ROOT_FILE_MAX_LINES}"),
        )
    if errors := [node for node in nodes if node[0] == "!"]:
        result.violations.extend(
            RootFileViolation(
                rel_path, _line_number(line_starts, err[1]), "syntax",
                f"Kotlin syntax error: {err[3] if len(err) > 3 else 'syntax error'}",
            )
            for err in errors
        )
        return result
    imports = build_import_table(nodes)
    result.composables = _count_composables(nodes, source, imports)
    if result.composables > ROOT_FILE_MAX_COMPOSABLES:
        result.violations.append(
            RootFileViolation(
                rel_path, 1, "composable",
                f"{result.composables} @Composable functions exceeds limit {ROOT_FILE_MAX_COMPOSABLES}",
            ),
        )
    state_violations = _find_remember_state_violations(nodes, source, rel_path, line_starts, imports)
    result.state_sites = len(state_violations)
    result.violations.extend(state_violations)
    return result


def check_root_files(repo: Path, parser=None) -> RootScanSummary:
    results: list[RootFileResult] = []
    for path in discover_root_files(repo):
        rel_path, text = path.relative_to(repo).as_posix(), read_normalized_text(path)
        if parser is not None:
            results.append(analyze_root_file(json.loads(parser.parse(text)), text, rel_path))
        else:
            count = len(text.splitlines())
            res = RootFileResult(path=rel_path, lines=count)
            if count > ROOT_FILE_MAX_LINES:
                res.violations.append(
                    RootFileViolation(rel_path, 1, "line", f"{count} lines exceeds limit {ROOT_FILE_MAX_LINES}"),
                )
            results.append(res)
    kinds = Counter(k for r in results for k in {v.kind for v in r.violations})
    return RootScanSummary(
        results=results, total_files=len(results), total_lines=sum(r.lines for r in results),
        total_composables=sum(r.composables for r in results), line_files=kinds["line"],
        composable_files=kinds["composable"], state_files=kinds["state"],
        syntax_files=kinds["syntax"], failing_files=sum(1 for r in results if r.violations),
        state_sites=sum(r.state_sites for r in results),
    )


def format_root_summary(summary: RootScanSummary, structural: bool) -> str:
    if not structural:
        return (
            f"Root*.kt: {summary.total_files} files, {summary.total_lines} lines, "
            f"{summary.failing_files} failing files (line limit: {ROOT_FILE_MAX_LINES})."
        )
    parts = f"{summary.line_files} line / {summary.composable_files} composable / {summary.state_files} state"
    if summary.syntax_files:
        parts += f" / {summary.syntax_files} syntax"
    return (
        f"Root*.kt: {summary.total_files} files, {summary.total_lines} lines, "
        f"{summary.total_composables} @Composable, {parts} = {summary.failing_files} files, "
        f"{summary.state_sites} state sites."
    )


def structure(parser, source):
    nodes = json.loads(parser.parse(source))
    (root,) = [n for n in nodes if n[0] == "F" and n[3] == "Root"]
    counts = Counter()
    for kind, start, end, *args in nodes:
        if not root[1] <= start < root[2]:
            continue
        if kind == "D":
            name, _, init, stop, _ = args
            if init >= 0:
                hdr = _strip_text(source[start:init], strip_backticks=True)
                if re.search(r"\bvar\b", hdr) and re.search(r"\bby\s*$", hdr):
                    if re.match(r"(?:\w+\.)*remember\w*\b", source[init:stop]):
                        counts["state", name] += 1
        elif kind == "I":
            counts["if", " ".join(source[args[0] : args[1]].split())] += 1
        elif kind == "W":
            subject, labels, body = args
            route = ROUTES.get(subject)
            if (
                route and labels and all(re.fullmatch(rf"(?:is\s+)?{route}\.\w+", label) for label in labels)
                and re.match(
                    r"(?:\w+\.)*(?:\w+(?:Screen|Pane|Workspace|Content)|SaveableStateProvider)\s*[({]",
                    source[body:end],
                )
            ):
                continue
            counts["when", (subject, tuple(labels))] += 1
    return counts


def _check_structure_with_parser(parser, current, previous, target):
    now, before = structure(parser, current), structure(parser, previous)
    totals = Counter()
    for (kind, _), count in now.items():
        totals[kind] += count
    print(f"Root: {dict(totals)}. Target: <={STATE_TARGET} remembered vars, no business branches.")
    for kind, key in list(added := now - before)[:10]:
        print(f"New Root {kind}: {str(key)[:120]}")
    if added or totals["state"] > 63 or totals["if"] > 902:
        raise SystemExit("Move new state and decisions to a StateHolder or ViewModel.")
    if target and (totals["state"] > STATE_TARGET or totals["if"] or totals["when"]):
        raise SystemExit("Root still owns excess state or non-routing branches.")


def check_structure(current, previous, target, parser=None):
    if parser is not None:
        return _check_structure_with_parser(parser, current, previous, target)
    with _load_parser_class()() as owned_parser:
        _check_structure_with_parser(owned_parser, current, previous, target)


def root_lines(source: str) -> int:
    lines = source.splitlines()
    starts = [i for i, line in enumerate(lines) if re.match(r"^internal fun Root\s*\(", line)]
    if len(starts) != 1:
        raise ValueError("Expected one internal fun Root in MainActivity.kt. Check its location.")
    line_starts = _line_index(source)
    i, n = line_starts[starts[0]], len(source)
    paren_depth = 0
    saw_paren = False
    brace_depth = 0
    while i < n:
        if source[i] == "`":
            end = source.find("`", i + 1)
            if end >= 0 and "\n" not in source[i:end] and "\r" not in source[i:end]:
                i = end + 1
                continue
        if (nxt := _skip_literal(source, i, n)) != i:
            i = nxt
            continue
        ch = source[i]
        if brace_depth == 0:
            if ch == "(":
                paren_depth += 1
                saw_paren = True
            elif ch == ")" and paren_depth > 0:
                paren_depth -= 1
            elif ch == "{" and saw_paren and paren_depth == 0:
                brace_depth = 1
        elif ch == "{":
            brace_depth += 1
        elif ch == "}":
            brace_depth -= 1
            if brace_depth == 0:
                return _line_number(line_starts, i) - starts[0]
        i += 1
    raise ValueError("Could not find Root's top-level closing brace.")


def main(argv: list[str] | None = None) -> None:
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--structure", action="store_true", help="Check state and branches with Kotlin PSI")
    cli.add_argument("--target", action="store_true", help="Require the complete milestone")
    cli.add_argument("--repo", default=".", help="Repository root to check (defaults to current directory)")
    options = cli.parse_args(argv)
    repo = Path(options.repo).resolve()
    source = read_normalized_text(repo / SOURCE)
    current = root_lines(source)
    base = os.environ.get("ROOT_BASE", "")
    if base and base != "0" * 40:
        if not re.fullmatch(r"[0-9a-f]{40}", base):
            raise SystemExit("Invalid ROOT_BASE commit.")
    else:
        base = "HEAD^" if os.environ.get("GITHUB_ACTIONS") == "true" else "HEAD"
    previous = normalize_text(
        subprocess.check_output(["git", "show", f"{base}:{SOURCE}"], cwd=repo).decode("utf-8-sig"),
    )
    limit = min(MAX_LINES, root_lines(previous))
    progress = (
        f"Root: {current} lines, limit: {limit}. Remove {max(0, current - MILESTONE)} to reach {MILESTONE}. "
        f"Final goal: {FINAL_RANGE[0]}-{FINAL_RANGE[1]} lines."
    )
    print(progress)
    failures = (
        [f"Root exceeds its limit by {current - limit} lines. Extract a responsibility."] if current > limit else []
    )
    structural = bool(options.structure or options.target)
    if structural:
        with _load_parser_class()() as parser:
            try:
                _check_structure_with_parser(parser, source, previous, options.target)
            except SystemExit as exc:
                failures.append(str(exc))
            root_summary = check_root_files(repo, parser=parser)
    else:
        root_summary = check_root_files(repo, parser=None)
    for file_result in root_summary.results:
        for v in file_result.violations:
            print(f"{v.path}:{v.line}: {v.message}")
    summary_line = format_root_summary(root_summary, structural=structural)
    print(summary_line)
    if os.environ.get("GITHUB_STEP_SUMMARY") and not options.structure:
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
            print(progress, file=summary)
            print(summary_line, file=summary)
    if root_summary.failing_files:
        failures.append(f"Root*.kt violates structural limits ({summary_line}).")
    if options.target and current > MILESTONE:
        failures.append(f"Root has not reached {MILESTONE} lines.")
    if failures:
        raise SystemExit("\n".join(failures))


if __name__ == "__main__":
    main()
