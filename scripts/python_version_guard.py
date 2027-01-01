"""Verify the active build-host Python matches root `.python-version` (exact CPython X.Y.Z)."""

from __future__ import annotations

import argparse
import platform
import re
import sys
from pathlib import Path

VERSION_RE = re.compile(r"^(\d+)\.(\d+)\.(\d+)$")
REPO_ROOT = Path(__file__).resolve().parents[1]


def read_pinned_version(version_file: Path | None = None) -> tuple[str, tuple[int, int, int]]:
    path = version_file or (REPO_ROOT / ".python-version")
    raw = path.read_text(encoding="utf-8").strip()
    m = VERSION_RE.fullmatch(raw)
    if not m:
        raise ValueError(f"Expected exact X.Y.Z version in {path}, got {raw!r}")
    return raw, (int(m.group(1)), int(m.group(2)), int(m.group(3)))


def ensure_pinned_python(
    *,
    version_file: Path | None = None,
    require_debug: bool = False,
    implementation: str | None = None,
    version_info: tuple[int, ...] | None = None,
    releaselevel: str | None = None,
    debug: bool | None = None,
) -> str:
    expected_str, expected_tuple = read_pinned_version(version_file)
    impl = platform.python_implementation() if implementation is None else implementation
    vinfo = tuple(sys.version_info[:3]) if version_info is None else tuple(version_info[:3])
    rlevel = sys.version_info.releaselevel if releaselevel is None else releaselevel
    is_debug = __debug__ if debug is None else debug
    actual_str = ".".join(str(x) for x in vinfo)

    if impl != "CPython" or vinfo != expected_tuple or rlevel != "final":
        suffix = f" ({rlevel})" if rlevel != "final" else ""
        raise SystemExit(
            f"Build-host Python mismatch: expected CPython {expected_str} final (from .python-version), "
            f"got {impl} {actual_str}{suffix}. Pass -Ppython=/path/to/python-{expected_str} or activate it on PATH."
        )
    if require_debug and not is_debug:
        raise SystemExit(f"Build-host Python {expected_str} must run without -O (require __debug__=True).")
    return expected_str


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--version-file", type=Path, default=REPO_ROOT / ".python-version")
    ap.add_argument("--require-debug", action="store_true")
    ap.add_argument("--stamp", type=Path, default=None)
    args = ap.parse_args()
    verified = ensure_pinned_python(version_file=args.version_file, require_debug=args.require_debug)
    if args.stamp is not None:
        args.stamp.parent.mkdir(parents=True, exist_ok=True)
        args.stamp.write_text(f"{verified}\n", encoding="utf-8", newline="\n")
    print(f"PYTHON_VERSION_OK={verified}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
