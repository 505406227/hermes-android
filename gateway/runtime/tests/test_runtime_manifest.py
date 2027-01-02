"""Unit tests for build-time PRoot runtime manifest generation."""

from __future__ import annotations

import gzip
import hashlib
import io
import subprocess
import sys
import tarfile
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

RUNTIME_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(RUNTIME_DIR))
import runtime_manifest  # noqa: E402
import verify_abi  # noqa: E402


def _write_tar_gz(dest: Path, members: list[tuple[str, str, bytes | str]], *, mtime: int = 0) -> bytes:
    buf = io.BytesIO()
    with gzip.GzipFile(filename="", mode="wb", compresslevel=5, mtime=mtime, fileobj=buf) as gz:
        with tarfile.open(fileobj=gz, mode="w|", format=tarfile.GNU_FORMAT) as tf:
            for kind, name, payload in members:
                info = tarfile.TarInfo(name)
                if kind == "d":
                    info.type = tarfile.DIRTYPE
                    info.mode = 0o755
                    tf.addfile(info)
                elif kind == "f":
                    assert isinstance(payload, bytes)
                    info.type = tarfile.REGTYPE
                    info.size = len(payload)
                    info.mode = 0o644
                    tf.addfile(info, io.BytesIO(payload))
                elif kind == "s":
                    assert isinstance(payload, str)
                    info.type = tarfile.SYMTYPE
                    info.linkname = payload
                    info.mode = 0o777
                    tf.addfile(info)
                elif kind == "h":
                    assert isinstance(payload, str)
                    info.type = tarfile.LNKTYPE
                    info.linkname = payload
                    tf.addfile(info)
                else:
                    raise ValueError(f"Unsupported test kind: {kind}")
    data = buf.getvalue()
    dest.write_bytes(data)
    return data


class RuntimeManifestTest(unittest.TestCase):
    def test_emits_deterministic_sorted_manifest_and_strips_dot_slash(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            archive = root / "runtime.tar.gz"
            boot_bytes = b"print('boot')\n"
            empty_bytes = b""
            raw = _write_tar_gz(
                archive,
                [
                    ("d", "./", b""),
                    ("d", "./runtime/", b""),
                    ("d", "././usr/local/bin", b""),
                    ("f", "./runtime/boot.py", boot_bytes),
                    ("f", "./etc/resolv.conf", empty_bytes),
                    ("s", "./usr/local/bin/python3", "python3.14"),
                    ("f", "usr/local/bin/python3.14", b"py314"),
                    ("s", "etc/localtime", "../usr/share/zoneinfo/Etc/UTC"),
                    ("f", "app/spaced name.py", b"space"),
                ],
            )
            expected_archive_sha = hashlib.sha256(raw).hexdigest()
            manifest_out = root / "assets/runtime-manifest.sha256"
            digest_out = root / "assets/runtime.sha256"

            digest, count = runtime_manifest.write_manifest_outputs(
                archive,
                manifest_out,
                digest_out=digest_out,
                expected_digest=expected_archive_sha,
            )
            self.assertEqual(digest, expected_archive_sha)
            self.assertEqual(count, 6)
            self.assertEqual(digest_out.read_bytes(), expected_archive_sha.encode("ascii"))

            text = manifest_out.read_text(encoding="utf-8")
            self.assertNotIn("\r", text)
            self.assertTrue(text.endswith("\n"))
            lines = text.splitlines()
            expected_lines = [
                f"archive-id guest-{expected_archive_sha}",
                f"F {hashlib.sha256(b'space').hexdigest()} 5 app/spaced name.py",
                "L ../usr/share/zoneinfo/Etc/UTC etc/localtime",
                f"F {hashlib.sha256(empty_bytes).hexdigest()} 0 etc/resolv.conf",
                f"F {hashlib.sha256(boot_bytes).hexdigest()} {len(boot_bytes)} runtime/boot.py",
                "L python3.14 usr/local/bin/python3",
                f"F {hashlib.sha256(b'py314').hexdigest()} 5 usr/local/bin/python3.14",
            ]
            self.assertEqual(lines, expected_lines)

            # Reordering archive members yields identical sorted manifest entries.
            archive_reordered = root / "runtime-reordered.tar.gz"
            _write_tar_gz(
                archive_reordered,
                [
                    ("f", "app/spaced name.py", b"space"),
                    ("f", "usr/local/bin/python3.14", b"py314"),
                    ("s", "usr/local/bin/python3", "python3.14"),
                    ("f", "etc/resolv.conf", empty_bytes),
                    ("s", "etc/localtime", "../usr/share/zoneinfo/Etc/UTC"),
                    ("f", "runtime/boot.py", boot_bytes),
                ],
            )
            _, reordered_text = runtime_manifest.build_manifest(archive_reordered)
            self.assertEqual(reordered_text.splitlines()[1:], expected_lines[1:])

    def test_rejects_unsafe_paths_symlinks_duplicates_and_bad_types(self):
        cases = [
            ("dotdot path", [("f", "runtime/../boot.py", b"x")], "segment|Unsafe"),
            ("absolute path", [("f", "/etc/passwd", b"x")], "Absolute"),
            ("backslash path", [("f", "runtime\\boot.py", b"x")], "Unsafe"),
            ("carriage return path", [("f", "runtime/boot\r.py", b"x")], "Unsafe"),
            ("newline path", [("f", "runtime/boot\n.py", b"x")], "Unsafe"),
            ("reserved manifest name", [("f", "integrity.sha256", b"x")], "Reserved"),
            ("reserved ready name", [("f", "ready", b"x")], "Reserved"),
            ("trailing slash file", [("f", "runtime/boot.py/", b"x")], "Invalid"),
            ("duplicate after dot-slash", [("f", "./a.py", b"1"), ("f", "a.py", b"2")], "Duplicate"),
            ("absolute symlink target", [("s", "etc/link", "/etc/passwd")], "Absolute symlink"),
            ("escaping symlink target", [("s", "a/link", "../../outside")], "Escaping symlink"),
            ("root dot symlink target", [("s", "link", ".")], "Escaping symlink"),
            ("spaced symlink target", [("s", "a/link", "bad target")], "Unsafe symlink"),
            ("spaced symlink path", [("s", "a/bad link", "target")], "Unsafe symlink path"),
            ("backslash symlink target", [("s", "a/link", "a\\b")], "Unsafe symlink"),
            ("cr symlink target", [("s", "a/link", "a\rb")], "Unsafe symlink"),
            ("hardlink entry", [("f", "a.py", b"x"), ("h", "b.py", "a.py")], "Unsupported tar entry type"),
            (
                "file under symlink parent",
                [("s", "lib", "usr/lib"), ("f", "lib/foo.so", b"x")],
                "traverses non-directory",
            ),
            (
                "file under regular file parent",
                [("f", "app", b"x"), ("f", "app/sub.py", b"y")],
                "traverses non-directory",
            ),
        ]
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for idx, (label, members, pattern) in enumerate(cases):
                with self.subTest(label=label):
                    archive = root / f"bad-{idx}.tar.gz"
                    _write_tar_gz(archive, members)
                    with self.assertRaisesRegex(ValueError, pattern):
                        runtime_manifest.build_manifest(archive)

        # GNU tar headers terminate strings at NUL, so validate embedded NUL rejection directly.
        with self.assertRaisesRegex(ValueError, "Unsafe"):
            runtime_manifest.normalize_entry_path("runtime/boot\x00.py", is_dir=False)
        with self.assertRaisesRegex(ValueError, "Unsafe"):
            runtime_manifest.normalize_entry_path("runtime/dir\x00", is_dir=True)
        with self.assertRaisesRegex(ValueError, "Unsafe symlink"):
            runtime_manifest.validate_symlink_target("a/link", "target\x00evil")

    def test_expected_digest_mismatch_fails_without_writing_outputs(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            archive = root / "runtime.tar.gz"
            _write_tar_gz(archive, [("f", "runtime/boot.py", b"ok")])
            out = root / "runtime-manifest.sha256"
            digest_out = root / "runtime.sha256"
            with self.assertRaisesRegex(ValueError, "mismatch"):
                runtime_manifest.write_manifest_outputs(
                    archive,
                    out,
                    digest_out=digest_out,
                    expected_digest="0" * 64,
                )
            self.assertFalse(out.exists())
            self.assertFalse(digest_out.exists())

    def test_cli_runs_isolated_and_manifest_coexists_with_verify_abi(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            archive = root / "runtime.tar.gz"
            raw = _write_tar_gz(archive, [("f", "runtime/boot.py", b"ok")])
            out = root / "assets/runtime-manifest.sha256"
            digest_out = root / "assets/runtime.sha256"
            proc = subprocess.run(
                [
                    sys.executable,
                    "-I",
                    "-B",
                    str(RUNTIME_DIR / "runtime_manifest.py"),
                    str(archive),
                    "--out",
                    str(out),
                    "--digest-out",
                    str(digest_out),
                ],
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            expected_sha = hashlib.sha256(raw).hexdigest()
            self.assertEqual(digest_out.read_bytes(), expected_sha.encode("ascii"))
            self.assertTrue(out.read_text(encoding="utf-8").startswith(f"archive-id guest-{expected_sha}\n"))

            # Exercise verify_abi.main() directly against synthetic APKs (valid, missing manifest, mismatched archive-id).
            def _write_synthetic_apk(dest: Path, manifest_bytes: bytes | None) -> None:
                with zipfile.ZipFile(dest, "w") as apk:
                    apk.writestr("classes.dex", b"dex")
                    apk.writestr("assets/runtime.tgz", raw)
                    apk.writestr("assets/runtime.sha256", digest_out.read_bytes())
                    if manifest_bytes is not None:
                        apk.writestr("assets/runtime-manifest.sha256", manifest_bytes)
                    apk.writestr("assets/omni.ja", b"ja")
                    apk.writestr("AndroidManifest.xml", b"xml")

            def _fake_scan_android(_apk, rows):
                for idx in range(7):
                    rows.append({"path": f"lib/arm64-v8a/lib{idx}.so", "arch": 183, "alignment": 16384, "offsets16K": True})
                return "arm64-v8a", {"sha256": "0" * 64}

            def _fake_scan_tar(_tar, rows, *, check_payload=False):
                del check_payload
                for idx in range(60):
                    rows.append({"path": f"usr/lib/lib{idx}.so", "arch": 183, "alignment": 16384, "offsets16K": True})

            valid_apk = root / "valid.apk"
            missing_apk = root / "missing.apk"
            mismatch_apk = root / "mismatch.apk"
            report_out = root / "report.json"
            _write_synthetic_apk(valid_apk, out.read_bytes())
            _write_synthetic_apk(missing_apk, None)
            wrong_manifest = out.read_text(encoding="utf-8").replace(
                f"archive-id guest-{expected_sha}",
                f"archive-id guest-{'0' * 64}",
            ).encode("utf-8")
            _write_synthetic_apk(mismatch_apk, wrong_manifest)

            with (
                mock.patch.object(verify_abi, "verify_webrtc_notices"),
                mock.patch.object(verify_abi, "scan_android", side_effect=_fake_scan_android),
                mock.patch.object(verify_abi, "scan_tar", side_effect=_fake_scan_tar),
            ):
                with mock.patch.object(sys, "argv", ["verify_abi.py", str(valid_apk), str(report_out)]):
                    verify_abi.main()
                self.assertTrue(report_out.is_file())

                with (
                    mock.patch.object(sys, "argv", ["verify_abi.py", str(missing_apk), str(report_out)]),
                    self.assertRaisesRegex(ValueError, r"assets/runtime-manifest\.sha256"),
                ):
                    verify_abi.main()

                with (
                    mock.patch.object(sys, "argv", ["verify_abi.py", str(mismatch_apk), str(report_out)]),
                    self.assertRaisesRegex(ValueError, "archive-id mismatch"),
                ):
                    verify_abi.main()

            # Check manifest format edge cases directly via verify_abi.verify_runtime_manifest.
            for label, bad_bytes in [
                ("missing trailing newline", out.read_bytes().rstrip(b"\n")),
                ("CRLF line endings", out.read_bytes().replace(b"\n", b"\r\n")),
                ("extra trailing blank line", out.read_bytes() + b"\n"),
                ("header only no entries", f"archive-id guest-{expected_sha}\n".encode("ascii")),
            ]:
                with self.subTest(label=label):
                    buf = io.BytesIO()
                    with zipfile.ZipFile(buf, "w") as apk:
                        apk.writestr("assets/runtime-manifest.sha256", bad_bytes)
                    with zipfile.ZipFile(buf) as apk, self.assertRaises(ValueError):
                        verify_abi.verify_runtime_manifest(apk, expected_sha.encode("ascii"))


if __name__ == "__main__":
    unittest.main()
