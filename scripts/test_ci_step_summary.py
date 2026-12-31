"""Regression tests for the Gradle output used in the Actions summary."""

import io
import os
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

if __package__:
    from . import ci_step_summary as ci
else:
    import ci_step_summary as ci


class GradleSummaryTest(unittest.TestCase):
    def setUp(self):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)

    def summarize(self, log):
        raw = self.root / "gradle.log"
        raw.write_text(log, encoding="utf-8")
        output = self.root / "summary.md"
        output.write_text("", encoding="utf-8")
        stdout = io.StringIO()
        with patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": str(output)}), redirect_stdout(stdout):
            args = ["summarize", "--title", "CI", "--gradle-log", str(raw), "--profile-dir", str(self.root)]
            self.assertEqual(0, ci.main(args))
        return output.read_text(encoding="utf-8"), stdout.getvalue()

    def test_cache_share_uses_the_build_footer_instead_of_progress_updates(self):
        report, _ = self.summarize(
            "> Task :app:compileDebugKotlin\n> Task :app:compileDebugKotlin\n"
            "> Task :library:compileDebugKotlin FROM-CACHE\n> Task :app:assembleDebug\n"
            "BUILD SUCCESSFUL in 9m 45s\n58 actionable tasks: 38 executed, 20 from cache\n"
        )
        self.assertIn("58 actionable tasks: 38 executed, 20 from cache", report)
        self.assertIn("34.5%", report)
        self.assertNotIn("executed=3", report)

    def test_singular_footer_missing_categories_and_unchanged_tasks(self):
        for footer, rate in [
            ("1 actionable task: 1 executed", "0.0%"),
            ("1 actionable task: 1 from cache", "100.0%"),
            ("2 actionable tasks: 2 up-to-date", None),
            ("5 actionable tasks: 1 executed, 2 from cache, 2 up-to-date", "66.7%"),
            ("3 actionable tasks： 2 executed， 1 from cache", "33.3%"),
        ]:
            with self.subTest(footer=footer):
                report, _ = self.summarize(footer)
                if rate is None:
                    self.assertNotIn("%", report)
                else:
                    self.assertIn(f"**{rate}**", report)

    def test_truncated_and_unknown_summaries_do_not_invent_rates(self):
        for footer in (
            "", "2 actionable tasks: 1 executed", "2 actionable tasks: 1 executed, 1 skipped",
            "2 actionable tasks: 1 executed, 1 executed", "2 actionable tasks: 1 executed, 1 from",
        ):
            with self.subTest(footer=footer):
                report, _ = self.summarize("> Task :app:assembleDebug\n" + footer)
                self.assertNotIn("%", report)
                self.assertIn(footer or ":app:assembleDebug", report)

    def test_cancelled_or_failed_run_does_not_reuse_a_previous_success(self):
        previous = "BUILD SUCCESSFUL in 2s\n2 actionable tasks: 1 executed, 1 from cache\n"
        for end, signal in (
            ("> Task :app:lintAnalyzeDebug\n", ":app:lintAnalyzeDebug"),
            ("> Task :app:compileDebugKotlin FAILED\nBUILD FAILED in 3s\n", "FAILED"),
            ("BUILD FAILED in 1s\n1 actionable task: 1 executed\n", "FAILED"),
            ("BUILD CANCELLED in 9s\n", "CANCELLED"),
        ):
            with self.subTest(end=end):
                report, _ = self.summarize(previous + end)
                self.assertNotIn("SUCCESSFUL", report)
                self.assertNotIn("%", report)
                self.assertIn(signal, report)

    def test_last_build_owns_its_footer(self):
        report, _ = self.summarize(
            "BUILD FAILED in 2s\n2 actionable tasks: 1 executed, 1 from cache\n"
            "> Task :core:lint\nBUILD SUCCESSFUL in 3s\n1 actionable task: 1 executed\n"
        )
        self.assertIn("**0.0%**", report)
        self.assertNotIn("FAILED", report)

    def test_action_log_and_summary_include_real_tasks_from_the_same_profile(self):
        (self.root / "profile-2.html").write_text(
            "<table><tr><td>Total Build Time</td><td>2m1s</td></tr>"
            "<tr><td>:app</td><td>42s</td></tr></table>"
            "<table><tr><th>Task</th><th>Duration</th><th>Result</th></tr>"
            "<tr><td>:app</td><td>99s</td><td>(total)</td></tr>"
            "<tr><td>:app:compile</td><td>123ms</td><td>FROM-CACHE</td></tr>"
            "<tr><td>:库:compile</td><td>1m2s</td><td></td></tr></table>",
            encoding="utf-8",
        )
        report, log = self.summarize("BUILD SUCCESSFUL in 2m 1s")
        self.assertIn("Total Build Time", report)
        for text in (report, log):
            self.assertNotIn("42.0s", text)
            self.assertNotIn("(total)", text)
            self.assertLess(text.index(":库:compile"), text.index(":app:compile"))
            self.assertIn("1m 02.0s", text)
            self.assertIn("FROM-CACHE", text)


if __name__ == "__main__":
    unittest.main()
