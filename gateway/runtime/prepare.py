"""Build the embedded Hermes runtime from public inputs. CPython 3.14.11, git and uv."""

import argparse
import hashlib
import io
import json
import os
import re
import subprocess
import sys
import tarfile
import tempfile
import tomllib
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))
from runtime_payload import (
    CONNECTOR_DASHBOARD_API_SHA256,
    CONNECTOR_DASHBOARD_MANIFEST_SHA256,
    CONNECTOR_MANIFEST_SHA256,
    CONNECTOR_NAME,
    CONNECTOR_PRIVACY_SHA256,
    CONNECTOR_REV,
    CONNECTOR_VERSION,
    REV,
    VERSION,
)

CONNECTOR_REPO = "https://github.com/NousResearch/hermes-official-plugins"
CONNECTOR_SOURCE_KEY = f"plugins/hermes-official-plugins-{CONNECTOR_REV}.zip"
CONNECTOR_MAX_BYTES = 48 * 1024 * 1024

SOURCE_DIRS = """acp_adapter agent approval bots browser cron gateway hermes_agent hermes_cli hermes_platform hermes_sdk hermes_secret_port
locales persistence plugin-catalog plugins pm providers session_rules speech terminal_backends tools tui_gateway utils""".split()
INDEX = "https://registry-1.docker.io/v2/library/python/"
# Termux lists these repositories at https://github.com/termux/termux-packages/wiki/Mirrors.
TERMUX_REPOSITORIES = (
    "https://packages.termux.dev/apt/termux-main/",
    "https://repository.su/termux/termux-main/",
    "https://termux.librehat.com/apt/termux-main/",
)
DIRS = {
    "libandroid-shmem.so": "libandroid-shmem.so",
    "libtalloc.so.2.5.0": "libtalloc.so",
    "proot": "libproot.so",
    "loader": "libloader.so",
}


def get(url, headers=None, limit=90_000_000):
    with urllib.request.urlopen(urllib.request.Request(url, headers=headers or {}), timeout=90) as resp:
        if not resp.url.startswith("https://"):
            raise ValueError("HTTPS required")
        data = resp.read(limit + 1)
        if len(data) > limit:
            raise ValueError("oversized artifact")
        return data


def digest(data):
    return hashlib.sha256(data).hexdigest()


def read_or_fetch(file, expected, fetch):
    data = file.read_bytes() if file.is_file() else fetch()
    if digest(data) != expected:
        raise ValueError(f"digest mismatch for {file.name}")
    if not file.exists():
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_bytes(data)
    return data


def fetch_deb(filename):
    # Rolling repositories may remove a pinned package at different times.
    for base in TERMUX_REPOSITORIES:
        try:
            return get(base + filename, limit=350000)
        except urllib.error.HTTPError as error:
            if error.code not in (404, 410) or base == TERMUX_REPOSITORIES[-1]:
                raise
            error.close()


def deb_files(work, cache, sources):
    lib = work / "lib"
    lib.mkdir()
    for filename, expected in sources["deb"].items():
        raw = read_or_fetch(
            cache / Path(filename).name,
            expected,
            lambda: fetch_deb(filename),
        )
        if raw[:8] != b"!<arch>\n":
            raise ValueError("invalid Debian archive")
        offset = 8
        while offset < len(raw):
            header = raw[offset : offset + 60]
            n = int(header[48:58].strip())
            if header.startswith(b"data.tar"):
                with tarfile.open(fileobj=io.BytesIO(raw[offset + 60 : offset + 60 + n])) as tf:
                    for item in tf:
                        name = DIRS.get(Path(item.name).name)
                        if name and item.isfile():
                            (lib / name).write_bytes(tf.extractfile(item).read())
            offset += 60 + n + n % 2
    if {p.name for p in lib.iterdir()} != set(DIRS.values()):
        raise ValueError("incomplete native runtime")


def start_python_pull(sources):
    token = json.loads(
        get("https://auth.docker.io/token?service=registry.docker.io&scope=repository:library/python:pull")
    )["token"]
    manifest = sources["ociManifest"]
    raw = get(
        INDEX + "manifests/" + manifest,
        {
            "Authorization": "Bearer " + token,
            "Accept": "application/vnd.oci.image.manifest.v1+json,application/vnd.docker.distribution.manifest.v2+json",
        },
    )
    if (
        "sha256:" + digest(raw) != manifest
        or [x["digest"][7:] for x in json.loads(raw)["layers"]] != sources["ociLayers"]
    ):
        raise ValueError("image changed")
    return token


def python_layers(cache, sources):
    token = None

    def fetch(sha):
        nonlocal token
        url = INDEX + "blobs/sha256:" + sha
        if token is not None:
            # A previous large layer can outlast Docker Hub's anonymous pull token.
            try:
                return get(url, {"Authorization": "Bearer " + token})
            except urllib.error.HTTPError as error:
                if error.code != 401:
                    raise
                error.close()
        token = start_python_pull(sources)
        return get(url, {"Authorization": "Bearer " + token})

    for sha in sources["ociLayers"]:
        read_or_fetch(cache / (sha + ".tar.gz"), sha, lambda: fetch(sha))


def export_hermes(repo, work):
    git = ["git", "-C", str(repo)]
    names = subprocess.check_output([*git, "ls-tree", "--name-only", REV], text=True).splitlines()
    wanted = (
        SOURCE_DIRS
        + [p for p in names if p.endswith(".py")]
        + ["skills/productivity/microsoft-office", "optional-skills/research/rss-feeds"]
        + ["pyproject.toml", "uv.lock", "README.md", "LICENSE"]
    )
    # These are the selected runtime paths from the immutable commit, never files in a local checkout.
    blob = work / "hermes.zip"
    subprocess.run([*git, "archive", "--format=zip", "--output", str(blob), REV, "--", *wanted], check=True)
    with zipfile.ZipFile(blob) as z:
        for f in z.infolist():
            if f.is_dir():
                continue
            p = Path(f.filename)
            if p.is_absolute() or p.drive or ".." in p.parts or p.name == ".env":
                raise ValueError("unexpected source path")
            loc = work / "source" / p
            loc.parent.mkdir(parents=True, exist_ok=True)
            loc.write_bytes(z.read(f))
    if not (work / "source/hermes_cli/main.py").is_file():
        raise ValueError("no CLI")
    project = tomllib.loads((work / "source/pyproject.toml").read_text(encoding="utf-8"))
    packages = project["tool"]["setuptools"]["packages"]["find"]["include"]
    if missing := {p.split(".")[0] for p in packages} - set(SOURCE_DIRS):
        raise ValueError(f"Unpackaged Hermes modules: {sorted(missing)}")
    # Packaged builds have no .git. Use the upstream install-stamp schema so
    # Hermes can identify this exact release and leave updates to Android.
    timestamp = int(subprocess.check_output([*git, "show", "-s", "--format=%ct", REV]))
    stamp = {
        "schemaVersion": 2,
        "commit": REV,
        "commitDate": timestamp,
        "source": "local",
        "dirty": False,
        "updateMechanism": "external",
        "baseVersion": VERSION,
        "displayVersion": VERSION,
        "distance": 0,
        "payload": "bootstrap",
        "tag": None,
    }
    (work / "source/install-stamp.json").write_bytes(json.dumps(stamp, indent=2).encode() + b"\n")


def parse_catalog_fields(text):
    fields = {}
    for line in text.splitlines():
        if not line or line[0].isspace() or line.lstrip().startswith("#"):
            continue
        match = re.fullmatch(r"([a-z_]+):\s*(.*)", line)
        if not match:
            continue
        key, raw = match.group(1), match.group(2).strip()
        if len(raw) >= 2 and raw[0] == raw[-1] and raw[0] in ("'", '"'):
            raw = raw[1:-1]
        fields[key] = raw
    return fields


def export_connector(work, cache, offline):
    catalog = work / "source/plugin-catalog" / f"{CONNECTOR_NAME}.yaml"
    fields = parse_catalog_fields(catalog.read_text(encoding="utf-8"))
    if (
        fields.get("name") != CONNECTOR_NAME
        or fields.get("repo") != CONNECTOR_REPO
        or fields.get("sha") != CONNECTOR_REV
        or fields.get("version") != CONNECTOR_VERSION
        or fields.get("subdir") != CONNECTOR_NAME
    ):
        raise ValueError("Unexpected connector catalog pin")
    spec = json.loads((ROOT / "component-sources.json").read_text(encoding="utf-8"))[CONNECTOR_SOURCE_KEY]
    expected_url = f"https://codeload.github.com/NousResearch/hermes-official-plugins/zip/{CONNECTOR_REV}"
    if spec.get("url") != expected_url:
        raise ValueError("Unexpected connector source URL")
    archive_path = cache / CONNECTOR_SOURCE_KEY
    if offline and not archive_path.is_file():
        raise SystemExit("Cache missing pinned inputs")
    raw = read_or_fetch(archive_path, spec["sha256"], lambda: get(spec["url"], limit=spec["length"]))
    if len(raw) != spec["length"]:
        raise ValueError(f"size mismatch for {archive_path.name}")
    dest = work / "source/plugins" / CONNECTOR_NAME
    if dest.exists():
        raise ValueError("Connector destination already exists")
    prefix = f"hermes-official-plugins-{CONNECTOR_REV}/{CONNECTOR_NAME}/"
    root_license = f"hermes-official-plugins-{CONNECTOR_REV}/LICENSE"
    payload = {}
    license_bytes = None
    total = 0
    with zipfile.ZipFile(io.BytesIO(raw)) as z:
        if z.comment != CONNECTOR_REV.encode("ascii"):
            raise ValueError("Unexpected connector archive commit")
        for info in z.infolist():
            is_symlink = ((info.external_attr >> 16) & 0o170000) == 0o120000
            if info.filename == root_license and not info.is_dir():
                if is_symlink or license_bytes is not None or info.file_size > 65536:
                    raise ValueError("Unexpected connector LICENSE entry")
                license_bytes = z.read(info)
                continue
            if info.is_dir() or not info.filename.startswith(prefix):
                continue
            rel = info.filename.removeprefix(prefix)
            p = Path(rel)
            if (
                not rel
                or rel in payload
                or is_symlink
                or p.is_absolute()
                or p.drive
                or ".." in p.parts
                or "\\" in rel
                or p.name == ".env"
            ):
                raise ValueError("unexpected connector path")
            total += info.file_size
            if total > CONNECTOR_MAX_BYTES:
                raise ValueError("oversized connector payload")
            payload[rel] = z.read(info)
    if "plugin.yaml" not in payload or digest(payload["plugin.yaml"]) != CONNECTOR_MANIFEST_SHA256:
        raise ValueError("connector manifest digest mismatch")
    if "push/privacy.py" not in payload or digest(payload["push/privacy.py"]) != CONNECTOR_PRIVACY_SHA256:
        raise ValueError("connector privacy digest mismatch")
    if (
        "dashboard/manifest.json" not in payload
        or digest(payload["dashboard/manifest.json"]) != CONNECTOR_DASHBOARD_MANIFEST_SHA256
    ):
        raise ValueError("connector dashboard manifest digest mismatch")
    dashboard_meta = json.loads(payload["dashboard/manifest.json"])
    if (
        not isinstance(dashboard_meta, dict)
        or dashboard_meta.get("name") != CONNECTOR_NAME
        or dashboard_meta.get("version") != CONNECTOR_VERSION
        or dashboard_meta.get("api") != "plugin_api.py"
    ):
        raise ValueError("unexpected connector dashboard manifest metadata")
    if (
        "dashboard/plugin_api.py" not in payload
        or digest(payload["dashboard/plugin_api.py"]) != CONNECTOR_DASHBOARD_API_SHA256
    ):
        raise ValueError("connector dashboard API digest mismatch")
    if "__init__.py" not in payload:
        raise ValueError("incomplete connector plugin")
    if "LICENSE" not in payload:
        if not license_bytes:
            raise ValueError("missing connector LICENSE")
        payload["LICENSE"] = license_bytes
    for rel, data in payload.items():
        target = dest / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)


def export_wheels(work, sources, cache, offline):
    env = dict(os.environ)
    env.update(
        UV_CACHE_DIR=str(cache),
        UV_NO_CONFIG="1",
        UV_PYTHON_DOWNLOADS="never",
        UV_LINK_MODE="copy",
        UV_SYSTEM_CERTS="1",
    )

    def run(*args):
        subprocess.run(["uv", *args], env=env, check=True, stdout=subprocess.DEVNULL)

    dest = work / "requirements.txt"
    run(
        "export",
        "--directory",
        str(work / "source"),
        "--frozen",
        "--no-default-groups",
        "--no-emit-project",
        "--no-header",
        "--no-annotate",
        "--extra",
        "mcp",
        "--extra",
        "documents",
        "--extra",
        "anthropic",
        "--offline",
        "--no-config",
        "-o",
        str(dest),
    )
    run(
        "pip",
        "install",
        "--python",
        sys.executable,
        "--no-config",
        "--default-index",
        "https://pypi.org/simple",
        "--require-hashes",
        "--only-binary",
        ":all:",
        "--no-deps",
        "--python-platform",
        sources["cpTarget"],
        "--python-version",
        "3.14",
        "--target",
        str(work / "wheels"),
        "-r",
        str(dest),
        *(["--offline"] if offline else []),
    )
    if len(list((work / "wheels").glob("*.dist-info"))) != 97:
        raise ValueError("unexpected Python dependency count")


def upstream(cache, offline):
    repo = cache / f"hermes-v{VERSION}"
    if not repo.exists():
        if offline:
            raise SystemExit("Missing cached Hermes checkout. Supply --repo or build online first.")
        with tempfile.TemporaryDirectory(dir=cache) as scratch:
            checkout = Path(scratch) / "source"
            subprocess.run(
                [
                    "git", "clone", "--depth=1", "--no-checkout", "--branch", f"v{VERSION}",
                    "https://github.com/NousResearch/hermes-agent.git", str(checkout),
                ],
                check=True,
            )
            head = subprocess.check_output(["git", "-C", str(checkout), "rev-parse", "HEAD"], text=True)
            if head.strip() != REV:
                raise SystemExit(f"Unexpected Hermes v{VERSION} commit")
            checkout.rename(repo)
    return repo


def main():
    scripts_dir = ROOT.parents[1] / "scripts"
    if str(scripts_dir) not in sys.path:
        sys.path.insert(0, str(scripts_dir))
    from python_version_guard import ensure_pinned_python

    ensure_pinned_python(require_debug=True)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, help="Existing Git repository containing the pinned Hermes commit")
    parser.add_argument("--managed", action="store_true", help="Replace only Gradle's generated runtime files")
    parser.add_argument("--work", type=Path, required=True)
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--uv-cache", type=Path)
    parser.add_argument("--abi", choices=("x86_64", "arm64-v8a"), required=True)
    parser.add_argument("--offline", action="store_true")
    a = parser.parse_args()
    work = a.work.resolve()
    if not a.managed and work.exists() and any(work.iterdir()):
        raise SystemExit("Choose an empty output directory outside the source tree")
    work.mkdir(parents=True, exist_ok=True)
    cache = a.cache.resolve()
    cache.mkdir(exist_ok=True, parents=True)
    if a.managed:
        with tempfile.TemporaryDirectory(dir=work.parent) as scratch:
            output = Path(scratch)
            build(a, output, cache)
            (work / "lib").mkdir(exist_ok=True)
            for name in DIRS.values():
                os.replace(output / "lib" / name, work / "lib" / name)
            os.replace(output / "runtime.tar.gz", work / "runtime.tar.gz")
    else:
        build(a, work, cache)


def build(a, work, cache):
    sources = json.loads((ROOT / "sources.json").read_text())[a.abi]
    if a.offline:
        files = [Path(k).name for k in sources["deb"]] + [k + ".tar.gz" for k in sources["ociLayers"]]
        files.append(CONNECTOR_SOURCE_KEY)
        if any(not (cache / k).is_file() for k in files):
            raise SystemExit("Cache missing pinned inputs")
    deb_files(work, cache, sources)
    python_layers(cache, sources)
    export_hermes(a.repo.resolve() if a.repo else upstream(cache, a.offline), work)
    export_connector(work, cache, a.offline)
    export_wheels(work, sources, (a.uv_cache or cache / "uv-cache").resolve(), a.offline)
    subprocess.run(
        [sys.executable, "-I", "-B", str(ROOT / "rootfs.py"), str(work), str(cache), a.abi], check=True
    )


if __name__ == "__main__":
    main()
