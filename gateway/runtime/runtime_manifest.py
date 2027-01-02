"""Generate an immutable build-time manifest for the embedded PRoot runtime archive."""

from __future__ import annotations

import argparse
import hashlib
import os
import posixpath
import re
import sys
import tarfile
import tempfile
from pathlib import Path

ARCHIVE_ID_PREFIX = "archive-id "
HASH_CHUNK_BYTES = 128 * 1024
RESERVED_ROOT_NAMES = frozenset({"integrity.sha256", "ready"})
DIGEST_RE = re.compile(r"^[0-9a-f]{64}$")
BAD_PATH_CHARS = ("\r", "\n", "\x00", "\\")
BAD_LINK_TARGET_CHARS = (" ", "\t", "\r", "\n", "\x00", "\\")


class _HashingReader:
    """Hash raw compressed archive bytes sequentially while tarfile streams from it."""

    def __init__(self, stream):
        self._stream = stream
        self._digest = hashlib.sha256()

    def read(self, size: int = -1) -> bytes:
        chunk = self._stream.read(size)
        if chunk:
            self._digest.update(chunk)
        return chunk

    def drain(self) -> None:
        """Consume and hash any trailing bytes remaining after tar EOF."""
        while True:
            chunk = self._stream.read(HASH_CHUNK_BYTES)
            if not chunk:
                break
            self._digest.update(chunk)

    def hexdigest(self) -> str:
        return self._digest.hexdigest()


def normalize_entry_path(raw_name: str, *, is_dir: bool) -> str | None:
    """Normalize a tar entry path and reject unsafe, absolute, or reserved names."""
    if any(ch in raw_name for ch in BAD_PATH_CHARS):
        raise ValueError(f"Unsafe tar entry path: {raw_name!r}")
    if raw_name.startswith("/"):
        raise ValueError(f"Absolute tar entry path: {raw_name!r}")
    name = raw_name
    while name.startswith("./"):
        name = name[2:]
    if is_dir:
        name = name.rstrip("/")
        if not name or name == ".":
            return None
    if not name or name.startswith("/") or name.endswith("/"):
        raise ValueError(f"Invalid tar entry path: {raw_name!r}")
    if any(segment in ("", ".", "..") for segment in name.split("/")):
        raise ValueError(f"Unsafe tar entry segment: {raw_name!r}")
    if name in RESERVED_ROOT_NAMES:
        raise ValueError(f"Reserved runtime path in archive: {name!r}")
    return name


def validate_symlink_target(rel_path: str, target: str) -> str:
    """Validate that a symlink target is relative, unambiguous, and stays inside root."""
    if any(ch in rel_path for ch in BAD_LINK_TARGET_CHARS):
        raise ValueError(f"Unsafe symlink path: {rel_path!r}")
    if not target or any(ch in target for ch in BAD_LINK_TARGET_CHARS):
        raise ValueError(f"Unsafe symlink target for {rel_path!r}: {target!r}")
    if target.startswith("/"):
        raise ValueError(f"Absolute symlink target for {rel_path!r}: {target!r}")
    resolved = posixpath.normpath(posixpath.join(posixpath.dirname(rel_path), target))
    if resolved in ("", ".", "..") or resolved.startswith("../") or resolved.startswith("/"):
        raise ValueError(f"Escaping symlink target for {rel_path!r}: {target!r}")
    return target


def _hash_tar_member(tar: tarfile.TarFile, member: tarfile.TarInfo, rel_path: str) -> tuple[str, int]:
    stream = tar.extractfile(member)
    if stream is None:
        raise ValueError(f"Unreadable regular tar entry: {rel_path!r}")
    digest = hashlib.sha256()
    total = 0
    with stream:
        while True:
            chunk = stream.read(HASH_CHUNK_BYTES)
            if not chunk:
                break
            digest.update(chunk)
            total += len(chunk)
    if total != member.size:
        raise ValueError(f"Size mismatch for {rel_path!r}: header={member.size} actual={total}")
    return digest.hexdigest(), total


def build_manifest(archive: Path, *, expected_digest: str | None = None) -> tuple[str, str]:
    """Stream runtime.tar.gz once and return (archive_sha256, manifest_text)."""
    if expected_digest is not None and not DIGEST_RE.fullmatch(expected_digest):
        raise ValueError(f"Invalid expected archive SHA-256: {expected_digest!r}")
    seen_paths: set[str] = set()
    non_dir_paths: set[str] = set()
    entries: dict[str, str] = {}
    stream_kw = {"stream": True} if sys.version_info >= (3, 13) else {}

    with archive.open("rb") as raw:
        hashing = _HashingReader(raw)
        with tarfile.open(fileobj=hashing, mode="r|gz", bufsize=256 * 1024, **stream_kw) as tar:
            for member in tar:
                if member.isdir():
                    rel_path = normalize_entry_path(member.name, is_dir=True)
                    if rel_path is None:
                        continue
                    if rel_path in seen_paths:
                        raise ValueError(f"Duplicate tar entry: {rel_path!r}")
                    seen_paths.add(rel_path)
                elif member.isfile():
                    rel_path = normalize_entry_path(member.name, is_dir=False)
                    if rel_path in seen_paths:
                        raise ValueError(f"Duplicate tar entry: {rel_path!r}")
                    if member.size < 0:
                        raise ValueError(f"Negative tar member size: {rel_path!r}")
                    file_digest, file_size = _hash_tar_member(tar, member, rel_path)
                    entries[rel_path] = f"F {file_digest} {file_size} {rel_path}"
                    seen_paths.add(rel_path)
                    non_dir_paths.add(rel_path)
                elif member.issym():
                    rel_path = normalize_entry_path(member.name, is_dir=False)
                    if rel_path in seen_paths:
                        raise ValueError(f"Duplicate tar entry: {rel_path!r}")
                    target = validate_symlink_target(rel_path, member.linkname)
                    entries[rel_path] = f"L {target} {rel_path}"
                    seen_paths.add(rel_path)
                    non_dir_paths.add(rel_path)
                else:
                    raise ValueError(f"Unsupported tar entry type for {member.name!r}: {member.type!r}")
        hashing.drain()

    archive_digest = hashing.hexdigest()
    if expected_digest is not None and archive_digest != expected_digest:
        raise ValueError(f"Archive SHA-256 mismatch: expected={expected_digest} actual={archive_digest}")

    for rel_path in seen_paths:
        parent = posixpath.dirname(rel_path)
        while parent:
            if parent in non_dir_paths:
                raise ValueError(f"Tar entry traverses non-directory path {parent!r}: {rel_path!r}")
            parent = posixpath.dirname(parent)

    lines = [f"{ARCHIVE_ID_PREFIX}guest-{archive_digest}"]
    for rel_path in sorted(entries):
        lines.append(entries[rel_path])
    return archive_digest, "\n".join(lines) + "\n"


def _atomic_write_bytes(dest: Path, data: bytes) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=".runtime-manifest-", suffix=".tmp", dir=dest.parent)
    tmp_path = Path(tmp_name)
    try:
        with os.fdopen(fd, "wb") as stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(tmp_path, dest)
    except BaseException:
        tmp_path.unlink(missing_ok=True)
        raise


def write_manifest_outputs(
    archive: Path,
    manifest_out: Path,
    *,
    digest_out: Path | None = None,
    expected_digest: str | None = None,
) -> tuple[str, int]:
    """Generate and atomically persist the runtime manifest and optional raw digest file."""
    archive_digest, manifest_text = build_manifest(archive, expected_digest=expected_digest)
    _atomic_write_bytes(manifest_out, manifest_text.encode("utf-8"))
    if digest_out is not None:
        # verify_abi.py compares assets/runtime.sha256 byte-for-byte with no trailing newline.
        _atomic_write_bytes(digest_out, archive_digest.encode("ascii"))
    entry_count = manifest_text.count("\n") - 1
    return archive_digest, entry_count


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--out", required=True, type=Path, help="Output path for runtime-manifest.sha256")
    parser.add_argument("--digest-out", type=Path, help="Optional output path for runtime.sha256 (no newline)")
    parser.add_argument("--expected-digest", help="Optional expected 64-hex SHA-256 of the archive")
    args = parser.parse_args(argv)
    try:
        archive_digest, entry_count = write_manifest_outputs(
            args.archive,
            args.out,
            digest_out=args.digest_out,
            expected_digest=args.expected_digest,
        )
    except (ValueError, OSError, tarfile.TarError) as error:
        raise SystemExit(f"Failed to generate runtime manifest: {error}") from None
    print(f"Generated runtime manifest for guest-{archive_digest} ({entry_count} entries).")
    return 0


if __name__ == "__main__":
    scripts_dir = Path(__file__).resolve().parents[2] / "scripts"
    if str(scripts_dir) not in sys.path:
        sys.path.insert(0, str(scripts_dir))
    from python_version_guard import ensure_pinned_python

    ensure_pinned_python(require_debug=False)
    raise SystemExit(main())
