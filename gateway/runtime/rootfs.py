"""Build a private, relocatable Python runtime. No system installer or user configuration."""

import gzip
import hashlib
import io
import json
import pathlib
import posixpath
import re
import sys
import tarfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from runtime_payload import mobile_files


def included(k):
    if k.startswith("usr/local/lib/python3.14/"):
        return not (
            any(p in k.split("/") for p in ("__pycache__", "test", "tests", "site-packages", "ensurepip", "idlelib", "tkinter"))
            or Path(k).name.startswith(("_dbm.", "_gdbm.", "_curses", "readline.", "_tkinter."))
        )
    if k.startswith(("usr/local/lib/libpython", "usr/share/common-licenses/", "usr/share/zoneinfo/")):
        return True
    if k.startswith("usr/share/doc/") and k.endswith("/copyright"):
        return True
    if k in ("lib", "lib64", "bin", "usr/bin/sh", "usr/bin/dash", "etc/nsswitch.conf", "etc/ld.so.cache",
             "etc/passwd", "etc/group", "etc/ssl/certs/ca-certificates.crt",
             "usr/local/bin/python", "usr/local/bin/python3", "usr/local/bin/python3.14"):
        return True
    return bool(re.fullmatch(
        r"usr/lib(?:64)?/(?:[^/]+-linux-gnu/)?(?:ld-linux-[^/]+|lib(?:bz2|c|crypto|dl|ffi|gcc_s|lzma|m|mvec|nss_dns|nss_files|pthread|rt|sqlite3|ssl|stdc\+\+|util|uuid|z|zstd))\.so(?:\.[0-9.]+)?", k))


def safe(name):
    name = name.removeprefix("./").rstrip("/")
    assert not name.startswith("/") and (".." not in name.split("/")) and "\\" not in name
    return name


def write_runtime_archive(dest: Path, items: dict) -> tuple[int, dict]:
    """Write a reproducible gzip-compressed GNU tar archive with zeroed outer gzip header metadata."""
    stats = {}
    items = dict(items)
    for k in list(items):
        for parent in pathlib.PurePosixPath(k).parents:
            if parent.as_posix() != ".":
                items.setdefault(parent.as_posix(), ("d", None, 0))
    with dest.open("wb") as raw:
        with gzip.GzipFile(filename="", mode="wb", compresslevel=5, mtime=0, fileobj=raw) as gz:
            with tarfile.open(fileobj=gz, mode="w|", format=tarfile.GNU_FORMAT) as out:
                for k in sorted(items, key=lambda k: (items[k][0] == "s", k)):
                    if any(items.get(s.as_posix(), ("d",))[0] == "s" for s in pathlib.PurePosixPath(k).parents):
                        raise ValueError("file parent was a link: " + k)
                    kind, o, mode = items[k]
                    if kind == "h":
                        kind, o, mode = items[o]
                    info = tarfile.TarInfo(k)
                    info.mode = mode & 0o777 | 0o600
                    info.mtime = 0
                    if kind == "d":
                        info.mode = 0o755
                        info.type = tarfile.DIRTYPE
                        out.addfile(info)
                    elif kind == "s":
                        info.linkname = o
                        info.type = tarfile.SYMTYPE
                        info.mode = 0o777
                        out.addfile(info)
                    else:
                        if kind == "b":
                            data = o
                        elif kind == "p":
                            data = o.read_bytes()
                        else:
                            raise ValueError(k)
                        info.size = len(data)
                        stats[k.split("/")[0]] = stats.get(k.split("/")[0], 0) + len(data)
                        out.addfile(info, io.BytesIO(data))
    return len(items), stats


def main(argv=None):
    args = sys.argv[1:] if argv is None else list(argv)
    work = Path(args[0]).resolve()
    cache = Path(args[1]).resolve()
    sources = json.loads(Path(__file__).with_name("sources.json").read_text())[args[2]]
    items = {}
    for digest in sources["ociLayers"]:
        file = cache / (digest + ".tar.gz")
        assert hashlib.sha256(file.read_bytes()).hexdigest() == digest
        tf = tarfile.open(file, mode="r|gz")
        for x in tf:
            k = safe(x.name)
            if not k or not included(k):
                continue
            if "/.wh." in k:
                old = k.replace("/.wh.", "/")
                items.pop(old, None)
                continue
            if x.isdir():
                items[k] = ("d", None, 0)
            if x.isfile():
                items[k] = ("b", tf.extractfile(x).read(), x.mode)
            elif x.issym():
                target = x.linkname
                if target.startswith("/"):
                    target = posixpath.relpath(target[1:], posixpath.dirname(k) or ".")
                path = posixpath.normpath(posixpath.join(posixpath.dirname(k), target))
                if not path.startswith(".."):
                    items[k] = ("s", target, 0)
            elif x.islnk():
                items[k] = ("h", safe(x.linkname), 0)
        tf.close()
    for folder, target in [("wheels", "deps"), ("source", "app")]:
        for p in (work / folder).rglob("*"):
            if p.is_file() and p.suffix != ".pyc" and not p.is_symlink():
                path = p.relative_to(work / folder).as_posix()
                if path.startswith(("bin/", "Scripts/", "pillow_heif", "_pillow_heif.")) or p.name in ("direct_url.json", "uv_cache.json"):
                    continue
                items[target + "/" + safe(path)] = ("p", p, 0o644)
    for folder in (
        "home",
        "home/phone",
        "opt",
        "app",
        "deps",
        "dev",
        "proc",
        "sys",
        "tmp",
        "run",
        "etc",
        "var/tmp",
        "runtime",
    ):
        items[folder] = ("d", None, 0)
    for path in ("etc/resolv.conf", "etc/hostname", "etc/hosts"):
        items.pop(path, None)
    items["etc/hosts"] = ("b", b"127.0.0.1 localhost\n::1 localhost\n", 0o644)
    items["etc/hostname"] = ("b", b"hermes-android\n", 0o644)
    items["etc/resolv.conf"] = ("b", b"", 0o644)
    items["etc/localtime"] = ("s", "../usr/share/zoneinfo/Etc/UTC", 0)
    # The mobile tool lives beside the upstream plugins. The pinned Hermes checkout stays untouched.
    for target, source, mode in mobile_files():
        items[target] = ("p", source, mode)
    dest = work / "runtime.tar.gz"
    count, stats = write_runtime_archive(dest, items)
    print(count, stats, dest.stat().st_size)


if __name__ == "__main__":
    main()
