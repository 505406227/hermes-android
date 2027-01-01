"""Unit tests for scripts/python_version_guard.py."""

from __future__ import annotations

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

import python_version_guard as pvg  # noqa: E402


class PythonVersionGuardTest(unittest.TestCase):
    def _write_pin(self, td: str, text: str) -> Path:
        p = Path(td) / ".python-version"
        p.write_text(text, encoding="utf-8")
        return p

    def test_exact_match_passes(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            pin = self._write_pin(td, "3.14.11\n")
            self.assertEqual(
                pvg.ensure_pinned_python(
                    version_file=pin,
                    implementation="CPython",
                    version_info=(3, 14, 11),
                    releaselevel="final",
                    debug=True,
                    require_debug=True,
                ),
                "3.14.11",
            )

    def test_patch_mismatch_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            pin = self._write_pin(td, "3.14.11\n")
            for bad in ((3, 14, 5), (3, 14, 9), (3, 12, 3), (3, 15, 0)):
                with self.assertRaises(SystemExit) as ctx:
                    pvg.ensure_pinned_python(
                        version_file=pin,
                        implementation="CPython",
                        version_info=bad,
                        debug=True,
                    )
                self.assertIn("3.14.11", str(ctx.exception))
                self.assertIn("-Ppython=", str(ctx.exception))

    def test_non_cpython_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            pin = self._write_pin(td, "3.14.11\n")
            with self.assertRaises(SystemExit):
                pvg.ensure_pinned_python(
                    version_file=pin,
                    implementation="PyPy",
                    version_info=(3, 14, 11),
                    debug=True,
                )

    def test_optimized_mode_rejected_when_debug_required(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            pin = self._write_pin(td, "3.14.11\n")
            with self.assertRaises(SystemExit):
                pvg.ensure_pinned_python(
                    version_file=pin,
                    implementation="CPython",
                    version_info=(3, 14, 11),
                    debug=False,
                    require_debug=True,
                )
            # Non-debug callers without require_debug still pass.
            self.assertEqual(
                pvg.ensure_pinned_python(
                    version_file=pin,
                    implementation="CPython",
                    version_info=(3, 14, 11),
                    debug=False,
                    require_debug=False,
                ),
                "3.14.11",
            )

    def test_malformed_pin_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            for bad in ("3.14\n", "v3.14.11\n", "", "3.14.11-rc1\n"):
                pin = self._write_pin(td, bad)
                with self.assertRaises(ValueError):
                    pvg.read_pinned_version(pin)

    def test_prerelease_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            pin = self._write_pin(td, "3.14.11\n")
            with self.assertRaises(SystemExit) as ctx:
                pvg.ensure_pinned_python(
                    version_file=pin,
                    implementation="CPython",
                    version_info=(3, 14, 11),
                    releaselevel="candidate",
                    debug=True,
                )
            self.assertIn("candidate", str(ctx.exception))

    def test_cli_isolated_optimized_rejected_and_source_archive_includes_pin(self) -> None:
        repo_root = HERE.parent
        with tempfile.TemporaryDirectory() as td:
            pin = self._write_pin(td, f"{sys.version_info[0]}.{sys.version_info[1]}.{sys.version_info[2]}\n")
            fail_opt = subprocess.run(
                [sys.executable, "-I", "-B", "-O", str(HERE / "python_version_guard.py"), "--version-file", str(pin), "--require-debug"],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(fail_opt.returncode, 0)
            self.assertIn("-O", fail_opt.stderr)

        sys.path.insert(0, str(repo_root / "gateway" / "runtime"))
        import source_archive  # noqa: E402

        names = {name for name, _path in source_archive.local_sources()}
        self.assertIn(".python-version", names)
        self.assertIn("scripts/python_version_guard.py", names)

    def test_cli_stamp_only_written_on_success(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            pin = self._write_pin(td, f"{sys.version_info[0]}.{sys.version_info[1]}.{sys.version_info[2]}\n")
            stamp = Path(td) / "stamp.txt"
            ok = subprocess.run(
                [sys.executable, "-B", str(HERE / "python_version_guard.py"), "--version-file", str(pin), "--stamp", str(stamp)],
                capture_output=True,
                text=True,
            )
            self.assertEqual(ok.returncode, 0, ok.stderr)
            self.assertEqual(stamp.read_text(encoding="utf-8").strip(), pin.read_text(encoding="utf-8").strip())

            bad_pin = self._write_pin(td, "3.99.99\n")
            bad_stamp = Path(td) / "bad_stamp.txt"
            fail = subprocess.run(
                [sys.executable, "-B", str(HERE / "python_version_guard.py"), "--version-file", str(bad_pin), "--stamp", str(bad_stamp)],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(fail.returncode, 0)
            self.assertFalse(bad_stamp.exists())


if __name__ == "__main__":
    unittest.main()
