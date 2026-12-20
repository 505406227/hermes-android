"""Phone documents. Pure data in, OOXML out. No command, path, URL or formula execution."""
from __future__ import annotations

import hashlib
import io
import json
import os
import re
import secrets
import sys
from pathlib import Path

FORMATS = {"docx": "Word", "xlsx": "Excel", "pptx": "PowerPoint"}
ID = re.compile(r"[0-9a-f]{32}")
EXPORTS = Path("/home/phone/.hermes/android-exports")
MAX_INPUT = 1_000_000
MAX_OUTPUT = 12_000_000
_INVALID = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\ud800-\udfff\ufffe\uffff]")


def text(value, limit=32767):
    if not isinstance(value, (str, int, float, bool)):
        raise ValueError("text")
    result = _INVALID.sub("", str(value))
    if len(result) > limit:
        raise ValueError("length")
    return result


def lines(value):
    if isinstance(value, str):
        value = value.splitlines()
    if not isinstance(value, list) or not value:
        raise ValueError("empty")
    return [text(v) for v in value]


def table(value):
    if not isinstance(value, list) or not 1 <= len(value) <= 10000:
        raise ValueError("rows")
    if any(not isinstance(row, list) or not 1 <= len(row) <= 256 for row in value):
        raise ValueError("columns")
    if sum(map(len, value)) > 60000:
        raise ValueError("cells")
    return value


def word(data, title, stream):
    from docx import Document
    from docx.oxml.ns import qn
    from docx.shared import Pt, RGBColor

    doc = Document()
    doc.core_properties.title = title
    doc.core_properties.author = "Hermes Android"
    normal = doc.styles["Normal"]
    normal.font.name = "Aptos"
    normal.font.size = Pt(11)
    normal.element.rPr.rFonts.set(qn("w:eastAsia"), "Microsoft YaHei")
    for key in ("Title", "Heading 1", "Heading 2", "Heading 3"):
        doc.styles[key].font.color.rgb = RGBColor(30, 65, 121)
    doc.add_heading(title, 0)
    if not data.get("paragraphs") and not data.get("rows"):
        raise ValueError("empty")
    if data.get("paragraphs"):
        for line in lines(data["paragraphs"]):
            heading = re.match(r"^(#{1,3}) (.+)", line)
            if heading:
                doc.add_heading(heading[2], len(heading[1]))
            elif line.startswith(("- ", "* ")):
                doc.add_paragraph(line[2:], style="List Bullet")
            else:
                p = doc.add_paragraph()
                for index, part in enumerate(line.split("**")):
                    p.add_run(part).bold = bool(index % 2)
    if data.get("rows"):
        rows = table(data["rows"])
        t = doc.add_table(rows=len(rows), cols=max(map(len, rows)))
        t.style = "Light Shading Accent 1"
        for cells, values in zip(t.rows, rows):
            for cell, value in zip(cells.cells, values):
                cell.text = text(value) if value is not None else ""
    doc.save(stream)


def excel(data, title, stream):
    from openpyxl import Workbook
    from openpyxl.styles import Alignment, Font, PatternFill
    from openpyxl.utils import get_column_letter

    wb = Workbook()
    wb.properties.creator = "Hermes Android"
    wb.properties.title = title
    wb.remove(wb.active)
    sheets = data.get("sheets", [{"name": title, "rows": data.get("rows")}])
    if not isinstance(sheets, list) or not 1 <= len(sheets) <= 16:
        raise ValueError("sheets")
    header = PatternFill("solid", fgColor="204279")
    ink = Font(bold=True, color="FFFFFF")
    alt = PatternFill("solid", fgColor="F1F5FC")
    align = Alignment(vertical="center", wrap_text=True)
    for sheet in sheets:
        name = re.sub(r"[/\\*?:\[\]]", " ", text(sheet.get("name", title))).strip(" '")[:31]
        ws = wb.create_sheet(name or "Sheet")
        rows = table(sheet["rows"])
        widths = [10] * max(map(len, rows))
        for r, row in enumerate(rows, 1):
            for c, value in enumerate(row, 1):
                cell = ws.cell(r, c)
                if isinstance(value, (int, float, bool)) or value is None:
                    cell.value = value
                else:
                    cell.value = text(value)
                    cell.data_type = "s"  # Never promote model text or pasted data to a formula.
                if r == 1:
                    cell.fill = header
                    cell.font = ink
                elif r % 2:
                    cell.fill = alt
                cell.alignment = align
                widths[c - 1] = min(48, max(widths[c - 1], 3 + sum(2 if ord(ch) > 255 else 1 for ch in str(value))))
        for c, width in enumerate(widths, 1):
            ws.column_dimensions[get_column_letter(c)].width = width
        ws.row_dimensions[1].height = 26
        if len(rows) > 1:
            ws.freeze_panes = "A2"
            ws.auto_filter.ref = ws.dimensions
    wb.save(stream)


def deck(data, title, stream):
    from pptx import Presentation
    from pptx.dml.color import RGBColor
    from pptx.enum.shapes import MSO_SHAPE
    from pptx.util import Inches, Pt

    slides = data.get("slides")
    if not isinstance(slides, list) or not 1 <= len(slides) <= 80:
        raise ValueError("slides")
    prs = Presentation()
    prs.core_properties.title = title
    prs.core_properties.author = "Hermes Android"
    prs.slide_width, prs.slide_height = Inches(13.333), Inches(7.5)
    for index, item in enumerate(slides, 1):
        slide = prs.slides.add_slide(prs.slide_layouts[6])
        bar = slide.shapes.add_shape(MSO_SHAPE.RECTANGLE, 0, 0, Inches(.18), prs.slide_height)
        bar.fill.solid()
        bar.fill.fore_color.rgb = RGBColor(49, 98, 217)
        bar.line.fill.background()

        def box(content, top, height, size, color, bold=False):
            shape = slide.shapes.add_textbox(Inches(.82), Inches(top), Inches(11.8), Inches(height))
            frame = shape.text_frame
            frame.word_wrap = True
            frame.text = content
            for p in frame.paragraphs:
                p.font.size = Pt(size)
                p.font.name = "Aptos"
                p.font.bold = bold
                p.font.color.rgb = RGBColor(*color)
                p.space_after = Pt(12)

        heading = text(item.get("title", title), 140)
        body = "\n".join(lines(item.get("points", item.get("body"))))
        box(heading, .47, 1.24, 32 if len(heading) < 28 else 23, (27, 57, 106), True)
        box(body, 1.91, 4.8, 22 if len(body) < 200 else 16, (33, 42, 60))
        box(f"{index:02}    /    {len(slides):02}", 6.89, .35, 12, (48, 98, 204), True)
    prs.save(stream)


def render(data):
    if not isinstance(data, dict) or len(json.dumps(data, ensure_ascii=False).encode()) > MAX_INPUT:
        raise ValueError("size")
    fmt = data["format"]
    title = text(data["title"], 128).strip()
    if not title or fmt not in FORMATS:
        raise ValueError("document")
    stream = io.BytesIO()
    {"docx": word, "xlsx": excel, "pptx": deck}[fmt](data, title, stream)
    if stream.tell() > MAX_OUTPUT:
        raise ValueError("output")
    return stream.getvalue()


def extract(blob, fmt):
    stream = io.BytesIO(blob)
    if fmt == "docx":
        from docx import Document
        doc = Document(stream)
        return {
            "paragraphs": [p.text for p in doc.paragraphs],
            "tables": [[[c.text for c in row.cells] for row in t.rows] for t in doc.tables],
        }
    if fmt == "pptx":
        from pptx import Presentation
        return {"slides": [[s.text for s in slide.shapes if s.has_text_frame] for slide in Presentation(stream).slides]}
    if fmt == "xlsx":
        from openpyxl import load_workbook
        book = load_workbook(stream, read_only=True, data_only=True, keep_links=False)
        try:
            return {"sheets": [{"name": ws.title, "rows": list(ws.values)} for ws in book.worksheets]}
        finally:
            book.close()
    raise ValueError("format")


def current_scope():
    # Never accept a profile, session or owner from model arguments. In the
    # multiplexed gateway the process-wide HERMES_SESSION_* mirror can be stale.
    from gateway.session_context import bound_session_env
    account = os.environ.get("PHONE_EXPORT_OWNER", "")
    profile = bound_session_env("HERMES_SESSION_PROFILE")
    session = bound_session_env("HERMES_SESSION_ID")
    if (not re.fullmatch("[a-f0-9]{64}", account)
            or not re.fullmatch("[a-z0-9][a-z0-9_-]{0,63}", profile)
            or profile in ("all", "current")
            or not isinstance(session, str) or not 1 <= len(session) <= 256
            or not session.strip() or session.startswith("group:")
            or any(ord(c) < 32 for c in session)):
        raise ValueError("unbound document")
    return {"account": account, "profile": profile, "session": session}


def store(data):
    scope = current_scope()
    content = render(data)
    fmt = data["format"]
    # Issue a file card only after reopening the bytes, never from a model-authored path.
    extract(content, fmt)
    EXPORTS.mkdir(parents=True, exist_ok=True, mode=0o700)
    if EXPORTS.is_symlink():
        raise ValueError("directory")
    key = secrets.token_hex(16)
    document = EXPORTS / f"{key}.{fmt}"
    with document.open("xb") as out:
        out.write(content)
    info = {"format": fmt, "title": data["title"], "bytes": len(content)}
    metadata = {**info, "scope": scope, "sha256": hashlib.sha256(content).hexdigest()}
    with (EXPORTS / f"{key}.json").open("x", encoding="utf-8") as out:
        json.dump(metadata, out, ensure_ascii=False)
    fence = chr(96) * 3
    return {**info, "id": key, "attach_to_reply_verbatim": f"{fence}hermes-file\n{key}\n{fence}"}


def read(key):
    if not ID.fullmatch(key):
        raise ValueError("id")
    scope = current_scope()
    meta = EXPORTS / f"{key}.json"
    if EXPORTS.is_symlink() or meta.is_symlink() or not meta.is_file() or meta.stat().st_size > 4096:
        raise ValueError("metadata")
    info = json.loads(meta.read_text(encoding="utf-8"))
    # Unattributed legacy documents remain available to their human owner in
    # the phone's personal files section. Never grant them to a conversation.
    if info.get("scope") != scope:
        raise ValueError("scope")
    fmt = info["format"]
    if fmt not in FORMATS:
        raise ValueError("format")
    document = EXPORTS / f"{key}.{fmt}"
    if document.is_symlink() or not document.is_file() or not 1 <= document.stat().st_size <= MAX_OUTPUT:
        raise ValueError("document")
    content = document.read_bytes()
    if len(content) != info["bytes"] or hashlib.sha256(content).hexdigest() != info.get("sha256"):
        raise ValueError("changed document")
    return extract(content, fmt)


if __name__ == "__main__":
    sys.path.insert(0, "/deps")
    request = sys.stdin.buffer.read(MAX_INPUT + 1)
    if len(request) > MAX_INPUT:
        raise ValueError("size")
    sys.stdout.buffer.write(render(json.loads(request)))
