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
    GUEST_METADATA,
    PayloadFiles,
    STAMP,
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


def verify_runtime_manifest(apk, runtime_sha):
    if not isinstance(runtime_sha, bytes) or len(runtime_sha) != 64 or not all(
        byte in b"0123456789abcdef" for byte in runtime_sha
    ):
        raise ValueError("invalid runtime digest")
    if "assets/runtime-manifest.sha256" not in apk.namelist():
        raise ValueError("missing assets/runtime-manifest.sha256")
    raw = apk.read("assets/runtime-manifest.sha256")
    if not raw or b"\r" in raw or b"\x00" in raw or not raw.endswith(b"\n") or raw.endswith(b"\n\n"):
        raise ValueError("invalid runtime manifest format")
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise ValueError("invalid runtime manifest encoding") from exc
    header = text.split("\n", 1)[0]
    expected_header = "archive-id guest-" + runtime_sha.decode("ascii")
    if header != expected_header:
        raise ValueError("runtime manifest archive-id mismatch")
    if text.count("\n") < 2:
        raise ValueError("runtime manifest has no entries")


def scan_tar(tf, rows, *, check_payload=False):
    expected = {"runtime/cli.py", "runtime/boot.py", "app/LICENSE", "app/hermes_cli/main.py",
                STAMP, "app/hermes_sdk/__init__.py", "app/hermes_secret_port/__init__.py",
                "deps/anthropic/__init__.py", "deps/docstring_parser/__init__.py",
                CONNECTOR_MANIFEST, CONNECTOR_INIT, CONNECTOR_PRIVACY,
                CONNECTOR_DASHBOARD_MANIFEST, CONNECTOR_DASHBOARD_API, CONNECTOR_LICENSE,
                "deps/_quickjs.abi3.so", "usr/local/bin/python3.14"}
    names = set()
    links = set()
    payload = PayloadFiles() if check_payload else None
    for entry in tf:
        name = entry.name.rstrip("/")
        if (name in names or name.startswith("/") or ".." in name.split("/") or "\\" in name
                or not (entry.isfile() or entry.isdir() or entry.issym())):
            raise ValueError("invalid guest entry " + name)
        names.add(name)
        if entry.issym():
            links.add(posixpath.normpath(posixpath.join(posixpath.dirname(name), entry.linkname)))
        metadata = GUEST_METADATA.get(name)
        if metadata:
            label, limit, check = metadata
            if not entry.isfile() or not 0 < entry.size <= limit:
                raise ValueError(f"invalid {label} {name}")
        consumed = payload.check(tf, entry) if payload is not None else None
        if metadata:
            if consumed is None:
                check(tf.extractfile(entry).read())
            continue
        if not entry.isfile() or entry.size < 64:
            continue
        if not (
            ".so" in entry.name
            or entry.mode & 0o111
            or entry.name.rsplit("/", 1)[-1].startswith(("python", "ld-linux"))
        ):
            continue
        data = consumed[:65536] if consumed is not None else tf.extractfile(entry).read(65536)
        examine("", entry.name, data, rows)
    if (expected | links) - names:
        raise ValueError("missing guest files " + str(sorted((expected | links) - names)))
    if payload is not None:
        payload.finish()


def main():
    if not __debug__:
        raise SystemExit("Do not disable validation with -O")
    ap = argparse.ArgumentParser()
    ap.add_argument("apk", type=Path)
    ap.add_argument("out", type=Path, nargs="?")
    ap.add_argument("--check-payload", action="store_true", help="Also match the embedded files against this checkout")
    a = ap.parse_args()
    if not a.out and not a.check_payload:
        ap.error("the following arguments are required: out")
    rows = []
    with zipfile.ZipFile(a.apk) as f:
        names = set(f.namelist())
        if len(names) != len(f.infolist()):
            raise ValueError("duplicate APK entry")
        required = {
            "classes.dex",
            "assets/runtime.tgz",
            "assets/runtime.sha256",
            "assets/runtime-manifest.sha256",
            "assets/omni.ja",
            "AndroidManifest.xml",
        }
        if required - names:
            raise ValueError("incomplete APK " + str(sorted(required - names)))
        verify_webrtc_notices(f)
        abi, webrtc = scan_android(f, rows)
        runtime_sha = f.read("assets/runtime.sha256")
        with f.open("assets/runtime.tgz") as stream:
            if hashlib.file_digest(stream, "sha256").hexdigest().encode("ascii") != runtime_sha:
                raise ValueError("runtime digest mismatch")
        verify_runtime_manifest(f, runtime_sha)
        mode = "r|gz" if a.check_payload else "r|*"
        stream_kw = {"stream": True} if sys.version_info >= (3, 13) else {}
        with f.open("assets/runtime.tgz") as stream, tarfile.open(fileobj=stream, mode=mode, **stream_kw) as tar:
            scan_tar(tar, rows, check_payload=a.check_payload)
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
    if a.out:
        a.out.write_text(json.dumps(d, indent=2) + "\n")


if __name__ == "__main__":
    main()
