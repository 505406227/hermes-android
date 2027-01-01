"""Guard Root on each change. Run with --target to verify the 500-line milestone."""

import argparse
from collections import Counter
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

# Only direct dispatch to a screen is exempt. A subject named "page" alone
# does not make a profile lookup or permission check a navigation decision.
ROUTES = {"page": "HermesWorkspace", "pane": "SplitSecondaryPane", "tab": "HomeTab"}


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


def check_structure(current, previous, target):
    from feature_audit.ui_source import Parser

    with Parser() as parser:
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


def main() -> None:
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--structure", action="store_true", help="Check state and branches with Kotlin PSI")
    cli.add_argument("--target", action="store_true", help="Require the complete milestone")
    options = cli.parse_args()
    source = Path(SOURCE).read_text(encoding="utf-8")
    current = root_lines(source)
    base = os.environ.get("ROOT_BASE", "")
    if base and base != "0" * 40:
        if not re.fullmatch(r"[0-9a-f]{40}", base):
            raise SystemExit("Invalid ROOT_BASE commit.")
    elif os.environ.get("GITHUB_ACTIONS") == "true":
        base = "HEAD^"
    else:
        base = "HEAD"
    previous = subprocess.check_output(["git", "show", f"{base}:{SOURCE}"]).decode("utf-8")
    limit = min(MAX_LINES, root_lines(previous))
    progress = (
        f"Root: {current} lines, limit: {limit}. "
        f"Remove {max(0, current - MILESTONE)} to reach {MILESTONE}. "
        f"Final goal: {FINAL_RANGE[0]}-{FINAL_RANGE[1]} lines."
    )
    print(progress)
    if os.environ.get("GITHUB_STEP_SUMMARY") and not options.structure:
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
            print(progress, file=summary)
    if current > limit:
        raise SystemExit(f"Root exceeds its limit by {current - limit} lines. Extract a responsibility.")
    if options.structure or options.target:
        check_structure(source, previous, options.target)
    if options.target and current > MILESTONE:
        raise SystemExit(f"Root has not reached {MILESTONE} lines.")


if __name__ == "__main__":
    main()
