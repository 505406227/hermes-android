import io
import sys
import tarfile
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from runtime_payload import mobile_files, verify


class RuntimePayloadTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.archive = Path(directory.name) / "runtime.tar.gz"
        self.files = [(name, source.read_bytes()) for name, source, _ in mobile_files()]

    def pack(self, rows):
        with tarfile.open(self.archive, "w:gz") as runtime:
            for name, data in rows:
                entry = tarfile.TarInfo("./" + name)
                entry.size = len(data)
                runtime.addfile(entry, io.BytesIO(data))

    def test_accepts_current_payload_across_checkout_line_endings(self):
        self.pack([(name, data.replace(b"\r\n", b"\n").replace(b"\n", b"\r\n")) for name, data in self.files])
        verify(self.archive)

    def test_rejects_stale_boot_even_when_the_upstream_version_matches(self):
        self.pack([(name, b"# stale" if name == "runtime/boot.py" else data) for name, data in self.files])
        with self.assertRaisesRegex(ValueError, "Stale.*boot.py"):
            verify(self.archive)

    def test_rejects_missing_or_duplicate_plugin_files(self):
        self.pack(self.files[:-1])
        with self.assertRaisesRegex(ValueError, "Missing"):
            verify(self.archive)
        self.pack(self.files + [self.files[-1]])
        with self.assertRaisesRegex(ValueError, "Unexpected"):
            verify(self.archive)
