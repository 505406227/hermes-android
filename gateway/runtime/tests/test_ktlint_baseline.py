"""The historical ktlint ledger must never excuse a changed source or finding."""

import io
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "scripts"))
from ktlint_baseline import reviewed_baseline

NAME = "src/main/Sample.kt"
PIN = "d1dfce0ce6fd7b0fa2db10dbad5251716d4740ded1db876f04471f25efd86086"
DIAGNOSTICS = (
    '<error line="1" column="12" source="standard:op-spacing"/>'
    '<error line="1" column="11" source="standard:op-spacing"/>'
)


class KtlintBaselineTest(unittest.TestCase):
    def setUp(self):
        self.app = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.source = self.app / NAME
        self.source.parent.mkdir(parents=True)
        self.source.write_bytes(b"val answer=1\r\n")
        self.pins = self.app / "ktlint-baseline.sha256"
        self.pins.write_text(f"{PIN}  {NAME}\n", encoding="utf-8")

    def approved(self, diagnostics=DIAGNOSTICS, name=NAME, copies=1):
        entry = f'<file name="{name}">{diagnostics}</file>'
        report = io.StringIO(f'<baseline version="1.0">{entry * copies}</baseline>')
        return len(reviewed_baseline(self.app, report).findall("file/error"))

    def test_exact_source_and_unordered_findings_allow_only_checkout_line_endings(self):
        self.assertEqual(self.approved(), 2)
        self.source.write_bytes(b"val answer=1\n")
        self.assertEqual(self.approved(), 2)
        self.source.write_bytes(b"val answer=1\n// unrelated edit\n")
        self.assertEqual(self.approved(), 0)

    def test_extra_removed_repositioned_or_different_findings_invalidate_whole_file(self):
        for other in (
            DIAGNOSTICS * 2,
            DIAGNOSTICS.split("/>")[0] + "/>",
            DIAGNOSTICS.replace('line="1"', 'line="2"'),
            DIAGNOSTICS.replace('column="12"', 'column="13"'),
            DIAGNOSTICS.replace("op-spacing", "indent"),
        ):
            with self.subTest(other=other):
                self.assertEqual(self.approved(other), 0)
        self.assertEqual(self.approved(copies=2), 0)

    def test_rename_or_missing_approval_cannot_inherit_an_exemption(self):
        renamed = "src/main/Renamed.kt"
        self.source.rename(self.app / renamed)
        self.pins.write_text(f"{PIN}  {renamed}\n", encoding="utf-8")
        self.assertEqual(self.approved(name=renamed), 0)
        self.pins.write_bytes(b"")
        self.assertEqual(self.approved(name=renamed), 0)
