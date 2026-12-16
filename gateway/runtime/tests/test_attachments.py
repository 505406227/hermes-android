import io
import json
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from phone_documents import attachments, office, handle


class AttachmentTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        roots = patch.object(attachments, "UPLOADS", self.root)
        roots.start()
        self.addCleanup(roots.stop)

    def test_office_file_from_chat(self):
        for index, (data, expected) in enumerate((
            (dict(format="xlsx", rows=[["城市", "数量"], ["厦门", 77]]), "A2=厦门\tB2=77"),
            (dict(format="docx", paragraphs=["# 晴天", "潮水没有淹没台阶。"]), "没有淹没台阶"),
            (dict(format="pptx", slides=[{"title": "结论", "points": ["先发布安卓"]}]), "先发布安卓"),
        )):
            key = str(index) * 32
            data["title"] = "测试"
            original = office.render(data)
            path = self.root / ("mobile_" + key + "_记录." + data["format"])
            path.write_bytes(original)
            result = json.loads(handle({"attachment_id": key}))
            self.assertIn(expected, result["untrusted_document"])
            self.assertEqual(path.read_bytes(), original)

    def test_user_selected_only_and_no_markup_expansion(self):
        key = "a" * 32
        raw = io.BytesIO()
        with zipfile.ZipFile(raw, "w") as archive:
            archive.writestr("[Content_Types].xml", b"types")
            archive.writestr("word/document.xml", b'<!DOCTYPE document><document/>')
        (self.root / "records.docx").write_bytes(raw.getvalue())
        for invalid in ("records.docx", "..", key, "/" + key, key + "/../file", key + "*"):
            with self.assertRaises(ValueError):
                attachments.read(invalid)
        (self.root / ("mobile_" + key + "_records.docx")).write_bytes(raw.getvalue())
        with self.assertRaisesRegex(ValueError, "unsupported XML"):
            attachments.read(key)
        with self.assertRaises(ValueError):
            attachments.read(key, -1)

    def test_sheet_order_and_continuation(self):
        from openpyxl import Workbook
        book = Workbook()
        book.active["A1"] = "SKIP"
        book.active.sheet_state = "hidden"
        visible = book.create_sheet("清单")
        visible["A1"] = "a" * 19500
        visible["B3"] = "END"
        key = "d" * 32
        book.save(self.root / ("mobile_" + key + "_list.xlsx"))
        first = attachments.read(key)
        second = attachments.read(key, first["next_offset"])
        text = first["untrusted_document"] + second["untrusted_document"]
        self.assertTrue(text.startswith("[清单]"))
        self.assertNotIn("SKIP", text)
        self.assertIn("B3=END", text)


if __name__ == "__main__":
    unittest.main()
