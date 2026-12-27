"""Small, independent fixtures for the copy audit. Run with python scripts/test_ui_copy_audit.py."""

from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

if __package__:
    from . import ui_copy_audit as audit
else:
    import ui_copy_audit as audit


class UiCopyAuditTest(unittest.TestCase):
    def setUp(self):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        for key, value in (("KT_DIR", self.root), ("XML_DIRS", [self.root / "values", self.root / "values-ar"])):
            change = patch.object(audit, key, value)
            change.start()
            self.addCleanup(change.stop)

    def write(self, relative, text):
        output = self.root / relative
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(text, encoding="utf-8")

    def test_string_resources_in_named_value_files(self):
        self.write(
            "values/phone_assist_strings.xml",
            '<resources><string name="first">即时<b>生效</b></string>'
            '<string name="second">其他选项</string></resources>',
        )
        self.write(
            "values-ar/workspace_widget.xml",
            '<resources><string name="widget">يتبع لغة نظام Android</string></resources>',
        )
        self.write("values/strings.xml", '<resources><string name="parity_preset_scope">即时生效</string></resources>')
        self.write("values/colors.xml", '<resources><color name="red">#FFFF0000</color></resources>')
        rows = {e["loc"]: e["flagged"] for e in audit.collect_xml_entries()}
        self.assertEqual({"first": True, "second": False, "widget": True, "parity_preset_scope": False}, rows)

    def test_short_map_keys_do_not_hide_the_next_literal(self):
        self.write("Menu.kt", 'val actions = mapOf("a" to "即时生效", "b" to "无需重启")')
        labels = [e["text"] for e in audit.collect_kt_entries() if e["flagged"]]
        self.assertEqual(["即时生效", "无需重启"], labels)

    def test_hardcoded_english_and_arabic_are_checked_in_kotlin(self):
        self.write(
            "Menu.kt",
            'val en = "Canceling keeps your setup and chats"\n'
            'val ar = "يتبع لغة نظام Android"\n'
            'val ok = "Choose a language"\n',
        )
        hits = [e["loc"] for e in audit.collect_kt_entries() if e["flagged"]]
        self.assertEqual(["L1", "L2"], hits)

    def test_multiline_raw_text_keeps_its_start_line_and_regex_is_skipped(self):
        self.write(
            "Menu.kt",
            'val code = Regex("即时生效")\n'
            'val intro = """第一行\n无需重启\n最后一行"""\n'
            'val action = "即时生效"\n'
            'val longText = "普通说明" + "' + "说明" * 14 + '"\n',
        )
        rows = audit.collect_kt_entries()
        self.assertEqual([("L2", True), ("L5", True), ("L6", False)], [(e["loc"], e["flagged"]) for e in rows])
        self.assertTrue(rows[-1]["long"])

    def test_comments_do_not_count_as_copy_or_live_references(self):
        self.write(
            "Menu.kt",
            'val site = "https://example.invalid" // "即时生效" AppStringKey.PRESET_SCOPE\n'
            '/* R.string.parity_share_complete */\n'
            'val caption = "即时生效" // settings\n'
            'val example = "R.string.parity_start_replay"\n',
        )
        self.assertEqual(["L3"], [e["loc"] for e in audit.collect_kt_entries() if e["flagged"]])
        self.assertEqual([], audit.check_retired_keys_unused())

    def test_retired_references_across_lines_and_same_line(self):
        self.write(
            "Menu.kt",
            'val key = AppStringKey\n    .PRESET_SCOPE\n'
            'val id = R.string . parity_share_complete\n'
            'val other = AppStringKey.START_LOCAL_HELP\n'
            'val display = "choice ${title(AppStringKey.START_SERVER_HELP)}"\n',
        )
        hits = audit.check_retired_keys_unused()
        self.assertEqual(["L1", "L3", "L4", "L5"], sorted(e["loc"] for e in hits))
        self.assertTrue(all(e["flagged"] for e in hits))

    def test_nested_interpolation_finds_retired_keys_and_copy_without_prose_false_positive(self):
        self.write(
            "Menu.kt",
            'val a = "label ${if (ok) "即时生效" else AppStringKey.PRESET_SCOPE.name}"\n'
            'val b = "AppStringKey.PRESET_SCOPE ${name}"\n'
            'val c = "outer ${items.joinToString { "无需重启" }}"\n',
        )
        hits = audit.check_retired_keys_unused()
        self.assertEqual(["L1"], [e["loc"] for e in hits])
        copy = [e["text"] for e in audit.collect_kt_entries() if e["flagged"]]
        self.assertEqual(["即时生效", "无需重启"], copy)

    def test_nested_block_comments_and_four_quote_raw_strings(self):
        self.write(
            "Menu.kt",
            '/* outer /* inner */ still comment "即时生效" AppStringKey.PRESET_SCOPE */\n'
            'val raw = """foo""""\n'
            'val after = "即时生效"\n',
        )
        self.assertEqual([], audit.check_retired_keys_unused())
        self.assertEqual([("L3", "即时生效")], [(e["loc"], e["text"]) for e in audit.collect_kt_entries() if e["flagged"]])


if __name__ == "__main__":
    unittest.main()
