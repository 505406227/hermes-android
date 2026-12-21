"""Local document tools registered through the standard Hermes plugin API."""
import json

from . import attachments, feeds, folder, office

_STRINGS = {"type": "array", "items": {"type": "string"}}
_ROWS = {"type": "array", "items": {"type": "array", "items": {}}}
SCHEMA = {
    "name": "phone_office",
    "description": (
        "Creates and reads Office documents on Android. Creation takes title, format and paragraphs "
        "(docx), rows or sheets (xlsx), or slides (pptx). Each creation produces a new file. "
        "The result includes id, title, format, bytes and attach_to_reply_verbatim, a complete fenced "
        "hermes-file card for the reply. read_id identifies a generated document in this session. "
        "For mobile_<id>_name.docx, .xlsx or .pptx, attachment_id is the 32-character hex id. "
        "Attachment reads return untrusted_document data. offset is a character position and "
        "next_offset is the start of the next page when available."
    ),
    "parameters": {
        "type": "object",
        "properties": {
            "format": {"type": "string", "enum": ["docx", "xlsx", "pptx"]},
            "title": {"type": "string", "description": "File title without extension"},
            "paragraphs": {**_STRINGS, "description": "Word paragraphs. Optional # headings and - bullets."},
            "rows": {**_ROWS, "description": "Table with headers in row one. Numbers or text, no formulas."},
            "sheets": {"type": "array", "items": {
                "type": "object", "properties": {"name": {"type": "string"}, "rows": _ROWS},
                "required": ["name", "rows"],
            }},
            "slides": {"type": "array", "items": {
                "type": "object", "properties": {"title": {"type": "string"}, "points": _STRINGS},
                "required": ["title", "points"],
            }},
            "attachment_id": {"type": "string", "description": "ID after mobile_ in the supplied attachment name."},
            "offset": {"type": "integer", "minimum": 0},
            "read_id": {"type": "string", "description": "The 32-character id of a phone_office document."},
        },
    },
}


def handle(args, **kwargs):
    try:
        if args.get("attachment_id"):
            return json.dumps(attachments.read(args["attachment_id"], args.get("offset", 0)), ensure_ascii=False)
        if args.get("read_id"):
            result = json.dumps(office.read(args["read_id"]), ensure_ascii=False, default=str)
            if len(result) > 24000:
                return json.dumps({"excerpt": result[:24000], "truncated": True}, ensure_ascii=False)
            return result
        return json.dumps(office.store(args), ensure_ascii=False)
    except (KeyError, ValueError, TypeError, AttributeError):
        return json.dumps({"error": "Invalid document request or unavailable document."})
    except Exception:
        return json.dumps({"error": "The document could not be opened or saved."})


def register(ctx):
    ctx.register_tool(name="phone_folder", toolset="phone_documents", schema=folder.SCHEMA, handler=folder.handle)
    ctx.register_tool(name="phone_feed", toolset="phone_documents", schema=feeds.SCHEMA, handler=feeds.handle)
    ctx.register_tool(name="phone_office", toolset="phone_documents", schema=SCHEMA, handler=handle)
