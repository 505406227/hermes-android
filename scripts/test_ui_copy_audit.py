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
        for key, value in (("KT_DIR", self.root), ("XML_DIRS", [self.root / "values-b+zh+Hans", self.root / "values-ar"])):
            change = patch.object(audit, key, value)
            change.start()
            self.addCleanup(change.stop)

    def write(self, relative, text):
        output = self.root / relative
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(text, encoding="utf-8")

    def test_string_resources_in_named_value_files(self):
        self.write(
            "values-b+zh+Hans/phone_assist_strings.xml",
            '<resources><string name="first">即时<b>生效</b></string>'
            '<string name="second">其他选项</string></resources>',
        )
        self.write(
            "values-ar/workspace_widget.xml",
            '<resources><string name="widget">يتبع لغة نظام Android</string></resources>',
        )
        self.write("values-b+zh+Hans/strings.xml", '<resources><string name="parity_preset_scope">即时生效</string></resources>')
        self.write("values-b+zh+Hans/colors.xml", '<resources><color name="red">#FFFF0000</color></resources>')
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
            'val site = "https://example.invalid" // "即时生效" R.string.parity_preset_scope\n'
            '/* R.string.parity_share_complete */\n'
            'val caption = "即时生效" // settings\n'
            'val example = "R.string.parity_start_replay"\n',
        )
        self.assertEqual(["L3"], [e["loc"] for e in audit.collect_kt_entries() if e["flagged"]])
        self.assertEqual([], audit.check_retired_keys_unused())

    def test_retired_references_across_lines_and_same_line(self):
        self.write(
            "Menu.kt",
            'val key = R.string\n    .parity_preset_scope\n'
            'val id = R.string . parity_share_complete\n'
            'val other = R.string.parity_start_local_help\n'
            'val display = "choice ${title(R.string.parity_start_server_help)}"\n',
        )
        hits = audit.check_retired_keys_unused()
        self.assertEqual(["L1", "L3", "L4", "L5"], sorted(e["loc"] for e in hits))
        self.assertTrue(all(e["flagged"] for e in hits))

    def test_nested_interpolation_finds_retired_keys_and_copy_without_prose_false_positive(self):
        self.write(
            "Menu.kt",
            'val a = "label ${if (ok) "即时生效" else R.string.parity_preset_scope.toString()}"\n'
            'val b = "R.string.parity_preset_scope ${name}"\n'
            'val c = "outer ${items.joinToString { "无需重启" }}"\n',
        )
        hits = audit.check_retired_keys_unused()
        self.assertEqual(["L1"], [e["loc"] for e in hits])
        copy = [e["text"] for e in audit.collect_kt_entries() if e["flagged"]]
        self.assertEqual(["即时生效", "无需重启"], copy)

    def test_nested_block_comments_and_four_quote_raw_strings(self):
        self.write(
            "Menu.kt",
            '/* outer /* inner */ still comment "即时生效" R.string.parity_preset_scope */\n'
            'val raw = """foo""""\n'
            'val after = "即时生效"\n',
        )
        self.assertEqual([], audit.check_retired_keys_unused())
        self.assertEqual([("L3", "即时生效")], [(e["loc"], e["text"]) for e in audit.collect_kt_entries() if e["flagged"]])

    def test_plural_items_are_scanned_with_quantity_locs_and_allowlist(self):
        self.write(
            "values-b+zh+Hans/strings.xml",
            '<resources>'
            '<plurals name="updates">'
            '<item quantity="one">即时<b>生效</b> %1$d 项</item>'
            '<item quantity="other">%1$d 条未读</item>'
            '</plurals>'
            '<plurals name="parity_preset_scope">'
            '<item quantity="other">即时生效</item>'
            '</plurals>'
            '<plurals name="empty_item"><item quantity="other">   </item></plurals>'
            '</resources>',
        )
        self.write(
            "values-ar/strings.xml",
            '<resources>'
            '<plurals name="updates">'
            '<item quantity="few">يتبع لغة نظام Android</item>'
            '<item quantity="other">%1$d رسائل غير مقروءة</item>'
            '</plurals>'
            '</resources>',
        )
        rows = {(e["source"], e["loc"]): e["flagged"] for e in audit.collect_xml_entries()}
        self.assertEqual(
            {
                ("res/values-b+zh+Hans/strings.xml", "updates[one]"): True,
                ("res/values-b+zh+Hans/strings.xml", "updates[other]"): False,
                ("res/values-b+zh+Hans/strings.xml", "parity_preset_scope[other]"): True,
                ("res/values-ar/strings.xml", "updates[few]"): True,
                ("res/values-ar/strings.xml", "updates[other]"): False,
            },
            rows,
        )

    def test_retired_r_string_detection_flags_code_and_ignores_comments_literals_and_enum_names(self):
        self.write(
            "Menu.kt",
            '// R.string.parity_preset_scope\n'
            '/* R.string.parity_language_native_note */\n'
            'val literal = "R.string.parity_share_complete"\n'
            'val rawLiteral = """R.string.parity_start_replay"""\n'
            'val oldEnum = AppStringKey.PRESET_SCOPE\n'
            'val realRef = R.string.parity_language_native_note\n'
            'val realExpr = context.getString(R.string.parity_start_replay)\n',
        )
        hits = audit.check_retired_keys_unused()
        self.assertEqual(
            [
                ("L6", "Retired key parity_language_native_note is referenced again: R.string.parity_language_native_note"),
                ("L7", "Retired key parity_start_replay is referenced again: R.string.parity_start_replay"),
            ],
            [(e["loc"], e["text"]) for e in hits],
        )
        self.assertTrue(all(e["flagged"] for e in hits))


class UiCopyAuditXmlLayoutTest(unittest.TestCase):
    REPO_ROOT = Path(__file__).resolve().parent.parent
    RES = REPO_ROOT / "app/src/main/res"
    BASE_FILES = (
        "strings.xml",
        "phone_assist_strings.xml",
        "workspace_widget.xml",
        "strings_parity.xml",
        "strings_composer.xml",
        "strings_transcript.xml",
        "strings_backup_import.xml",
        "strings_dictation.xml",
        "strings_progress.xml",
        "strings_sharing.xml",
        "strings_grants.xml",
        "strings_approval.xml",
        "strings_chat_misc.xml",
        "strings_sys_misc.xml",
    )
    LEGACY_AGGREGATED_FILES = (
        "strings.xml",
        "phone_assist_strings.xml",
        "workspace_widget.xml",
    )
    WAVE_11_FILES = (
        "strings_progress.xml",
        "strings_sharing.xml",
        "strings_grants.xml",
        "strings_approval.xml",
        "strings_chat_misc.xml",
        "strings_sys_misc.xml",
    )
    COMPLETED_LOCALE_DIRS = (
        "values-de",
        "values-es",
        "values-fr",
        "values-ja",
        "values-ko",
        "values-pt-rBR",
    )
    PER_FILE_OVERLAY_DIRS = ("values-b+zh+Hans", *COMPLETED_LOCALE_DIRS)
    AGGREGATED_OVERLAY_DIRS = ("values-en", "values-ar")
    EXPECTED_PLURAL_CATEGORIES = {
        "values": {"one", "other"},
        "values-en": {"one", "other"},
        "values-b+zh+Hans": {"other"},
        "values-ar": {"zero", "one", "two", "few", "many", "other"},
        "values-de": {"one", "other"},
        "values-es": {"one", "many", "other"},
        "values-fr": {"one", "many", "other"},
        "values-ja": {"other"},
        "values-ko": {"other"},
        "values-pt-rBR": {"one", "many", "other"},
    }

    def _read_strings(self, path: Path) -> dict[str, str]:
        import xml.etree.ElementTree as ET

        root = ET.parse(path).getroot()
        result: dict[str, str] = {}
        for elem in root.findall("string"):
            name = elem.attrib["name"]
            self.assertNotIn(name, result, f"Duplicate string {name} in {path}")
            result[name] = "".join(elem.itertext())
        return result

    def _read_translatable_keys(self, path: Path) -> set[str]:
        import xml.etree.ElementTree as ET

        root = ET.parse(path).getroot()
        return {elem.attrib["name"] for elem in root.findall("string") if elem.attrib.get("translatable") != "false"}

    def _read_plurals(self, path: Path) -> dict[str, dict[str, str]]:
        import xml.etree.ElementTree as ET

        root = ET.parse(path).getroot()
        result: dict[str, dict[str, str]] = {}
        for elem in root.findall("plurals"):
            name = elem.attrib["name"]
            self.assertNotIn(name, result, f"Duplicate plurals {name} in {path}")
            items: dict[str, str] = {}
            for item in elem.findall("item"):
                qty = item.attrib["quantity"]
                self.assertNotIn(qty, items, f"Duplicate plural item {name}[{qty}] in {path}")
                items[qty] = "".join(item.itertext())
            result[name] = items
        return result

    def _assert_plural_placeholders(
        self,
        dirname: str,
        plural_name: str,
        qty: str,
        text: str,
        base_items: dict[str, str],
    ) -> None:
        base_other_ph = self._placeholder_multiset(base_items["other"])
        actual_ph = self._placeholder_multiset(text)
        if dirname == "values-ar" and qty in ("zero", "one", "two"):
            allowed = [base_other_ph]
            if "%1$d" in base_other_ph:
                allowed.append(sorted(p for p in base_other_ph if p != "%1$d"))
            self.assertIn(
                actual_ph,
                allowed,
                f"Placeholder mismatch in {dirname} plural {plural_name}[{qty}]: {actual_ph} not in {allowed} ({text!r})",
            )
            return
        if dirname in ("values-fr", "values-pt-rBR") and qty == "one":
            # CLDR maps both 0 and 1 to 'one' in fr/pt-BR; Android Lint ImpliedQuantity requires %1$d.
            expected_ph = base_other_ph
        elif dirname != "values-ar" and qty == "one":
            expected_ph = self._placeholder_multiset(base_items["one"])
        else:
            expected_ph = base_other_ph
        self.assertEqual(
            expected_ph,
            actual_ph,
            f"Placeholder mismatch in {dirname} plural {plural_name}[{qty}]: {actual_ph} != {expected_ph} ({text!r})",
        )

    def _assert_no_missing_translation_ignore(self, path: Path) -> None:
        import xml.etree.ElementTree as ET

        root = ET.parse(path).getroot()
        for elem in root.iter():
            ignore_attr = elem.attrib.get("{http://schemas.android.com/tools}ignore", "")
            self.assertNotIn("MissingTranslation", ignore_attr, f"Unexpected tools:ignore in {path}")

    def _placeholder_multiset(self, text: str) -> list[str]:
        import re

        pat = re.compile(r"%(?:(\d+)\$)?[-#+ 0,(]*\d*(?:\.\d+)?(?:[tT][a-zA-Z]|[a-zA-Z])")
        return sorted(m.group(0) for m in pat.finditer(text.replace("%%", "")))

    def test_values_is_english_default_zh_hans_holds_chinese_and_en_ar_complete(self):
        import re

        han_re = re.compile(r"[\u4e00-\u9fff]")
        en_default_all: dict[str, str] = {}
        zh_all: dict[str, str] = {}
        en_translatable: set[str] = set()
        for fname in self.BASE_FILES:
            en_path = self.RES / "values" / fname
            zh_path = self.RES / "values-b+zh+Hans" / fname
            self.assertTrue(en_path.is_file(), f"Missing {en_path}")
            self.assertTrue(zh_path.is_file(), f"Missing {zh_path}")
            en_map = self._read_strings(en_path)
            zh_map = self._read_strings(zh_path)
            en_default_all.update(en_map)
            zh_all.update(zh_map)
            en_translatable.update(self._read_translatable_keys(en_path))
            for key, val in en_map.items():
                self.assertIsNone(han_re.search(val), f"Han leaked into default values/{fname}:{key}: {val!r}")
        self.assertEqual(en_translatable, set(zh_all.keys()))
        en_all: dict[str, str] = {}
        ar_all: dict[str, str] = {}
        for f in sorted((self.RES / "values-en").glob("*.xml")):
            en_all.update(self._read_strings(f))
        for f in sorted((self.RES / "values-ar").glob("*.xml")):
            ar_all.update(self._read_strings(f))
        self.assertEqual(en_translatable, set(en_all.keys()), f"values-en mismatch: {en_translatable ^ en_all.keys()}")
        self.assertEqual(en_translatable, set(ar_all.keys()), f"values-ar mismatch: {en_translatable ^ ar_all.keys()}")
        en_parity = self._read_strings(self.RES / "values/strings_parity.xml")
        zh_parity = self._read_strings(self.RES / "values-b+zh+Hans/strings_parity.xml")
        self.assertEqual(len([k for k in en_parity if k.startswith("parity_")]), 813)
        self.assertEqual({k for k in en_parity if not k.startswith("parity_")}, {"workspace_folder_not_updated"})
        self.assertEqual(set(zh_parity.keys()), set(en_parity.keys()))
        self.assertEqual(
            en_parity,
            self._read_strings(self.RES / "values-en/strings_parity.xml"),
        )
        for key in en_translatable:
            self.assertEqual(
                self._placeholder_multiset(en_default_all[key]),
                self._placeholder_multiset(zh_all[key]),
                f"Placeholder mismatch for {key}",
            )

    def test_all_locale_xmls_full_parity_no_missing_translation_and_han_policy(self):
        import re

        han_re = re.compile(r"[\u4e00-\u9fff]")
        en_default_all: dict[str, str] = {}
        en_translatable_by_file: dict[str, set[str]] = {}
        en_plurals_by_file: dict[str, dict[str, dict[str, str]]] = {}
        en_default_plurals: dict[str, dict[str, str]] = {}
        for fname in self.BASE_FILES:
            en_path = self.RES / "values" / fname
            self.assertTrue(en_path.is_file(), f"Missing {en_path}")
            self._assert_no_missing_translation_ignore(en_path)
            en_default_all.update(self._read_strings(en_path))
            en_translatable_by_file[fname] = self._read_translatable_keys(en_path)
            file_plurals = self._read_plurals(en_path)
            en_plurals_by_file[fname] = file_plurals
            for pname, items in file_plurals.items():
                self.assertNotIn(pname, en_default_plurals, f"Duplicate default plural {pname}")
                en_default_plurals[pname] = items
                self.assertEqual(
                    self.EXPECTED_PLURAL_CATEGORIES["values"],
                    set(items.keys()),
                    f"values/{fname} plural {pname} categories mismatch",
                )
                for qty, text in items.items():
                    self.assertTrue(text.strip(), f"Empty default plural {fname}:{pname}[{qty}]")
                    self.assertIsNone(han_re.search(text), f"Han leaked into values/{fname}:{pname}[{qty}]: {text!r}")
                    self._assert_plural_placeholders("values", pname, qty, text, items)
        en_translatable = set().union(*en_translatable_by_file.values())
        self.assertEqual(len(self.BASE_FILES), 14)
        self.assertEqual(len(en_default_plurals), 32)

        en_parity = self._read_strings(self.RES / "values/strings_parity.xml")
        ar_parity = self._read_strings(self.RES / "values-ar/strings_parity.xml")
        self.assertEqual(len([k for k in ar_parity if k.startswith("parity_")]), 813)
        self.assertEqual({k for k in ar_parity if not k.startswith("parity_")}, {"workspace_folder_not_updated"})
        self.assertEqual(set(ar_parity.keys()), set(en_parity.keys()))
        self.assertEqual((self.RES / "values-ar/strings_parity.xml").read_text(encoding="utf-8").count("\u200e"), 2)

        non_legacy_files = [f for f in self.BASE_FILES if f not in self.LEGACY_AGGREGATED_FILES]
        expected_aggregated_xmls = {"strings.xml", *non_legacy_files}
        legacy_translatable = set().union(*(en_translatable_by_file[f] for f in self.LEGACY_AGGREGATED_FILES))
        legacy_plurals = {
            pname: items
            for f in self.LEGACY_AGGREGATED_FILES
            for pname, items in en_plurals_by_file[f].items()
        }

        parity_total = 0
        all_files_total = 0
        plural_total = 0
        for dirname in self.AGGREGATED_OVERLAY_DIRS:
            xml_paths = sorted((self.RES / dirname).glob("*.xml"))
            self.assertEqual(expected_aggregated_xmls, {p.name for p in xml_paths}, f"{dirname} XML file list mismatch")
            dir_strings: dict[str, str] = {}
            dir_plurals: dict[str, dict[str, str]] = {}
            for path in xml_paths:
                self._assert_no_missing_translation_ignore(path)
                file_strings = self._read_strings(path)
                file_plurals = self._read_plurals(path)
                if path.name == "strings.xml":
                    self.assertEqual(legacy_translatable, set(file_strings.keys()), f"{dirname}/strings.xml key mismatch")
                    self.assertEqual(set(legacy_plurals.keys()), set(file_plurals.keys()), f"{dirname}/strings.xml plural mismatch")
                else:
                    self.assertEqual(
                        en_translatable_by_file[path.name],
                        set(file_strings.keys()),
                        f"{dirname}/{path.name} key parity mismatch",
                    )
                    self.assertEqual(
                        set(en_plurals_by_file[path.name].keys()),
                        set(file_plurals.keys()),
                        f"{dirname}/{path.name} plural parity mismatch",
                    )
                for key, val in file_strings.items():
                    self.assertNotIn(key, dir_strings, f"Duplicate string {key} in {dirname}")
                    dir_strings[key] = val
                for pname, items in file_plurals.items():
                    self.assertNotIn(pname, dir_plurals, f"Duplicate plural {pname} in {dirname}")
                    dir_plurals[pname] = items
            self.assertEqual(en_translatable, set(dir_strings.keys()), f"{dirname} aggregated key mismatch")
            self.assertEqual(set(en_default_plurals.keys()), set(dir_plurals.keys()), f"{dirname} plural key mismatch")
            for key, val in dir_strings.items():
                self.assertEqual(
                    self._placeholder_multiset(en_default_all[key]),
                    self._placeholder_multiset(val),
                    f"Placeholder mismatch in {dirname}:{key}",
                )
                self.assertIsNone(han_re.search(val), f"Unexpected Han in {dirname}:{key}: {val!r}")
            for pname, items in dir_plurals.items():
                self.assertEqual(
                    self.EXPECTED_PLURAL_CATEGORIES[dirname],
                    set(items.keys()),
                    f"{dirname} plural {pname} categories mismatch",
                )
                for qty, text in items.items():
                    self.assertTrue(text.strip(), f"Empty plural {dirname} {pname}[{qty}]")
                    self.assertIsNone(han_re.search(text), f"Unexpected Han in {dirname} plural {pname}[{qty}]: {text!r}")
                    self._assert_plural_placeholders(dirname, pname, qty, text, en_default_plurals[pname])
            if dirname == "values-ar":
                for job_plural in ("approval_jobs_more_with_base", "approval_jobs_more_bubble_with_base"):
                    for qty, text in dir_plurals[job_plural].items():
                        self.assertEqual(
                            ["%1$s", "%2$d"],
                            self._placeholder_multiset(text),
                            f"values-ar {job_plural}[{qty}] must preserve %1$s and %2$d: {text!r}",
                        )
            parity_total += len(self._read_strings(self.RES / dirname / "strings_parity.xml"))
            all_files_total += len(dir_strings)
            plural_total += len(dir_plurals)

        for dirname in self.PER_FILE_OVERLAY_DIRS:
            dir_total = 0
            dir_plurals: dict[str, dict[str, str]] = {}
            for fname in self.BASE_FILES:
                path = self.RES / dirname / fname
                self.assertTrue(path.is_file(), f"Missing {path}")
                self._assert_no_missing_translation_ignore(path)
                entries = self._read_strings(path)
                self.assertEqual(
                    en_translatable_by_file[fname],
                    set(entries.keys()),
                    f"{dirname}/{fname} key parity mismatch",
                )
                for key, val in entries.items():
                    self.assertEqual(
                        self._placeholder_multiset(en_default_all[key]),
                        self._placeholder_multiset(val),
                        f"Placeholder mismatch in {dirname}/{fname}:{key}",
                    )
                    if dirname not in ("values-b+zh+Hans", "values-ja"):
                        self.assertIsNone(han_re.search(val), f"Unexpected Han in {dirname}/{fname}:{key}: {val!r}")
                file_plurals = self._read_plurals(path)
                self.assertEqual(
                    set(en_plurals_by_file[fname].keys()),
                    set(file_plurals.keys()),
                    f"{dirname}/{fname} plural key parity mismatch",
                )
                for pname, items in file_plurals.items():
                    self.assertNotIn(pname, dir_plurals, f"Duplicate plural {pname} in {dirname}")
                    dir_plurals[pname] = items
                    self.assertEqual(
                        self.EXPECTED_PLURAL_CATEGORIES[dirname],
                        set(items.keys()),
                        f"{dirname}/{fname} plural {pname} categories mismatch",
                    )
                    for qty, text in items.items():
                        self.assertTrue(text.strip(), f"Empty plural {dirname}/{fname} {pname}[{qty}]")
                        if dirname not in ("values-b+zh+Hans", "values-ja"):
                            self.assertIsNone(
                                han_re.search(text),
                                f"Unexpected Han in {dirname}/{fname} plural {pname}[{qty}]: {text!r}",
                            )
                        self._assert_plural_placeholders(dirname, pname, qty, text, en_default_plurals[pname])
                dir_total += len(entries)
            self.assertEqual(set(en_default_plurals.keys()), set(dir_plurals.keys()), f"{dirname} plural set mismatch")
            parity_total += len(self._read_strings(self.RES / dirname / "strings_parity.xml"))
            all_files_total += dir_total
            plural_total += len(dir_plurals)

        self.assertEqual(parity_total, len(en_parity) * 9)
        self.assertEqual(all_files_total, len(en_translatable) * 9)
        self.assertEqual(plural_total, len(en_default_plurals) * 9)

    def test_zh_hans_uses_zh_pattern_and_values_uses_en_pattern(self):
        with TemporaryDirectory() as tmp:
            troot = Path(tmp)
            (troot / "values").mkdir()
            (troot / "values-b+zh+Hans").mkdir()
            (troot / "values/strings.xml").write_text(
                '<resources><string name="ok">Follows Android system language</string></resources>', encoding="utf-8"
            )
            (troot / "values-b+zh+Hans/strings.xml").write_text(
                '<resources><string name="ok">即时生效</string></resources>', encoding="utf-8"
            )
            with patch.object(audit, "XML_DIRS", [troot / "values", troot / "values-b+zh+Hans"]):
                flagged = [(e["source"], e["loc"]) for e in audit.collect_xml_entries() if e["flagged"]]
        self.assertIn(("res/values/strings.xml", "ok"), flagged)
        self.assertIn(("res/values-b+zh+Hans/strings.xml", "ok"), flagged)

    def test_audit_scans_all_ten_values_dirs(self):
        dir_names = {d.name for d in audit.XML_DIRS}
        expected = {"values", "values-b+zh+Hans", "values-en", "values-ar", *self.COMPLETED_LOCALE_DIRS}
        self.assertEqual(dir_names, expected)
        self.assertNotIn("AppStrings.kt", audit.SKIP_KT_FILES)


if __name__ == "__main__":
    unittest.main()
