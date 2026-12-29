"""Check APK native-library and redistribution requirements without building an APK."""

import hashlib
import io
import json
from pathlib import Path
import struct
import sys
import tarfile
import unittest
from unittest.mock import patch
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import runtime_payload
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


class RuntimeTarGateTest(unittest.TestCase):
    def setUp(self):
        self.manifest = b"name: hermes-mobile-app-connector\nkind: platform\nversion: \"2.0.4\"\n"
        self.privacy = b"# synthetic privacy\n"
        self.dashboard_manifest = json.dumps({
            "name": runtime_payload.CONNECTOR_NAME,
            "version": runtime_payload.CONNECTOR_VERSION,
            "api": "plugin_api.py",
        }).encode("utf-8")
        self.dashboard_api = b"# dashboard api\n"
        self.stamp = json.dumps({
            "commit": runtime_payload.REV,
            "baseVersion": runtime_payload.VERSION,
            "displayVersion": runtime_payload.VERSION,
            "dirty": False,
            "updateMechanism": "external",
        }).encode()
        self.entries = {
            "runtime/cli.py": b"# cli",
            "runtime/boot.py": b"# boot",
            "app/LICENSE": b"MIT",
            "app/hermes_cli/main.py": b"# main",
            runtime_payload.STAMP: self.stamp,
            "app/hermes_sdk/__init__.py": b"# sdk",
            "app/hermes_secret_port/__init__.py": b"# port",
            "deps/anthropic/__init__.py": b"# anthropic",
            "deps/docstring_parser/__init__.py": b"# docstring_parser",
            runtime_payload.CONNECTOR_MANIFEST: self.manifest,
            runtime_payload.CONNECTOR_INIT: b"# connector",
            runtime_payload.CONNECTOR_PRIVACY: self.privacy,
            runtime_payload.CONNECTOR_DASHBOARD_MANIFEST: self.dashboard_manifest,
            runtime_payload.CONNECTOR_DASHBOARD_API: self.dashboard_api,
            runtime_payload.CONNECTOR_LICENSE: b"MIT License\n",
            "deps/_quickjs.abi3.so": b"short",
            "usr/local/bin/python3.14": b"short",
        }

    def scan(self, entries):
        buf = io.BytesIO()
        with tarfile.open(fileobj=buf, mode="w:gz") as tf:
            for name, data in entries.items():
                info = tarfile.TarInfo(name)
                info.size = len(data)
                tf.addfile(info, io.BytesIO(data))
        buf.seek(0)
        with tarfile.open(fileobj=buf, mode="r:gz") as tf:
            verify_abi.scan_tar(tf, [])

    def test_requires_anthropic_and_verified_connector_files(self):
        manifest_sha = hashlib.sha256(self.manifest).hexdigest()
        privacy_sha = hashlib.sha256(self.privacy).hexdigest()
        dashboard_manifest_sha = hashlib.sha256(self.dashboard_manifest).hexdigest()
        dashboard_api_sha = hashlib.sha256(self.dashboard_api).hexdigest()
        with patch.object(runtime_payload, "CONNECTOR_MANIFEST_SHA256", manifest_sha), \
                patch.object(runtime_payload, "CONNECTOR_PRIVACY_SHA256", privacy_sha), \
                patch.object(runtime_payload, "CONNECTOR_DASHBOARD_MANIFEST_SHA256", dashboard_manifest_sha), \
                patch.object(runtime_payload, "CONNECTOR_DASHBOARD_API_SHA256", dashboard_api_sha):
            self.scan(self.entries)
            for required in (
                "deps/anthropic/__init__.py",
                "deps/docstring_parser/__init__.py",
                runtime_payload.CONNECTOR_MANIFEST,
                runtime_payload.CONNECTOR_INIT,
                runtime_payload.CONNECTOR_PRIVACY,
                runtime_payload.CONNECTOR_DASHBOARD_MANIFEST,
                runtime_payload.CONNECTOR_DASHBOARD_API,
                runtime_payload.CONNECTOR_LICENSE,
            ):
                with self.subTest(missing=required), self.assertRaisesRegex(ValueError, "missing guest files"):
                    self.scan({k: v for k, v in self.entries.items() if k != required})
            with self.assertRaisesRegex(ValueError, "Expected hermes-mobile-app-connector.*manifest"):
                self.scan({**self.entries, runtime_payload.CONNECTOR_MANIFEST: b"tampered"})
            with self.assertRaisesRegex(ValueError, "Expected hermes-mobile-app-connector.*privacy"):
                self.scan({**self.entries, runtime_payload.CONNECTOR_PRIVACY: b"tampered"})
            with self.assertRaisesRegex(ValueError, "Expected hermes-mobile-app-connector.*dashboard manifest"):
                self.scan({**self.entries, runtime_payload.CONNECTOR_DASHBOARD_MANIFEST: b"tampered"})
            with self.assertRaisesRegex(ValueError, "Expected hermes-mobile-app-connector.*dashboard API"):
                self.scan({**self.entries, runtime_payload.CONNECTOR_DASHBOARD_API: b"tampered"})
