"""Round-trip the phone skill with the pinned upstream documents dependencies."""
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from types import ModuleType
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import phone_documents
from phone_documents import office


class OfficeTests(unittest.TestCase):
    def setUp(self):
        self.bound = {"HERMES_SESSION_PROFILE": "rose", "HERMES_SESSION_ID": "session-one"}
        context = ModuleType("gateway.session_context")
        context.bound_session_env = lambda key: self.bound.get(key, "")
        self.enterContext(patch.dict(sys.modules, {"gateway.session_context": context}))
        self.enterContext(patch.dict(os.environ, {"PHONE_EXPORT_OWNER": "a" * 64}))

    def test_open_delete_and_invalid_paths(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(office, "EXPORTS", Path(temp)):
            data = {"format": "docx", "title": "测试日记", "paragraphs": ["# 计划", "今天的**成果**", "- 下一步"]}
            created = json.loads(phone_documents.handle(data))
            self.assertIn("hermes-file", created["attach_to_reply_verbatim"])
            self.assertEqual(["测试日记", "计划", "今天的成果", "下一步"], office.read(created["id"])["paragraphs"])
            self.assertIn("error", json.loads(phone_documents.handle({"read_id": "../config.yaml"})))
            self.assertIn("error", json.loads(phone_documents.handle({**data, "paragraphs": []})))

    def test_office_read_is_bound_to_the_phone_profile_and_physical_session(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(office, "EXPORTS", Path(temp)):
            forged = {"account": "b" * 64, "profile": "other", "session": "other"}
            data = {"format": "docx", "title": "计划", "paragraphs": ["周一"], "scope": forged}
            created = json.loads(phone_documents.handle(data))
            self.assertNotIn("scope", created)
            key = created["id"]
            meta = Path(temp) / f"{key}.json"
            info = json.loads(meta.read_text(encoding="utf-8"))
            self.assertEqual(info["scope"]["profile"], "rose")
            self.assertEqual(info["scope"]["session"], "session-one")
            self.assertIn("paragraphs", json.loads(phone_documents.handle({"read_id": key})))
            for field in ("HERMES_SESSION_ID", "HERMES_SESSION_PROFILE"):
                with patch.dict(self.bound, {field: "other"}):
                    self.assertIn("error", json.loads(phone_documents.handle({"read_id": key, "scope": info["scope"]})))
                with patch.dict(self.bound, {field: ""}), patch.dict(os.environ, {field: "rose"}):
                    self.assertIn("error", json.loads(phone_documents.handle(data)))
            with patch.dict(os.environ, {"PHONE_EXPORT_OWNER": "b" * 64}):
                self.assertIn("error", json.loads(phone_documents.handle({"read_id": key})))
            document = Path(temp) / f"{key}.docx"
            before = document.read_bytes()
            document.write_bytes(b"X" + before[1:])
            with self.assertRaisesRegex(ValueError, "changed"):
                office.read(key)
            document.write_bytes(before)
            meta.write_text(json.dumps({k: info[k] for k in ("title", "format", "bytes")}), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "scope"):
                office.read(key)
            self.assertEqual(document.read_bytes(), before)

    def test_word_table(self):
        doc = {"format": "docx", "title": "记录", "rows": [["色彩", "重量"], ["靛蓝", 23]]}
        self.assertEqual(["靛蓝", "23"], office.extract(office.render(doc), "docx")["tables"][0][1])

    def test_excel_numeric_values_and_inert_strings(self):
        rows = [["品类", "数量"], ["=2+2", 21], ["苹果", 3.5], ["001", -2]]
        data = {"format": "xlsx", "title": "清单", "sheets": [
            {"name": "库存", "rows": rows}, {"name": "次日", "rows": [["明天"], ["再来"]]}]}
        book = office.extract(office.render(data), "xlsx")
        self.assertEqual(["库存", "次日"], [v["name"] for v in book["sheets"]])
        self.assertEqual(rows, list(map(list, book["sheets"][0]["rows"])))

    def test_powerpoint(self):
        data = {"format": "pptx", "title": "回顾", "slides": [
            {"title": "春", "points": ["梨花", "小雨"]}, {"title": "夏", "points": ["荷塘", "晴"]}]}
        slides = office.extract(office.render(data), "pptx")["slides"]
        self.assertEqual(2, len(slides))
        self.assertIn("小雨", "".join(slides[0]))
        self.assertIn("夏", slides[1])

    def test_unsupported(self):
        for doc in [{"format": "xlsm", "title": "bad"}, {"format": "xlsx", "title": "bad", "rows": [[]]}]:
            with self.assertRaises(ValueError):
                office.render(doc)


if __name__ == "__main__":
    unittest.main()
