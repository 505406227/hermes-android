"""Prepare or verify local Hermes Android release assets. Never signs or publishes."""

import argparse
import hashlib
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
RUNTIME = ROOT / "gateway/runtime"
sys.path.insert(0, str(RUNTIME))
import runtime_payload
import source_archive


def git(*args):
    return subprocess.check_output(["git", "-C", ROOT, *args])


def clean_revision():
    if git("status", "--porcelain=v1", "--untracked-files=all"):
        raise ValueError("commit the release sources before staging assets")
    local = dict(source_archive.local_sources())
    tracked = git("ls-files", "-z", "--", *local).decode("utf-8").split("\0")
    if set(tracked[:-1]) != local.keys() or any(path.resolve() != ROOT / name for name, path in local.items()):
        raise ValueError("the source ZIP must contain only tracked, local project files")
    return git("rev-parse", "--verify", "HEAD").decode("ascii").strip()


def single(pattern, text, label):
    values = re.findall(pattern, text, re.MULTILINE)
    if len(values) != 1:
        raise ValueError("missing or ambiguous " + label)
    return values[0]


def release_config():
    gradle = (ROOT / "app/build.gradle.kts").read_text("utf-8")
    config = {}
    for key in ("versionCode", "minSdk", "targetSdk"):
        config[key] = single(rf"^\s*{key}\s*=\s*(\d+)\s*$", gradle, key)
    for key in ("versionName", "buildToolsVersion", "applicationId"):
        config[key] = single(rf'^\s*{key}\s*=\s*"([a-zA-Z0-9][a-zA-Z0-9._-]*)"\s*$', gradle, key)
    config["certificate"] = single(r"^[0-9a-f]{64}$", (ROOT / "docs/android.md").read_text("utf-8"), "public signer")
    return config


def verify_identity(config, badging, signing, vcs, revision):
    expected = "package: name='{applicationId}' versionCode='{versionCode}' versionName='{versionName}'".format(**config)
    if not badging.startswith(expected) or "application-debuggable" in badging:
        raise ValueError("unexpected package, version or debuggable APK")
    for value in ("minSdkVersion:'{minSdk}'", "targetSdkVersion:'{targetSdk}'", "native-code: 'arm64-v8a'"):
        if value.format(**config) not in badging.splitlines():
            raise ValueError("expected SDK or ABI: " + value.format(**config))
    signers = single(r"^Number of signers: (\d+)$", signing, "signer count")
    fingerprints = re.findall(r"certificate SHA-256 digest: ([0-9a-fA-F]{64})$", signing, re.MULTILINE)
    if signers != "1" or {f.lower() for f in fingerprints} != {config["certificate"]}:
        raise ValueError("release certificate mismatch")
    if single(r'^\s*revision:\s*"([0-9a-f]{40})"\s*$', vcs, "APK revision") != revision:
        raise ValueError("APK was not built from the current commit")


def verify_apk(apk, config, tools, revision):
    aapt = tools / ("aapt2.exe" if os.name == "nt" else "aapt2")
    signing = subprocess.check_output([
        "java", "-jar", tools / "lib/apksigner.jar", "verify", "--verbose", "--print-certs", apk,
    ], text=True, encoding="utf-8", errors="replace")
    badging = subprocess.check_output([aapt, "dump", "badging", apk], text=True, encoding="utf-8")
    with tempfile.TemporaryDirectory() as tmp, zipfile.ZipFile(apk) as z:
        vcs = z.read("META-INF/version-control-info.textproto").decode("utf-8")
        verify_identity(config, badging, signing, vcs, revision)
        subprocess.run([sys.executable, "-I", "-B", RUNTIME / "verify_abi.py", apk, Path(tmp) / "abi.json"], check=True)
        guest = Path(tmp) / "runtime.tgz"
        with z.open("assets/runtime.tgz") as source, guest.open("xb") as target:
            shutil.copyfileobj(source, target)
        runtime_payload.verify(guest)


def checksums(*files):
    lines = []
    for path in files:
        with path.open("rb") as stream:
            lines.append(f"{hashlib.file_digest(stream, 'sha256').hexdigest()}  {path.name}\n")
    return "".join(lines).encode("ascii")


def verify(folder, stem, config, tools, revision):
    apk = folder / (stem + "-arm64.apk")
    archive = folder / (stem + "-sources.zip")
    sums = folder / "SHA256SUMS.txt"
    if set(folder.iterdir()) != {apk, archive, sums} or any(p.is_symlink() for p in folder.iterdir()):
        raise ValueError("expected exactly APK, sources ZIP and SHA256SUMS.txt")
    if sums.read_bytes() != checksums(apk, archive):
        raise ValueError("release checksums do not match")
    verify_apk(apk, config, tools, revision)
    source_archive.verify(archive)
    if clean_revision() != revision:
        raise ValueError("source revision changed during verification")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument("--out", type=Path, help="New asset directory under build/")
    action.add_argument("--verify", type=Path, help="Verify existing asset directory against HEAD")
    parser.add_argument("--apk", type=Path, default=ROOT / "app/build/outputs/apk/release/app-release.apk")
    parser.add_argument("--cache", type=Path, default=ROOT / "build/third-party")
    parser.add_argument("--previous-sources", type=Path)
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--build-tools", type=Path)
    args = parser.parse_args()

    revision = clean_revision()
    config = release_config()
    tools = args.build_tools
    if not tools:
        sdk = os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT")
        if not sdk:
            parser.error("set ANDROID_HOME or pass --build-tools")
        tools = Path(sdk) / "build-tools" / config["buildToolsVersion"]
    stem = "Hermes-Android-{versionName}-{versionCode}".format(**config)
    if args.verify:
        verify(args.verify, stem, config, tools, revision)
    else:
        if args.out.exists() or args.out.is_symlink():
            raise FileExistsError(args.out)
        args.out.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=args.out.parent) as tmp:
            stage = Path(tmp) / "assets"
            stage.mkdir()
            apk = stage / (stem + "-arm64.apk")
            archive = stage / (stem + "-sources.zip")
            shutil.copyfile(args.apk, apk)
            source_archive.package(args.cache, archive, args.offline, args.previous_sources)
            (stage / "SHA256SUMS.txt").write_bytes(checksums(apk, archive))
            verify(stage, stem, config, tools, revision)
            stage.rename(args.out)
    print(f"Verified {stem} for {revision} locally. No files were published.")


if __name__ == "__main__":
    main()
