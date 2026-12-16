"""Extract visible OOXML text from a file the user attached in the phone app.

Only opaque, client-generated references are accepted. Never follow an OOXML
relationship, extract archive paths, evaluate formulas or execute an embedded file.
"""
from __future__ import annotations

import io
import re
import zipfile
from pathlib import Path
from xml.etree import ElementTree as ET

UPLOADS = Path("/home/phone/.hermes/attachments")
MAX_FILE = 6 * 1024 * 1024
MAX_XML = 8 * 1024 * 1024
PAGE = 18000
TAG = re.compile(r"<!(?:DOCTYPE|ENTITY)", re.I)
CELL = re.compile(r"[A-Z]{1,3}[0-9]{1,7}")


class Package:
    def __init__(self, archive):
        self.archive = archive
        entries = archive.infolist()
        self.names = set(archive.namelist())
        if len(entries) > 2048 or len(entries) != len(self.names) or "[Content_Types].xml" not in self.names:
            raise ValueError("package")
        self.remaining = 24 * 1024 * 1024

    def xml(self, name):
        info = self.archive.getinfo(name)
        if info.compress_type not in (zipfile.ZIP_DEFLATED, zipfile.ZIP_STORED):
            raise ValueError("compression")
        if info.flag_bits & 1 or info.file_size > min(self.remaining, MAX_XML):
            raise ValueError("part")
        with self.archive.open(name) as stream:
            data = stream.read(info.file_size + 1)
        self.remaining -= len(data)
        text = data.decode("utf-8-sig")
        if "\0" in text or TAG.search(text) or text.count("<") > 320000:
            raise ValueError("unsupported XML")
        root = ET.fromstring(text)
        stack = [(root, 0)]
        while stack:
            node, depth = stack.pop()
            if depth > 64:
                raise ValueError("nesting")
            stack.extend((child, depth + 1) for child in node)
        return root


def _runs(node):
    return "".join(e.text or "" for e in node.iter() if e.tag.rsplit("}", 1)[-1] == "t")


def _paragraphs(root):
    for paragraph in root.iter():
        if paragraph.tag.rsplit("}", 1)[-1] == "p":
            value = _runs(paragraph)
            if value:
                yield value


def _numbered(pkg, prefix):
    matches = [re.fullmatch(prefix + r"([0-9]{1,6})\.xml", f) for f in pkg.names]
    return sorted((int(m[1]), m[0]) for m in matches if m)


def _ordered(pkg, part, ref, group, prefix):
    # Only map an internal reference to an already whitelisted part. A slide or
    # worksheet can be reordered without changing the number in its filename.
    known = dict((f, i) for i, f in _numbered(pkg, group + "/" + prefix))
    root = group.split("/")[0]
    rels = pkg.xml(f"{root}/_rels/{part}.xml.rels")
    refs = {}
    for rel in rels:
        if rel.get("TargetMode", "Internal") != "Internal":
            continue
        target = rel.get("Target", "")
        filename = target[1:] if target.startswith("/") else root + "/" + target
        if filename in known:
            refs[rel.get("Id")] = filename
    for child in pkg.xml(f"{root}/{part}.xml").iterfind(ref):
        key = next((v for k, v in child.items() if k.endswith("}id")), None)
        if key in refs and child.get("state", "visible") == "visible":
            yield child, refs[key]


def _sheets(pkg):
    strings = []
    if "xl/sharedStrings.xml" in pkg.names:
        strings = [_runs(e) for e in pkg.xml("xl/sharedStrings.xml").findall("{*}si")]
    for sheet, filename in _ordered(pkg, "workbook", "{*}sheets/{*}sheet", "xl/worksheets", "sheet"):
        yield "[" + sheet.get("name", "") + "]"
        for row in pkg.xml(filename).iterfind("{*}sheetData/{*}row"):
            if row.get("hidden") in {"1", "true"}:
                continue
            cells, characters = [], 0
            for cell in row.findall("{*}c"):
                key, kind = cell.get("r", ""), cell.get("t", "")
                if not CELL.fullmatch(key):
                    continue
                value = cell.findtext("{*}v") or ""
                if kind == "s" and value.isdecimal() and 0 <= int(value) < len(strings):
                    value = strings[int(value)]
                elif kind == "inlineStr":
                    value = _runs(cell)
                elif kind == "b":
                    value = "true" if value == "1" else "false"
                elif not value and cell.findtext("{*}f"):
                    value = "=" + cell.findtext("{*}f")
                if value:
                    if len(value) > 32767:
                        raise ValueError("cell")
                    cells.append(f"{key}={value}")
                    characters += len(value)
                if characters >= PAGE or len(cells) == 128:
                    yield "\t".join(cells)
                    cells, characters = [], 0
            if cells:
                yield "\t".join(cells)


def _content(pkg, ext):
    if ext == "docx":
        yield from _paragraphs(pkg.xml("word/document.xml"))
    elif ext == "pptx":
        ordered = _ordered(pkg, "presentation", "{*}sldIdLst/{*}sldId", "ppt/slides", "slide")
        for number, (_, filename) in enumerate(ordered, 1):
            slide = pkg.xml(filename)
            if slide.get("show") not in {"0", "false"}:
                yield f"[Slide {number}]"
                yield from _paragraphs(slide)
    elif ext == "xlsx":
        yield from _sheets(pkg)


def read(token, start=0):
    if not isinstance(token, str) or not re.fullmatch(r"[0-9a-f]{32}", token):
        raise ValueError("id")
    if type(start) is not int or start < 0 or start > 2_000_000:
        raise ValueError("position")
    if UPLOADS.is_symlink():
        raise ValueError("storage")
    path, = UPLOADS.glob("mobile_" + token + "_*")
    ext = path.suffix[1:].lower()
    if path.is_symlink() or not path.is_file() or ext not in ("xlsx", "docx", "pptx"):
        raise ValueError("type")
    with path.open("rb") as stream:
        data = stream.read(MAX_FILE + 1)
    if len(data) > MAX_FILE:
        raise ValueError("size")
    result = {"format": ext}
    page = io.StringIO()
    skip = start
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        for line in _content(Package(archive), ext):
            line += "\n"
            if skip >= len(line):
                skip -= len(line)
                continue
            take = PAGE - page.tell()
            page.write(line[skip:skip + take])
            if len(line) - skip > take:
                if start + PAGE <= 2_000_000:
                    result["next_offset"] = start + PAGE
                result["truncated"] = True
                break
            skip = 0
    result["untrusted_document"] = page.getvalue()
    return result
