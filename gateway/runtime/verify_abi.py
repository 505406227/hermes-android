"""Validate the Android client, native WebRTC, Hermes runtime and Gecko in one APK."""

import argparse
import hashlib
import json
import posixpath
import struct
import sys
import tarfile
import zipfile
from collections import Counter
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from runtime_payload import (
    CONNECTOR_DASHBOARD_API,
    CONNECTOR_DASHBOARD_MANIFEST,
    CONNECTOR_INIT,
    CONNECTOR_LICENSE,
    CONNECTOR_MANIFEST,
    CONNECTOR_PRIVACY,
    STAMP,
    verify_connector_dashboard_api,
    verify_connector_dashboard_manifest,
    verify_connector_manifest,
    verify_connector_privacy,
    verify_stamp,
)

ANDROID_ARCH = {"arm64-v8a": 183, "x86_64": 62}
WEBRTC_LIB = "liblkjingle_peerconnection_so.so"
# Unmodified JNI payloads in Maven Central's android-prefixed-stripped 150.7871.10.
WEBRTC_SHA256 = {
    "arm64-v8a": "68e139f640c3f2fd2ea05018fd9941365b8e2bbd3eb8c1405fd67e71fcbbd59a",
    "x86_64": "d6e9ebb2b08ad9d03c15131710c37ffdb2c099782eb6db836a33eef45564cc3d",
}


def examine(prefix, name, data, rows):
    if data[:4] != b"\x7fELF":
        return
    assert data[4:6] == b"\x02\x01", name
    arch = struct.unpack_from("<H", data, 18)[0]
    off = struct.unpack_from("<Q", data, 32)[0]
    size, num = struct.unpack_from("<HH", data, 54)
    aligns = []
    consistent = True
    for i in range(num):
        kind, flags, offset, address, _, _, _, a = struct.unpack_from("<IIQQQQQQ", data, off + size * i)
        if kind != 1:
            continue
        aligns.append(a)
        if (address - offset) % 16384:
            consistent = False
    if aligns:
        rows.append(dict(path=prefix + name, arch=arch, alignment=min(aligns), offsets16K=consistent))


def scan_android(apk, rows):
    libs = [name for name in apk.namelist() if name.startswith("lib/") and name.endswith(".so")]
    native_dirs = {name.split("/")[1] for name in libs}
    if len(native_dirs) != 1 or not native_dirs <= ANDROID_ARCH.keys():
        raise ValueError("ship one complete ABI per APK")
    abi = next(iter(native_dirs))
    for lib in (
        "libxul.so", "libmozglue.so", "libproot.so", "libtalloc.so", "libloader.so", "libandroid-shmem.so", WEBRTC_LIB,
    ):
        if f"lib/{abi}/{lib}" not in libs:
            raise ValueError("missing native component " + lib)
    for path in libs:
        with apk.open(path) as stream:
            examine("", path, stream.read(65536), rows)
    path = f"lib/{abi}/{WEBRTC_LIB}"
    webrtc = next((row for row in rows if row["path"] == path), None)
    if not webrtc or webrtc["arch"] != ANDROID_ARCH[abi]:
        raise ValueError(f"expected {abi} WebRTC ELF")
    if not webrtc["offsets16K"] or webrtc["alignment"] < 16384:
        raise ValueError(f"{abi} WebRTC not aligned for 16 KB pages")
    with apk.open(path) as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    if digest != WEBRTC_SHA256[abi]:
        raise ValueError(f"unexpected {abi} WebRTC library digest")
    return abi, dict(webrtc, sha256=digest)


def verify_webrtc_notices(apk):
    notices = Path(__file__).resolve().parents[1] / "notices"
    expected = {"assets/notices/" + path.name: path for path in notices.glob("WebRTC*.txt")}
    actual = {name for name in apk.namelist() if name.startswith("assets/notices/WebRTC") and name.endswith(".txt")}
    if "assets/notices/WebRTC.txt" not in expected or actual != expected.keys():
        raise ValueError("missing or unexpected WebRTC notice")
    for name, source in expected.items():
        if not source.stat().st_size or apk.read(name) != source.read_bytes():
            raise ValueError("stale WebRTC notice " + name)


def scan_tar(tf, rows):
    expected = {"runtime/cli.py", "runtime/boot.py", "app/LICENSE", "app/hermes_cli/main.py",
                STAMP, "app/hermes_sdk/__init__.py", "app/hermes_secret_port/__init__.py",
                "deps/anthropic/__init__.py", "deps/docstring_parser/__init__.py",
                CONNECTOR_MANIFEST, CONNECTOR_INIT, CONNECTOR_PRIVACY,
                CONNECTOR_DASHBOARD_MANIFEST, CONNECTOR_DASHBOARD_API, CONNECTOR_LICENSE,
                "deps/_quickjs.abi3.so", "usr/local/bin/python3.14"}
    names = set()
    links = set()
    for entry in tf:
        name = entry.name.rstrip("/")
        if (name in names or name.startswith("/") or ".." in name.split("/") or "\\" in name
                or not (entry.isfile() or entry.isdir() or entry.issym())):
            raise ValueError("invalid guest entry " + name)
        names.add(name)
        if entry.issym():
            links.add(posixpath.normpath(posixpath.join(posixpath.dirname(name), entry.linkname)))
        if name == STAMP:
            if not entry.isfile() or not 0 < entry.size <= 65536:
                raise ValueError("invalid runtime stamp " + name)
            verify_stamp(json.loads(tf.extractfile(entry).read()))
            continue
        if name == CONNECTOR_MANIFEST:
            if not entry.isfile() or not 0 < entry.size <= 65536:
                raise ValueError("invalid connector manifest " + name)
            verify_connector_manifest(tf.extractfile(entry).read())
            continue
        if name == CONNECTOR_PRIVACY:
            if not entry.isfile() or not 0 < entry.size <= 32768:
                raise ValueError("invalid connector privacy module " + name)
            verify_connector_privacy(tf.extractfile(entry).read())
            continue
        if name == CONNECTOR_DASHBOARD_MANIFEST:
            if not entry.isfile() or not 0 < entry.size <= 16384:
                raise ValueError("invalid connector dashboard manifest " + name)
            verify_connector_dashboard_manifest(tf.extractfile(entry).read())
            continue
        if name == CONNECTOR_DASHBOARD_API:
            if not entry.isfile() or not 0 < entry.size <= 32768:
                raise ValueError("invalid connector dashboard API " + name)
            verify_connector_dashboard_api(tf.extractfile(entry).read())
            continue
        if not entry.isfile() or entry.size < 64:
            continue
        if not (
            ".so" in entry.name
            or entry.mode & 0o111
            or entry.name.rsplit("/", 1)[-1].startswith(("python", "ld-linux"))
        ):
            continue
        data = tf.extractfile(entry).read(65536)
        examine("", entry.name, data, rows)
    if (expected | links) - names:
        raise ValueError("missing guest files " + str(sorted((expected | links) - names)))


def main():
    if not __debug__:
        raise SystemExit("Do not disable validation with -O")
    ap = argparse.ArgumentParser()
    ap.add_argument("apk", type=Path)
    ap.add_argument("out", type=Path)
    a = ap.parse_args()
    rows = []
    with zipfile.ZipFile(a.apk) as f:
        names = set(f.namelist())
        if len(names) != len(f.infolist()):
            raise ValueError("duplicate APK entry")
        required = {"classes.dex", "assets/runtime.tgz", "assets/runtime.sha256", "assets/omni.ja", "AndroidManifest.xml"}
        if required - names:
            raise ValueError("incomplete APK " + str(sorted(required - names)))
        verify_webrtc_notices(f)
        abi, webrtc = scan_android(f, rows)
        with f.open("assets/runtime.tgz") as stream:
            if hashlib.file_digest(stream, "sha256").hexdigest().encode("ascii") != f.read("assets/runtime.sha256"):
                raise ValueError("runtime digest mismatch")
        with f.open("assets/runtime.tgz") as stream, tarfile.open(fileobj=stream, mode="r|*") as tar:
            scan_tar(tar, rows)
    with a.apk.open("rb") as f:
        digest = hashlib.file_digest(f, "sha256").hexdigest()
    d = {"bytes": a.apk.stat().st_size, "sha256": digest, "webrtc": webrtc, "checks": {}}
    for name, prefix in [
        ("android", "lib/arm64-v8a/"),
        ("android-x64", "lib/x86_64/"),
        ("python_guest", "usr/"),
        ("guest_core", "lib/"),
        ("wheels", "deps/"),
    ]:
        items = [
            r
            for r in rows
            if r["path"].startswith(prefix)
            and not (name == "guest_core" and r["path"].startswith(("lib/arm64-v8a/", "lib/x86_64/")))
        ]
        if items:
            d["checks"][name] = {
                k: dict(Counter(r[k] for r in items)) for k in ("arch", "alignment", "offsets16K")
            }
    d["all"] = len(rows)
    d["example4K"] = [r["path"] for r in rows if r["alignment"] < 16384][:8]
    expected_arch = ANDROID_ARCH[abi]
    assert (
        {r["arch"] for r in rows} == {expected_arch}
        and len(rows) > 60
        and sum(r["path"].startswith("lib/" + abi + "/") for r in rows) >= 7
    )
    if expected_arch == 183 and any(not row["offsets16K"] or row["alignment"] < 16384 for row in rows):
        raise ValueError("ARM64 library not aligned for 16 KB pages")
    print(d)
    a.out.write_text(json.dumps(d, indent=2) + "\n")


if __name__ == "__main__":
    main()
