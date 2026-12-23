"""Stream a reviewed APK to the temporary lab. Requires no directory mirror."""
import hashlib
import os
import struct
import tempfile
import zipfile
import zlib
from pathlib import Path

CHUNK = 1024 * 1024
MAX_BYTES = 1024 * CHUNK
NAMES = ("app-debug.apk", "app-debug-androidTest.apk")
RECORD = struct.Struct(">cII")


def digest(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def pieces(path):
    """Start a fresh block at each large compressed member, independent of ZIP padding."""
    length = path.stat().st_size
    if not 0 < length <= MAX_BYTES:
        raise ValueError("APK size outside transfer limits")
    cuts = {0, length}
    with path.open("rb") as source:
        with zipfile.ZipFile(source) as apk:
            for entry in apk.infolist():
                if entry.compress_size < 128 * 1024:
                    continue
                source.seek(entry.header_offset + 26)
                start = entry.header_offset + 30 + sum(struct.unpack("<HH", source.read(4)))
                end = start + entry.compress_size
                if not 0 < start < end < length:
                    raise ValueError("bad ZIP member range")
                cuts.update((start, end))
        start = 0
        for end in sorted(cuts):
            source.seek(start)
            while start < end:
                data = source.read(min(CHUNK, end - start))
                if not data:
                    raise ValueError("APK changed during read")
                yield start, data
                start += len(data)


def known_blocks(path, expected_digest):
    if not expected_digest or path.is_symlink() or not path.is_file() or digest(path) != expected_digest:
        return {}
    return {hashlib.sha256(data).hexdigest(): offset for offset, data in pieces(path)}


def send(path, stream, known):
    sent = reused = 0
    for _, data in pieces(path):
        offset = known.get(hashlib.sha256(data).hexdigest())
        if offset is not None:
            record = RECORD.pack(b"C", offset, len(data))
            reused += len(data)
        else:
            zipped = zlib.compress(data, level=1)
            if len(zipped) < len(data):
                record = RECORD.pack(b"Z", len(zipped), len(data)) + zipped
            else:
                record = RECORD.pack(b"D", len(data), len(data)) + data
        stream.write(record)
        sent += len(record)
    stream.write(RECORD.pack(b"E", 0, 0))
    return sent + RECORD.size, reused


def receive(path, stream, expected_digest, previous_digest):
    """Only install a new complete file after its final size and digest are known."""
    if path.name not in NAMES or path.is_symlink() or path.parent.is_symlink():
        raise ValueError("unexpected APK target")
    reuse = bool(previous_digest) and path.is_file() and digest(path) == previous_digest
    old = path.open("rb") if reuse else None
    partial = None
    total = 0
    hashed = hashlib.sha256()
    try:
        with tempfile.NamedTemporaryFile(dir=path.parent, prefix=".part-", delete=False) as writer:
            partial = Path(writer.name)
            while True:
                kind, arg, size = RECORD.unpack(stream.read(RECORD.size))
                if kind == b"E" and not size and not arg:
                    break
                total += size
                if not 0 < size <= CHUNK or total > MAX_BYTES:
                    raise ValueError("invalid block size")
                if kind == b"C" and old:
                    old.seek(arg)
                    data = old.read(size)
                elif kind == b"D" and size == arg:
                    data = stream.read(arg)
                elif kind == b"Z" and 0 < arg < size:
                    inflater = zlib.decompressobj()
                    data = inflater.decompress(stream.read(arg), size + 1)
                    if not inflater.eof or inflater.unused_data:
                        raise ValueError("incomplete block")
                else:
                    raise ValueError("invalid block or clean base unavailable")
                if len(data) != size:
                    raise ValueError("short block")
                writer.write(data)
                hashed.update(data)
            writer.flush()
            os.fsync(writer.fileno())
        if hashed.hexdigest() != expected_digest or not total or digest(partial) != expected_digest:
            raise ValueError("assembled APK hash mismatch")
        if old:
            old.close()
        os.replace(partial, path)
        return total
    finally:
        if old:
            old.close()
        if partial:
            partial.unlink(missing_ok=True)
