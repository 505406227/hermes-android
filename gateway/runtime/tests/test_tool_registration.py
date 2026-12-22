"""Serialized tool definitions and application-owned result formats."""
import json
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import phone_documents


class RegisteredToolsTest(unittest.TestCase):
    def setUp(self):
        calls = []
        phone_documents.register(SimpleNamespace(register_tool=lambda **tool: calls.append(tool)))
        self.assertEqual(len(calls), 3)
        self.tools = {tool["name"]: tool for tool in calls}

    def test_serialized_definitions_preserve_parameters_and_describe_result_fields(self):
        contracts = {
            "phone_folder": ({"action", "path", "content", "command"}, ["action"],
                             ("output", "exit_code", "truncated", "error")),
            "phone_feed": ({"url", "limit"}, ["url"],
                           ("title", "untrusted_text", "truncated", "feed", "untrusted_entries", "error")),
            "phone_office": ({"format", "title", "paragraphs", "rows", "sheets", "slides",
                              "attachment_id", "offset", "read_id"}, [],
                             ("attach_to_reply_verbatim", "hermes-file", "untrusted_document", "next_offset")),
        }
        self.assertEqual(set(self.tools), set(contracts))
        for name, (parameters, required, results) in contracts.items():
            tool = self.tools[name]
            self.assertEqual(tool["toolset"], "phone_documents")
            schema = json.loads(json.dumps(tool["schema"]))
            self.assertEqual(schema["name"], name)
            self.assertEqual(set(schema["parameters"]["properties"]), parameters)
            self.assertEqual(schema["parameters"].get("required", []), required)
            for field in results:
                self.assertIn(field, schema["description"])
        folder_desc = self.tools["phone_folder"]["schema"]["description"].lower()
        self.assertNotIn("requires confirmation for writes", folder_desc)
        self.assertIn("scoped grant", folder_desc)

    def test_rejected_inputs_return_facts_without_disclosing_the_input(self):
        office = self.tools["phone_office"]["handler"]
        self.assertEqual(json.loads(office({"attachment_id": "../not-an-id"})),
                         {"error": "Invalid document request or unavailable document."})
        feed = self.tools["phone_feed"]["handler"]
        self.assertEqual(json.loads(feed({"url": "not-https"})),
                         {"error": "链接不符合公开、无密钥的 HTTPS 地址要求。"})


if __name__ == "__main__":
    unittest.main()
