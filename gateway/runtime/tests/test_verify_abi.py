"""Check APK native-library and redistribution requirements without building an APK."""

import hashlib
import io
from pathlib import Path
import struct
import sys
import unittest
from unittest.mock import patch
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import source_archive
import verify_abi


def elf(machine, alignment=16384, address=16384):
    header = bytearray(120)
    header[:6] = b"\x7fELF\x02\x01"
    struct.pack_into("<H", header, 18, machine)
    struct.pack_into("<Q", header, 32, 64)
    struct.pack_into("<HH", header, 54, 56, 1)
    struct.pack_into("<IIQQQQQQ", header, 64, 1, 0, 0, address, 0, 0, 0, alignment)
    return bytes(header)


def scan(abi, webrtc=None, extra=None):
    data = io.BytesIO()
    with zipfile.ZipFile(data, "w") as apk:
        for lib in ("libxul.so", "libmozglue.so", "libproot.so", "libtalloc.so", "libloader.so", "libandroid-shmem.so"):
            apk.writestr(f"lib/{abi}/{lib}", elf(verify_abi.ANDROID_ARCH[abi]))
        if webrtc is not None:
            apk.writestr(f"lib/{abi}/liblkjingle_peerconnection_so.so", webrtc)
        if extra:
            apk.writestr(extra, b"")
    with zipfile.ZipFile(data) as apk:
        return verify_abi.scan_android(apk, [])


class WebRtcAbiTest(unittest.TestCase):
    def test_both_64_bit_abis_require_the_matching_aligned_library(self):
        for abi, machine in (("arm64-v8a", 183), ("x86_64", 62)):
            with self.subTest(abi=abi):
                library = elf(machine)
                digest = hashlib.sha256(library).hexdigest()
                with patch.dict(verify_abi.WEBRTC_SHA256, {abi: digest}):
                    actual, row = scan(abi, library)
                    self.assertEqual(actual, abi)
                    self.assertEqual(row["sha256"], digest)
                    self.assertEqual(row["alignment"], 16384)
                    self.assertTrue(row["offsets16K"])
                    with self.assertRaisesRegex(ValueError, "digest"):
                        scan(abi, library + b"changed")
                with self.assertRaisesRegex(ValueError, "expected .* WebRTC ELF"):
                    scan(abi, b"invalid")
                with self.assertRaisesRegex(ValueError, "expected .* WebRTC ELF"):
                    scan(abi, elf(62 if machine == 183 else 183))
                for bad in (elf(machine, alignment=4096), elf(machine, address=4096)):
                    with self.assertRaisesRegex(ValueError, "16 KB"):
                        scan(abi, bad)

    def test_rejects_missing_unprefixed_or_mixed_abi_libraries(self):
        with self.assertRaisesRegex(ValueError, "missing native component liblkjingle"):
            scan("arm64-v8a")
        with self.assertRaisesRegex(ValueError, "missing native component liblkjingle"):
            scan("x86_64", extra="lib/x86_64/libjingle_peerconnection_so.so")
        with self.assertRaisesRegex(ValueError, "one complete ABI"):
            scan("arm64-v8a", elf(183), "lib/x86_64/liblkjingle_peerconnection_so.so")

    def test_apk_and_source_archive_share_the_complete_notices(self):
        notices = {
            "assets/notices/" + path.name: path.read_bytes()
            for name, path in source_archive.local_sources()
            if name.startswith("gateway/notices/WebRTC")
        }
        self.assertEqual(set(notices), {
            "assets/notices/WebRTC.txt",
            "assets/notices/WebRTC-Dependencies.txt",
            "assets/notices/WebRTC-Android.txt",
        })

        def check(entries):
            data = io.BytesIO()
            with zipfile.ZipFile(data, "w") as apk:
                for name, body in entries.items():
                    apk.writestr(name, body)
            with zipfile.ZipFile(data) as apk:
                verify_abi.verify_webrtc_notices(apk)

        check(notices)
        for name in notices:
            with self.subTest(name=name):
                with self.assertRaisesRegex(ValueError, "missing"):
                    check({key: value for key, value in notices.items() if key != name})
                with self.assertRaisesRegex(ValueError, "stale"):
                    check({**notices, name: b"stale"})
        with self.assertRaisesRegex(ValueError, "unexpected"):
            check({**notices, "assets/notices/WebRTC-Old.txt": b"old"})
