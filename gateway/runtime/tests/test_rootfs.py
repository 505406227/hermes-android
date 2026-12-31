"""Verify reproducible outer gzip headers and tar metadata in rootfs.py."""

import contextlib
import hashlib
import io
import json
import sys
import tarfile
import time
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import rootfs


def sha256_file(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def make_synthetic_oci_layer(dest: Path) -> str:
    with tarfile.open(dest, "w:gz", format=tarfile.GNU_FORMAT) as tf:
        data = b"127.0.0.1 layer\n"
        info = tarfile.TarInfo("etc/nsswitch.conf")
        info.size = len(data)
        info.mode = 0o644
        tf.addfile(info, io.BytesIO(data))
    return sha256_file(dest)


class RootfsReproducibilityTest(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

    def _sample_items(self, src_file: Path, payload: bytes = b"print('ok')\n"):
        return {
            "app/tool.py": ("p", src_file, 0o755),
            "app/copy.py": ("h", "app/tool.py", 0),
            "etc/hosts": ("b", payload, 0o644),
            "etc/localtime": ("s", "../usr/share/zoneinfo/Etc/UTC", 0),
            "home/phone": ("d", None, 0),
        }

    def test_identical_inputs_across_time_have_identical_sha256_and_zeroed_gzip_header(self):
        src_file = self.root / "tool.py"
        src_file.write_bytes(b"#!/usr/bin/env python3\nprint('hello')\n")
        items = self._sample_items(src_file)
        first = self.root / "first.tar.gz"
        second = self.root / "second.tar.gz"
        modified = self.root / "modified.tar.gz"

        count_first, stats_first = rootfs.write_runtime_archive(first, items)
        time.sleep(1.1)
        count_second, stats_second = rootfs.write_runtime_archive(second, items)

        self.assertEqual(count_first, 8)
        self.assertEqual(count_first, count_second)
        self.assertEqual(stats_first, stats_second)
        self.assertEqual(sha256_file(first), sha256_file(second))

        header = first.read_bytes()[:10]
        self.assertEqual(header[0:2], b"\x1f\x8b")
        self.assertEqual(header[2], 8)
        self.assertEqual(header[3] & 0x08, 0)  # no FNAME flag
        self.assertEqual(header[4:8], b"\x00\x00\x00\x00")  # mtime == 0
        self.assertEqual(header[9], 0xFF)  # OS-independent unknown marker

        # Changing a single byte of content must change the archive digest.
        changed_items = self._sample_items(src_file, payload=b"print('ok')!")
        rootfs.write_runtime_archive(modified, changed_items)
        self.assertNotEqual(sha256_file(first), sha256_file(modified))

    def test_preserves_tar_metadata_and_reads_via_random_and_streaming_modes(self):
        src_file = self.root / "tool.py"
        src_file.write_bytes(b"print('meta')\n")
        archive = self.root / "runtime.tar.gz"
        rootfs.write_runtime_archive(archive, self._sample_items(src_file))

        for mode in ("r:gz", "r|gz"):
            with self.subTest(mode=mode), tarfile.open(archive, mode) as tf:
                members = {m.name: m for m in tf}
                self.assertEqual(members["app/tool.py"].mtime, 0)
                self.assertEqual(members["app/tool.py"].mode, 0o755)
                self.assertEqual(members["app/copy.py"].mtime, 0)
                self.assertEqual(members["app/copy.py"].mode, 0o755)
                self.assertTrue(members["etc/localtime"].issym())
                self.assertEqual(members["etc/localtime"].linkname, "../usr/share/zoneinfo/Etc/UTC")
                self.assertEqual(members["etc/localtime"].mode, 0o777)
                self.assertTrue(members["home/phone"].isdir())
                self.assertEqual(members["home/phone"].mode, 0o755)
                self.assertEqual(members["etc/hosts"].mode, 0o644)
                if mode == "r:gz":
                    self.assertEqual(tf.extractfile("app/tool.py").read(), b"print('meta')\n")
                    self.assertEqual(tf.extractfile("app/copy.py").read(), b"print('meta')\n")

    def test_rejects_file_whose_parent_is_a_symlink(self):
        archive = self.root / "bad.tar.gz"
        items = {
            "linkdir": ("s", "realdir", 0),
            "linkdir/child.txt": ("b", b"x", 0o644),
        }
        with self.assertRaisesRegex(ValueError, "file parent was a link"):
            rootfs.write_runtime_archive(archive, items)

    def test_main_produces_reproducible_archive_from_sources_json(self):
        work = self.root / "work"
        cache = self.root / "cache"
        (work / "wheels").mkdir(parents=True)
        (work / "source").mkdir(parents=True)
        cache.mkdir(parents=True)
        (work / "source" / "app.py").write_bytes(b"VALUE = 1\n")

        layer_path = cache / "tmp.tar.gz"
        digest = make_synthetic_oci_layer(layer_path)
        layer_path.rename(cache / f"{digest}.tar.gz")

        fake_sources = {"test_abi": {"ociLayers": [digest]}}
        real_read_text = Path.read_text

        def patched_read_text(path_self, *args, **kwargs):
            if path_self.name == "sources.json":
                return json.dumps(fake_sources)
            return real_read_text(path_self, *args, **kwargs)

        with patch.object(Path, "read_text", patched_read_text), patch.object(rootfs, "mobile_files", return_value=[]):
            stdout_first = io.StringIO()
            with contextlib.redirect_stdout(stdout_first):
                rootfs.main([str(work), str(cache), "test_abi"])
            out_path = work / "runtime.tar.gz"
            first_digest = sha256_file(out_path)
            first_header = out_path.read_bytes()[:10]
            with tarfile.open(out_path, "r:gz") as tf:
                expected_members = len(tf.getmembers())
            self.assertEqual(int(stdout_first.getvalue().split()[0]), expected_members)
            time.sleep(1.1)
            with contextlib.redirect_stdout(io.StringIO()):
                rootfs.main([str(work), str(cache), "test_abi"])
            second_digest = sha256_file(out_path)

        self.assertEqual(first_digest, second_digest)
        self.assertEqual(first_header[3] & 0x08, 0)
        self.assertEqual(first_header[4:8], b"\x00\x00\x00\x00")
        self.assertEqual(first_header[9], 0xFF)


if __name__ == "__main__":
    unittest.main()
