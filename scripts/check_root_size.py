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

COMPOSE_RUNTIME_PKG = "androidx.compose.runtime"
COMPOSE_SAVEABLE_PKG = "androidx.compose.runtime.saveable"
COMPOSE_SNAPSHOTS_PKG = "androidx.compose.runtime.snapshots"

COMPOSE_COMPOSABLE_PACKAGES = {
    COMPOSE_RUNTIME_PKG: frozenset({"Composable"}),
}
COMPOSE_REMEMBER_PACKAGES = {
    COMPOSE_RUNTIME_PKG: frozenset({"remember"}),
    COMPOSE_SAVEABLE_PKG: frozenset({"rememberSaveable", "rememberSerializable"}),
}
COMPOSE_STATE_FACTORY_PACKAGES = {
    COMPOSE_RUNTIME_PKG: frozenset(
        {
            "mutableStateOf",
            "mutableIntStateOf",
            "mutableLongStateOf",
            "mutableFloatStateOf",
            "mutableDoubleStateOf",
            "mutableStateListOf",
            "mutableStateMapOf",
            "mutableStateSetOf",
        }
    ),
    COMPOSE_SNAPSHOTS_PKG: frozenset(
        {
            "SnapshotStateList",
            "SnapshotStateMap",
            "SnapshotStateSet",
        }
    ),
}

COMPOSE_COMPOSABLE_FQNS = frozenset(
    f"{pkg}.{name}"
    for pkg, names in COMPOSE_COMPOSABLE_PACKAGES.items()
    for name in names
)
COMPOSE_REMEMBER_FQNS = frozenset(
    f"{pkg}.{name}"
    for pkg, names in COMPOSE_REMEMBER_PACKAGES.items()
    for name in names
)
COMPOSE_STATE_FACTORY_FQNS = frozenset(
    f"{pkg}.{name}"
    for pkg, names in COMPOSE_STATE_FACTORY_PACKAGES.items()
    for name in names
)

_IDENT_RE = re.compile(r"`[^`]+`|\w+")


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
    if offset < 0:
        return 1
    return bisect.bisect_right(lines, offset)


def _skip_comment(text: str, i: int, n: int) -> int:
    if text.startswith("//", i):
        nl = text.find("\n", i + 2)
        return n if nl < 0 else nl + 1
    if text.startswith("/*", i):
        depth = 1
        i += 2
        while i < n and depth > 0:
            if text.startswith("/*", i):
                depth += 1
                i += 2
            elif text.startswith("*/", i):
                depth -= 1
                i += 2
            else:
                i += 1
        return i
    return i


def _skip_string_or_char(text: str, i: int, n: int) -> int:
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
            i += 2
            depth = 1
            while i < n and depth > 0:
                nxt = _skip_comment(text, i, n)
                if nxt != i:
                    i = nxt
                    continue
                nxt = _skip_string_or_char(text, i, n)
                if nxt != i:
                    i = nxt
                    continue
                if text[i] == "{":
                    depth += 1
                elif text[i] == "}":
                    depth -= 1
                i += 1
        elif ch == quote:
            return i + 1
        else:
            i += 1
    return n


def _skip_ws_and_comments(text: str, i: int, n: int) -> int:
    while i < n:
        nxt = _skip_comment(text, i, n)
        if nxt != i:
            i = nxt
        elif text[i].isspace():
            i += 1
        else:
            break
    return i


def _strip_comments_and_strings(text: str, *, strip_backticks: bool = False) -> str:
    out: list[str] = []
    i = 0
    n = len(text)
    while i < n:
        nxt = _skip_comment(text, i, n)
        if nxt != i:
            out.append(" ")
            i = nxt
            continue
        if strip_backticks and text[i] == "`":
            end = text.find("`", i + 1)
            if end >= 0 and "\n" not in text[i:end] and "\r" not in text[i:end]:
                out.append(" ")
                i = end + 1
                continue
        nxt = _skip_string_or_char(text, i, n)
        if nxt != i:
            out.append(" ")
            i = nxt
            continue
        out.append(text[i])
        i += 1
    return "".join(out)


def _function_annotations(source: str, start: int, end: int) -> list[str]:
    """Return annotation names (qualified when written qualified) before `fun`."""
    if start < 0 or end <= start or end > len(source):
        return []
    text = source[start:end]
    n = len(text)
    i = 0
    depth = 0
    annotations: list[str] = []
    while i < n:
        nxt = _skip_comment(text, i, n)
        if nxt != i:
            i = nxt
            continue
        nxt = _skip_string_or_char(text, i, n)
        if nxt != i:
            i = nxt
            continue
        ch = text[i]
        if ch in "([<":
            depth += 1
            i += 1
        elif ch in ")]>":
            depth = max(0, depth - 1)
            i += 1
        elif depth == 0 and ch == "@":
            i = _skip_ws_and_comments(text, i + 1, n)
            parts: list[str] = []
            while i < n:
                match = _IDENT_RE.match(text, i)
                if not match:
                    break
                parts.append(match.group(0).strip("`"))
                i = match.end()
                saved = i
                i = _skip_ws_and_comments(text, i, n)
                if i < n and text[i] == ":":
                    parts.clear()
                    i = _skip_ws_and_comments(text, i + 1, n)
                    continue
                if i < n and text[i] == ".":
                    i = _skip_ws_and_comments(text, i + 1, n)
                    continue
                i = saved
                break
            if parts:
                annotations.append(".".join(parts))
        elif depth == 0 and (ch == "_" or ch == "`" or ch.isalpha()):
            match = _IDENT_RE.match(text, i)
            if not match:
                i += 1
                continue
            if match.group(0) == "fun":
                break
            i = match.end()
        else:
            i += 1
    return annotations


def build_import_table(nodes: list) -> ImportTable:
    explicit: dict[str, set[str]] = {}
    wildcards: set[str] = set()
    file_package = ""
    for node in nodes:
        kind = node[0]
        if kind == "K" and len(node) >= 4:
            file_package = node[3] or ""
        elif kind == "U" and len(node) >= 6:
            fq_name = node[3] or ""
            alias = node[4]
            is_all_under = bool(node[5])
            if not fq_name:
                continue
            if is_all_under:
                wildcards.add(fq_name)
            else:
                local_name = _strip_identifier_backticks(alias) if alias else fq_name.rsplit(".", 1)[-1]
                explicit.setdefault(local_name, set()).add(fq_name)
    return ImportTable(explicit=explicit, wildcards=wildcards, file_package=file_package)


def _resolves_to(
    name: str,
    imports: ImportTable,
    package_members: dict[str, frozenset[str]],
    target_fqns: frozenset[str],
) -> bool:
    if name in imports.explicit:
        return bool(imports.explicit[name] & target_fqns)
    if imports.file_package in package_members and name in package_members[imports.file_package]:
        return True
    return any(pkg in imports.wildcards and name in members for pkg, members in package_members.items())


def _is_compose_annotation(raw_name: str, imports: ImportTable) -> bool:
    if "." in raw_name:
        return raw_name in COMPOSE_COMPOSABLE_FQNS
    return _resolves_to(raw_name, imports, COMPOSE_COMPOSABLE_PACKAGES, COMPOSE_COMPOSABLE_FQNS)


_IDENT_SEGMENT_RE = re.compile(r"^(?:`([^`\r\n]+)`|([A-Za-z_][A-Za-z0-9_]*))$")


def _strip_identifier_backticks(name: str) -> str:
    stripped = name.strip()
    if len(stripped) >= 2 and stripped[0] == "`" and stripped[-1] == "`":
        return stripped[1:-1]
    return stripped


def _normalize_receiver(raw: str) -> str:
    out: list[str] = []
    i, n = 0, len(raw)
    while i < n:
        after_comment = _skip_comment(raw, i, n)
        if after_comment != i:
            out.append(" ")
            i = after_comment
            continue
        if raw[i] == "`":
            end = raw.find("`", i + 1)
            if end < 0 or "\n" in raw[i:end] or "\r" in raw[i:end]:
                return ""
            out.append(raw[i : end + 1])
            i = end + 1
            continue
        out.append(raw[i])
        i += 1
    compact = "".join(out).strip()
    if not compact:
        return ""
    parts: list[str] = []
    for segment in compact.split("."):
        match = _IDENT_SEGMENT_RE.fullmatch(segment.strip())
        if not match:
            return ""
        parts.append(match.group(1) if match.group(1) is not None else match.group(2))
    return ".".join(parts)


def _is_compose_call(
    source: str,
    callee: str,
    recv_start: int,
    recv_end: int,
    imports: ImportTable,
    package_members: dict[str, frozenset[str]],
    target_fqns: frozenset[str],
) -> bool:
    clean_callee = _strip_identifier_backticks(callee)
    if recv_start >= 0 and recv_end >= recv_start:
        receiver = _normalize_receiver(source[recv_start:recv_end])
        return bool(receiver) and f"{receiver}.{clean_callee}" in target_fqns
    if recv_start >= 0:
        return False
    return _resolves_to(clean_callee, imports, package_members, target_fqns)


def _is_var_delegated_property(source: str, prop_start: int, init_start: int) -> bool:
    if prop_start < 0 or init_start <= prop_start:
        return False
    cleaned = _strip_comments_and_strings(source[prop_start:init_start], strip_backticks=True)
    return bool(re.search(r"\bvar\b", cleaned) and re.search(r"\bby\s*$", cleaned))


def _delegate_starts_at_call(source: str, init_start: int, call_eff_start: int) -> bool:
    if init_start < 0 or call_eff_start < init_start:
        return False
    if call_eff_start == init_start:
        return True
    prefix = _strip_comments_and_strings(source[init_start:call_eff_start])
    return all(ch.isspace() or ch == "(" for ch in prefix)


def _count_composables(nodes: list, source: str, imports: ImportTable) -> int:
    count = 0
    for node in nodes:
        if node[0] != "F":
            continue
        start, end = node[1], node[2]
        short_annotations = node[6] if len(node) > 6 else ()
        if not short_annotations:
            continue
        raw_annotations = _function_annotations(source, start, end)
        candidates = raw_annotations if len(raw_annotations) == len(short_annotations) else short_annotations
        if any(_is_compose_annotation(name, imports) for name in candidates):
            count += 1
    return count


def _find_remember_state_violations(
    nodes: list,
    source: str,
    rel_path: str,
    line_starts: list[int],
    imports: ImportTable,
) -> list[RootFileViolation]:
    remember_calls: list[tuple[int, int, int, str]] = []
    state_calls: list[tuple[int, int, str]] = []
    delegated_vars: list[tuple[int, int]] = []

    for node in nodes:
        kind = node[0]
        if kind == "C":
            c_start, c_end, callee, recv_start, recv_end = node[1], node[2], node[3], node[4], node[5]
            if _is_compose_call(
                source,
                callee,
                recv_start,
                recv_end,
                imports,
                COMPOSE_REMEMBER_PACKAGES,
                COMPOSE_REMEMBER_FQNS,
            ):
                eff_start = recv_start if recv_start >= 0 else c_start
                remember_calls.append((eff_start, c_start, c_end, callee))
            if _is_compose_call(
                source,
                callee,
                recv_start,
                recv_end,
                imports,
                COMPOSE_STATE_FACTORY_PACKAGES,
                COMPOSE_STATE_FACTORY_FQNS,
            ):
                state_calls.append((c_start, c_end, callee))
        elif kind == "D":
            d_start = node[1]
            init_start, init_stop = node[5], node[6]
            if init_start >= 0 and init_stop > init_start and _is_var_delegated_property(source, d_start, init_start):
                delegated_vars.append((init_start, init_stop))

    flagged: dict[tuple[int, int], RootFileViolation] = {}

    for eff_start, rc_start, rc_end, r_name in remember_calls:
        key = (rc_start, rc_end)
        for sc_start, sc_end, s_name in state_calls:
            if rc_start < sc_start and sc_end <= rc_end:
                line = _line_number(line_starts, eff_start)
                flagged[key] = RootFileViolation(
                    path=rel_path,
                    line=line,
                    kind="state",
                    message=f"{_strip_identifier_backticks(r_name)} encloses {_strip_identifier_backticks(s_name)}",
                )
                break

    for eff_start, rc_start, rc_end, r_name in remember_calls:
        key = (rc_start, rc_end)
        if key in flagged:
            continue
        for init_start, init_stop in delegated_vars:
            if init_start <= eff_start < init_stop and _delegate_starts_at_call(source, init_start, eff_start):
                line = _line_number(line_starts, eff_start)
                flagged[key] = RootFileViolation(
                    path=rel_path,
                    line=line,
                    kind="state",
                    message=f"var ... by {_strip_identifier_backticks(r_name)}",
                )
                break

    return sorted(flagged.values(), key=lambda v: (v.line, v.message))


def read_normalized_text(path: Path) -> str:
    return path.read_text(encoding="utf-8-sig").replace("\r\n", "\n").replace("\r", "\n")


def discover_root_files(repo: Path) -> list[Path]:
    root_dir = repo / "app" / "src" / "main"
    if not root_dir.is_dir():
        return []
    return sorted(p for p in root_dir.rglob("Root*.kt") if p.is_file())


def analyze_root_file(nodes: list, source: str, rel_path: str) -> RootFileResult:
    line_count = len(source.splitlines())
    line_starts = _line_index(source)
    result = RootFileResult(path=rel_path, lines=line_count)

    if line_count > ROOT_FILE_MAX_LINES:
        result.violations.append(
            RootFileViolation(
                path=rel_path,
                line=1,
                kind="line",
                message=f"{line_count} lines exceeds limit {ROOT_FILE_MAX_LINES}",
            )
        )

    errors = [node for node in nodes if node[0] == "!"]
    if errors:
        for err in errors:
            err_line = _line_number(line_starts, err[1])
            err_desc = err[3] if len(err) > 3 else "syntax error"
            result.violations.append(
                RootFileViolation(
                    path=rel_path,
                    line=err_line,
                    kind="syntax",
                    message=f"Kotlin syntax error: {err_desc}",
                )
            )
        return result

    imports = build_import_table(nodes)
    result.composables = _count_composables(nodes, source, imports)
    if result.composables > ROOT_FILE_MAX_COMPOSABLES:
        result.violations.append(
            RootFileViolation(
                path=rel_path,
                line=1,
                kind="composable",
                message=f"{result.composables} @Composable functions exceeds limit {ROOT_FILE_MAX_COMPOSABLES}",
            )
        )

    state_violations = _find_remember_state_violations(nodes, source, rel_path, line_starts, imports)
    result.state_sites = len(state_violations)
    result.violations.extend(state_violations)
    return result


def check_root_files(repo: Path, parser=None) -> RootScanSummary:
    results: list[RootFileResult] = []
    for path in discover_root_files(repo):
        rel_path = path.relative_to(repo).as_posix()
        text = read_normalized_text(path)
        if parser is None:
            line_count = len(text.splitlines())
            result = RootFileResult(path=rel_path, lines=line_count)
            if line_count > ROOT_FILE_MAX_LINES:
                result.violations.append(
                    RootFileViolation(
                        path=rel_path,
                        line=1,
                        kind="line",
                        message=f"{line_count} lines exceeds limit {ROOT_FILE_MAX_LINES}",
                    )
                )
        else:
            nodes = json.loads(parser.parse(text))
            result = analyze_root_file(nodes, text, rel_path)
        results.append(result)

    line_files = sum(1 for r in results if any(v.kind == "line" for v in r.violations))
    composable_files = sum(1 for r in results if any(v.kind == "composable" for v in r.violations))
    state_files = sum(1 for r in results if any(v.kind == "state" for v in r.violations))
    syntax_files = sum(1 for r in results if any(v.kind == "syntax" for v in r.violations))
    failing_files = sum(1 for r in results if r.violations)
    state_sites = sum(r.state_sites for r in results)

    return RootScanSummary(
        results=results,
        total_files=len(results),
        total_lines=sum(r.lines for r in results),
        total_composables=sum(r.composables for r in results),
        line_files=line_files,
        composable_files=composable_files,
        state_files=state_files,
        syntax_files=syntax_files,
        failing_files=failing_files,
        state_sites=state_sites,
    )


def format_root_summary(summary: RootScanSummary, structural: bool) -> str:
    if not structural:
        return (
            f"Root*.kt: {summary.total_files} files, {summary.total_lines} lines, "
            f"{summary.failing_files} failing files (line limit: {ROOT_FILE_MAX_LINES})."
        )
    parts = (
        f"{summary.line_files} line / {summary.composable_files} composable / "
        f"{summary.state_files} state"
    )
    if summary.syntax_files:
        parts += f" / {summary.syntax_files} syntax"
    return (
        f"Root*.kt: {summary.total_files} files, {summary.total_lines} lines, "
        f"{summary.total_composables} @Composable, {parts} = {summary.failing_files} files, "
        f"{summary.state_sites} state sites."
    )


def structure(parser, source):
    nodes = json.loads(parser.parse(source))
    root, = [n for n in nodes if n[0] == "F" and n[3] == "Root"]
    counts = Counter()
    for kind, start, end, *args in nodes:
        if not root[1] <= start < root[2]:
            continue
        if kind == "D":
            name, _, init, stop, _ = args
            if init >= 0 and re.search(r"\bvar\b.*\bby\s*$", source[start:init], re.S):
                if re.match(r"(?:\w+\.)*remember\w*\b", source[init:stop]):
                    counts["state", name] += 1
        elif kind == "I":
            counts["if", " ".join(source[args[0]:args[1]].split())] += 1
        elif kind == "W":
            subject, labels, body = args
            route = ROUTES.get(subject)
            if route and labels and all(
                re.fullmatch(rf"(?:is\s+)?{route}\.\w+", label) for label in labels
            ) and re.match(
                r"(?:\w+\.)*(?:\w+(?:Screen|Pane|Workspace|Content)|SaveableStateProvider)\s*[({]",
                source[body:end],
            ):
                continue
            counts["when", (subject, tuple(labels))] += 1
    return counts


def _check_structure_with_parser(parser, current, previous, target):
    now = structure(parser, current)
    before = structure(parser, previous)
    totals = Counter()
    for (kind, _), count in now.items():
        totals[kind] += count
    print(f"Root: {dict(totals)}. Target: <={STATE_TARGET} remembered vars, no business branches.")
    added = now - before
    for kind, key in list(added)[:10]:
        print(f"New Root {kind}: {str(key)[:120]}")
    if added or totals["state"] > 63 or totals["if"] > 902:
        raise SystemExit("Move new state and decisions to a StateHolder or ViewModel.")
    if target and (totals["state"] > STATE_TARGET or totals["if"] or totals["when"]):
        raise SystemExit("Root still owns excess state or non-routing branches.")


def check_structure(current, previous, target, parser=None):
    if parser is not None:
        _check_structure_with_parser(parser, current, previous, target)
        return
    parser_cls = _load_parser_class()
    with parser_cls() as owned_parser:
        _check_structure_with_parser(owned_parser, current, previous, target)


def root_lines(source: str) -> int:
    lines = source.splitlines()
    starts = [i for i, line in enumerate(lines) if re.match(r"^internal fun Root\s*\(", line)]
    if len(starts) != 1:
        raise ValueError("Expected one internal fun Root in MainActivity.kt. Check its location.")
    start = starts[0]
    # Nested blocks are indented. Include the declaration and closing brace.
    for i in range(start + 1, len(lines)):
        if lines[i].rstrip() == "}":
            return i - start + 1
    raise ValueError("Could not find Root's top-level closing brace.")


def main(argv: list[str] | None = None) -> None:
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--structure", action="store_true", help="Check state and branches with Kotlin PSI")
    cli.add_argument("--target", action="store_true", help="Require the complete milestone")
    cli.add_argument("--repo", default=".", help="Repository root to check (defaults to current directory)")
    options = cli.parse_args(argv)
    repo = Path(options.repo).resolve()
    source = (repo / SOURCE).read_text(encoding="utf-8")
    current = root_lines(source)
    base = os.environ.get("ROOT_BASE", "")
    if base and base != "0" * 40:
        if not re.fullmatch(r"[0-9a-f]{40}", base):
            raise SystemExit("Invalid ROOT_BASE commit.")
    elif os.environ.get("GITHUB_ACTIONS") == "true":
        base = "HEAD^"
    else:
        base = "HEAD"
    previous = subprocess.check_output(["git", "show", f"{base}:{SOURCE}"], cwd=repo).decode("utf-8")
    limit = min(MAX_LINES, root_lines(previous))
    progress = (
        f"Root: {current} lines, limit: {limit}. "
        f"Remove {max(0, current - MILESTONE)} to reach {MILESTONE}. "
        f"Final goal: {FINAL_RANGE[0]}-{FINAL_RANGE[1]} lines."
    )
    print(progress)

    failures: list[str] = []
    if current > limit:
        failures.append(f"Root exceeds its limit by {current - limit} lines. Extract a responsibility.")

    structural = bool(options.structure or options.target)
    if structural:
        parser_cls = _load_parser_class()
        with parser_cls() as parser:
            try:
                _check_structure_with_parser(parser, source, previous, options.target)
            except SystemExit as exc:
                failures.append(str(exc))
            root_summary = check_root_files(repo, parser=parser)
    else:
        root_summary = check_root_files(repo, parser=None)

    for file_result in root_summary.results:
        for violation in file_result.violations:
            print(f"{violation.path}:{violation.line}: {violation.message}")
    summary_line = format_root_summary(root_summary, structural=structural)
    print(summary_line)

    if os.environ.get("GITHUB_STEP_SUMMARY") and not options.structure:
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
            print(progress, file=summary)
            print(summary_line, file=summary)

    if root_summary.failing_files:
        failures.append(
            f"Root*.kt violates structural limits ({summary_line})."
        )
    if options.target and current > MILESTONE:
        failures.append(f"Root has not reached {MILESTONE} lines.")
    if failures:
        raise SystemExit("\n".join(failures))


if __name__ == "__main__":
    main()
