"""Tests for scripts/check_root_size.py (pure-Python and live Kotlin PSI)."""

from __future__ import annotations

from collections import Counter
import contextlib
import json
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest

if __package__:
    from . import check_root_size
    from .feature_audit import ui_source
else:
    import check_root_size
    from feature_audit import ui_source

SCRIPT_PATH = Path(check_root_size.__file__).resolve()

MINIMAL_MAIN_ACTIVITY = """package app.hermes.android

internal fun Root(value: Int) {
    val kept = value
}
"""

GROWN_MAIN_ACTIVITY = """package app.hermes.android

internal fun Root(value: Int) {
    val kept = value
    val extra = kept + 1
}
"""


def _write_file(base: Path, rel_path: str, content: str) -> Path:
    target = base / rel_path
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(content, encoding="utf-8", newline="\n")
    return target


def _init_temp_repo(base: Path, main_activity: str = MINIMAL_MAIN_ACTIVITY, files: dict[str, str] | None = None) -> None:
    _write_file(base, check_root_size.SOURCE, main_activity)
    for rel_path, content in (files or {}).items():
        _write_file(base, rel_path, content)
    subprocess.run(["git", "init"], cwd=base, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    subprocess.run(["git", "add", "."], cwd=base, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    subprocess.run(
        [
            "git",
            "-c",
            "user.name=Test",
            "-c",
            "user.email=test@example.invalid",
            "commit",
            "-m",
            "init",
        ],
        cwd=base,
        check=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )


def _run_cli(repo: Path, *args: str, env_overrides: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
    env = dict(os.environ)
    env.pop("GITHUB_STEP_SUMMARY", None)
    env.pop("ROOT_BASE", None)
    env.pop("GITHUB_ACTIONS", None)
    if env_overrides:
        env.update(env_overrides)
    return subprocess.run(
        [sys.executable, "-B", str(SCRIPT_PATH), "--repo", str(repo), *args],
        cwd=repo,
        env=env,
        capture_output=True,
        text=True,
        encoding="utf-8",
    )


def _has_live_psi_classpath() -> tuple[bool, str]:
    if os.environ.get("HERMES_AUDIT_CLASSPATH"):
        return True, ""
    try:
        ui_source.classpath()
    except FileNotFoundError as exc:
        return False, str(exc)
    return True, ""


def _make_import(fq_name: str, alias: str | None = None, wildcard: bool = False) -> list:
    return ["U", 0, 0, fq_name, alias, wildcard]


def _make_call(source: str, text: str, callee: str, receiver: str = "", start: int | None = None) -> list:
    if start is None:
        start = source.index(text)
    end = start + len(text)
    if receiver:
        recv_start = start
        recv_end = start + len(receiver)
        call_start = source.index(callee, recv_end)
        return ["C", call_start, end, callee, recv_start, recv_end, []]
    return ["C", start, end, callee, -1, -1, []]


def _make_prop(source: str, decl: str, init_expr: str) -> list:
    d_start = source.index(decl)
    d_end = d_start + len(decl)
    init_start = source.index(init_expr, d_start)
    init_stop = init_start + len(init_expr)
    return ["D", d_start, d_end, "x", "", init_start, init_stop, True]


def _make_fn(source: str, text: str, name: str, annotations: list[str]) -> list:
    start = source.index(text)
    return ["F", start, start + len(text), name, False, [], annotations, "", "", False]


class RootLineGuardCliTest(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.repo = Path(tmp.name)

    def test_1000_lines_passes_and_1001_lines_fails(self):
        _init_temp_repo(self.repo)
        ok_lines = "\n".join(f"val line{i} = {i}" for i in range(1000)) + "\n"
        _write_file(self.repo, "app/src/main/java/app/hermes/android/RootOk.kt", ok_lines)
        proc = _run_cli(self.repo)
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("Root*.kt: 1 files, 1000 lines, 0 failing files", proc.stdout)

        too_long = "\n".join(f"val line{i} = {i}" for i in range(1001))
        _write_file(self.repo, "app/src/main/java/app/hermes/android/RootOk.kt", too_long)
        proc = _run_cli(self.repo)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("app/src/main/java/app/hermes/android/RootOk.kt:1: 1001 lines exceeds limit 1000", proc.stdout)
        self.assertIn("1 failing files", proc.stdout)

    def test_recursive_subdir_and_non_root_filtering(self):
        _init_temp_repo(self.repo)
        nested = "app/src/main/java/app/hermes/android/deep/sub/RootNested.kt"
        _write_file(self.repo, nested, "\n".join(["val a = 1"] * 1001))
        _write_file(self.repo, "app/src/main/java/app/hermes/android/MyRootHelper.kt", "\n".join(["val a = 1"] * 1200))
        _write_file(self.repo, "app/src/main/java/app/hermes/android/Helper.kt", "\n".join(["val a = 1"] * 1200))
        _write_file(self.repo, "app/src/test/java/app/hermes/android/RootIgnoredTest.kt", "\n".join(["val a = 1"] * 1200))
        (self.repo / "app/src/main/java/app/hermes/android/RootFolder.kt").mkdir(parents=True)

        found = [p.relative_to(self.repo).as_posix() for p in check_root_size.discover_root_files(self.repo)]
        self.assertEqual(found, [nested])

        proc = _run_cli(self.repo)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn(f"{nested}:1: 1001 lines exceeds limit 1000", proc.stdout)
        self.assertNotIn("MyRootHelper.kt", proc.stdout)
        self.assertNotIn("RootIgnoredTest.kt", proc.stdout)
        self.assertIn("Root*.kt: 1 files, 1001 lines, 1 failing files", proc.stdout)

    def test_main_activity_root_growth_still_fails(self):
        _init_temp_repo(self.repo)
        _write_file(self.repo, check_root_size.SOURCE, GROWN_MAIN_ACTIVITY)
        proc = _run_cli(self.repo)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("Root exceeds its limit by 1 lines.", proc.stderr)

    def test_invalid_root_base_fails_closed(self):
        _init_temp_repo(self.repo)
        proc = _run_cli(self.repo, env_overrides={"ROOT_BASE": "not-a-sha"})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("Invalid ROOT_BASE commit.", proc.stderr)

    def test_missing_root_base_commit_fails_closed(self):
        _init_temp_repo(self.repo)
        proc = _run_cli(self.repo, env_overrides={"ROOT_BASE": "f" * 40})
        self.assertNotEqual(proc.returncode, 0)

    def test_github_step_summary_written_in_default_mode(self):
        _init_temp_repo(self.repo)
        _write_file(self.repo, "app/src/main/java/app/hermes/android/RootSummary.kt", "val x = 1\n")
        summary_file = self.repo / "step_summary.md"
        proc = _run_cli(self.repo, env_overrides={"GITHUB_STEP_SUMMARY": str(summary_file)})
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        summary_text = summary_file.read_text(encoding="utf-8")
        self.assertIn("Root: 3 lines, limit: 3.", summary_text)
        self.assertIn("Root*.kt: 1 files, 1 lines, 0 failing files", summary_text)

    def test_github_actions_uses_head_parent_when_root_base_unset(self):
        _init_temp_repo(self.repo, main_activity=MINIMAL_MAIN_ACTIVITY)
        _write_file(self.repo, check_root_size.SOURCE, GROWN_MAIN_ACTIVITY)
        subprocess.run(["git", "add", check_root_size.SOURCE], cwd=self.repo, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        subprocess.run(
            [
                "git",
                "-c",
                "user.name=Test",
                "-c",
                "user.email=test@example.invalid",
                "commit",
                "-m",
                "grow",
            ],
            cwd=self.repo,
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        proc = _run_cli(self.repo, env_overrides={"GITHUB_ACTIONS": "true"})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("Root exceeds its limit by 1 lines.", proc.stderr)


class PurePythonAnalyzerTest(unittest.TestCase):
    def test_composable_imports_aliases_wildcards_and_shadowing(self):
        source = "\n".join(
            [
                "import androidx.compose.runtime.*",
                "import androidx.compose.runtime.Composable as Comp",
                "import com.example.Composable",
                "import com.example.Composable as Fake",
                "@Comp fun One() {}",
                "@Composable fun Two() {}",
                "@Fake fun Three() {}",
                "@androidx.compose.runtime.Composable fun Four() {}",
                "@com.example.Composable fun Five() {}",
            ]
        )
        nodes = [
            ["K", 0, len(source), "app.hermes.android"],
            _make_import("androidx.compose.runtime", wildcard=True),
            _make_import("androidx.compose.runtime.Composable", alias="Comp"),
            _make_import("com.example.Composable"),
            _make_import("com.example.Composable", alias="Fake"),
            _make_fn(source, "@Comp fun One() {}", "One", ["Comp"]),
            _make_fn(source, "@Composable fun Two() {}", "Two", ["Composable"]),
            _make_fn(source, "@Fake fun Three() {}", "Three", ["Fake"]),
            _make_fn(source, "@androidx.compose.runtime.Composable fun Four() {}", "Four", ["Composable"]),
            _make_fn(source, "@com.example.Composable fun Five() {}", "Five", ["Composable"]),
        ]
        result = check_root_size.analyze_root_file(nodes, source, "RootSample.kt")
        self.assertEqual(result.composables, 2)
        self.assertEqual(result.violations, [])

    def test_composable_limit_8_passes_9_fails(self):
        header = "import androidx.compose.runtime.Composable\n"
        body_8 = "".join(f"@Composable fun F{i}() {{}}\n" for i in range(8))
        source_8 = header + body_8
        nodes_8 = [
            _make_import("androidx.compose.runtime.Composable"),
            *[_make_fn(source_8, f"@Composable fun F{i}() {{}}", f"F{i}", ["Composable"]) for i in range(8)],
        ]
        res_8 = check_root_size.analyze_root_file(nodes_8, source_8, "RootEight.kt")
        self.assertEqual(res_8.composables, 8)
        self.assertEqual(res_8.violations, [])

        body_9 = "".join(f"@Composable fun F{i}() {{}}\n" for i in range(9))
        source_9 = header + body_9
        nodes_9 = [
            _make_import("androidx.compose.runtime.Composable"),
            *[_make_fn(source_9, f"@Composable fun F{i}() {{}}", f"F{i}", ["Composable"]) for i in range(9)],
        ]
        res_9 = check_root_size.analyze_root_file(nodes_9, source_9, "RootNine.kt")
        self.assertEqual(res_9.composables, 9)
        self.assertEqual([(v.kind, v.line) for v in res_9.violations], [("composable", 1)])

    def test_remember_state_synthetic_positive_and_dedup(self):
        source = "\n".join(
            [
                "import androidx.compose.runtime.remember as keep",
                "import androidx.compose.runtime.mutableStateOf as box",
                "var x by keep { box(0) }",
                "var y by keep { customDelegate() }",
                "val z by keep { customDelegate() }",
            ]
        )
        nodes = [
            _make_import("androidx.compose.runtime.remember", alias="keep"),
            _make_import("androidx.compose.runtime.mutableStateOf", alias="box"),
            _make_prop(source, "var x by keep { box(0) }", "keep { box(0) }"),
            _make_call(source, "keep { box(0) }", "keep"),
            _make_call(source, "box(0)", "box"),
            _make_prop(source, "var y by keep { customDelegate() }", "keep { customDelegate() }"),
            _make_call(source, "keep { customDelegate() }", "keep"),
            _make_call(source, "customDelegate()", "customDelegate"),
            _make_prop(source, "val z by keep { customDelegate() }", "keep { customDelegate() }"),
            _make_call(
                source,
                "keep { customDelegate() }",
                "keep",
                start=source.index("val z by keep { customDelegate() }") + len("val z by "),
            ),
        ]
        result = check_root_size.analyze_root_file(nodes, source, "RootSynthetic.kt")
        self.assertEqual(result.state_sites, 2)
        self.assertEqual(
            [(v.line, v.message) for v in result.violations],
            [(3, "keep encloses box"), (4, "var ... by keep")],
        )

    def test_remember_receiver_and_shadowing_negatives(self):
        source = "\n".join(
            [
                "import androidx.compose.runtime.*",
                "import com.example.remember",
                "val a = remember { mutableStateOf(0) }",
                "val b = foo.remember { mutableStateOf(0) }",
                "val c = androidx.compose.runtime.remember { com.example.mutableStateOf(0) }",
                "val d = androidx.compose.runtime.rememberSaveable { mutableStateOf(0) }",
            ]
        )
        nodes = [
            _make_import("androidx.compose.runtime", wildcard=True),
            _make_import("com.example.remember"),
            _make_call(source, "remember { mutableStateOf(0) }", "remember"),
            _make_call(source, "mutableStateOf(0)", "mutableStateOf"),
            _make_call(source, "foo.remember { mutableStateOf(0) }", "remember", receiver="foo"),
            _make_call(
                source,
                "androidx.compose.runtime.remember { com.example.mutableStateOf(0) }",
                "remember",
                receiver="androidx.compose.runtime",
            ),
            _make_call(source, "com.example.mutableStateOf(0)", "mutableStateOf", receiver="com.example"),
            _make_call(
                source,
                "androidx.compose.runtime.rememberSaveable { mutableStateOf(0) }",
                "rememberSaveable",
                receiver="androidx.compose.runtime",
            ),
        ]
        result = check_root_size.analyze_root_file(nodes, source, "RootNeg.kt")
        self.assertEqual(result.violations, [])

    def test_var_comment_in_val_delegate_is_not_flagged(self):
        source = (
            "import androidx.compose.runtime.remember\n"
            'val x: @Suppress("var") String /* var */ by remember { customDelegate() }\n'
        )
        expr = "remember { customDelegate() }"
        nodes = [
            _make_import("androidx.compose.runtime.remember"),
            _make_prop(source, source.splitlines()[1], expr),
            _make_call(source, expr, "remember"),
        ]
        result = check_root_size.analyze_root_file(nodes, source, "RootComment.kt")
        self.assertEqual(result.violations, [])

    def test_psi_syntax_error_fails_closed(self):
        source = "val x = 1\nfun broken(\n"
        nodes = [["!", 10, 21, "Expecting ')'"]]
        result = check_root_size.analyze_root_file(nodes, source, "RootBroken.kt")
        self.assertEqual([(v.kind, v.line) for v in result.violations], [("syntax", 2)])

        too_long = "\n".join(["val x = 1"] * 1001)
        result_long = check_root_size.analyze_root_file(nodes, too_long, "RootBrokenLong.kt")
        self.assertEqual([v.kind for v in result_long.violations], ["line", "syntax"])

    def test_read_normalized_text_strips_bom_and_crlf(self):
        with TemporaryDirectory() as tmp:
            path = Path(tmp) / "RootNorm.kt"
            path.write_bytes(b"\xef\xbb\xbfa\r\nb\rc\n")
            self.assertEqual(check_root_size.read_normalized_text(path), "a\nb\nc\n")

    def test_format_root_summary_includes_syntax_when_present(self):
        summary = check_root_size.RootScanSummary(
            results=[],
            total_files=2,
            total_lines=100,
            total_composables=3,
            line_files=0,
            composable_files=0,
            state_files=0,
            syntax_files=1,
            failing_files=1,
            state_sites=0,
        )
        self.assertEqual(
            check_root_size.format_root_summary(summary, structural=True),
            "Root*.kt: 2 files, 100 lines, 3 @Composable, 0 line / 0 composable / 0 state / 1 syntax = 1 files, 0 state sites.",
        )

    def test_cli_normalizes_bom_and_crlf_in_main_activity(self):
        with TemporaryDirectory() as tmp:
            repo = Path(tmp)
            _init_temp_repo(repo)
            target = repo / check_root_size.SOURCE
            target.write_bytes(b"\xef\xbb\xbf" + MINIMAL_MAIN_ACTIVITY.replace("\n", "\r\n").encode("utf-8"))
            proc = _run_cli(repo)
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
            self.assertIn("Root: 3 lines, limit: 3.", proc.stdout)

    def test_cli_normalizes_bom_and_crlf_from_git_show(self):
        with TemporaryDirectory() as tmp:
            repo = Path(tmp)
            target = repo / check_root_size.SOURCE
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(b"\xef\xbb\xbf" + MINIMAL_MAIN_ACTIVITY.replace("\n", "\r\n").encode("utf-8"))
            subprocess.run(["git", "init"], cwd=repo, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            subprocess.run(["git", "add", "."], cwd=repo, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            subprocess.run(
                [
                    "git",
                    "-c",
                    "user.name=Test",
                    "-c",
                    "user.email=test@example.invalid",
                    "commit",
                    "-m",
                    "init bom crlf",
                ],
                cwd=repo,
                check=True,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            _write_file(repo, check_root_size.SOURCE, MINIMAL_MAIN_ACTIVITY)
            proc = _run_cli(repo)
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
            self.assertIn("Root: 3 lines, limit: 3.", proc.stdout)

    def test_is_lambda_prefix_string_and_comment_aware(self):
        positives = [
            '@Ann(")") (',
            '@Ann(/* ) */ ")") (',
            "@Ann(')') lbl@",
            '@Ann(""")""") (',
            '@Ann(text = "${foo(")")}") (',
            "/* comment */ (",
        ]
        for prefix in positives:
            with self.subTest(prefix=prefix):
                self.assertTrue(check_root_size._is_lambda_prefix(prefix))

        negatives = [
            '@Ann("unclosed"',
            '"not_a_prefix" (',
            '@Ann(")") "bad" (',
            "foo(",
            "@ (",
        ]
        for prefix in negatives:
            with self.subTest(prefix=prefix):
                self.assertFalse(check_root_size._is_lambda_prefix(prefix))

    def test_root_lines_handles_trailing_comments_whitespace_and_literals(self):
        cases = {
            "line_comment": (
                "package a\n\ninternal fun Root() {\n    val x = 1\n} // end Root\n",
                3,
            ),
            "block_comment": (
                "package a\n\ninternal fun Root() {\n    val x = 1\n} /* end Root */\n",
                3,
            ),
            "trailing_spaces": (
                "package a\n\ninternal fun Root() {\n    val x = 1\n}   \n",
                3,
            ),
            "leading_comment": (
                "package a\n\ninternal fun Root() {\n    val x = 1\n/* end */ }\n",
                3,
            ),
            "comment_and_raw_string_braces": (
                'package a\n\ninternal fun Root() {\n    /*\n}\n    */\n    val s = """\n}\n"""\n    val q = `a"b`\n}\n',
                9,
            ),
            "default_lambda_param": (
                "package a\n\ninternal fun Root(\n    onClick: () -> Unit = {},\n) {\n    val x = 1\n}\n",
                5,
            ),
            "single_line": (
                "internal fun Root() {} // inline\n",
                1,
            ),
        }
        for name, (source, expected) in cases.items():
            with self.subTest(case=name):
                self.assertEqual(check_root_size.root_lines(source), expected)

        with self.assertRaises(ValueError):
            check_root_size.root_lines("internal fun Root() {\n    val x = 1\n")

    def test_scope_call_run_catching_receiver_and_alias_scoping(self):
        def check(callee: str, receiver: str = "", imports: list | None = None, *, bad_span: bool = False) -> bool:
            table = check_root_size.build_import_table(imports or [])
            if bad_span:
                return check_root_size._is_scope_call("x.runCatching {}", callee, 5, 2, table)
            src = f"{receiver}.{callee} {{}}" if receiver else f"{callee} {{}}"
            rs, re_ = (0, len(receiver)) if receiver else (-1, -1)
            return check_root_size._is_scope_call(src, callee, rs, re_, table)

        self.assertTrue(check("runCatching"))
        self.assertTrue(check("runCatching", receiver="x"))
        self.assertTrue(check("runCatching", receiver="`kotlin`"))
        self.assertTrue(check("runCatching", imports=[_make_import("kotlin.runCatching")]))
        self.assertTrue(check("rc", imports=[_make_import("kotlin.runCatching", alias="rc")]))
        self.assertTrue(check("rc", receiver="x", imports=[_make_import("kotlin.runCatching", alias="rc")]))
        self.assertTrue(
            check("runCatching", receiver="kotlin", imports=[_make_import("com.example.runCatching")]),
        )
        self.assertTrue(
            check("runCatching", receiver="kotlin", imports=[_make_import("com.example.other", alias="runCatching")]),
        )
        self.assertTrue(check("runCatching", imports=[_make_import("com.example.runCatching", alias="rc")]))
        self.assertTrue(check("w", imports=[_make_import("kotlin.with", alias="w")]))
        self.assertTrue(check("with", receiver="kotlin"))

        self.assertFalse(check("runCatching", imports=[_make_import("com.example.runCatching")]))
        self.assertFalse(check("runCatching", receiver="x", imports=[_make_import("com.example.runCatching")]))
        self.assertFalse(check("runCatching", imports=[_make_import("com.example.other", alias="runCatching")]))
        self.assertFalse(
            check("runCatching", receiver="x", imports=[_make_import("com.example.other", alias="runCatching")]),
        )
        self.assertFalse(check("rc", imports=[_make_import("com.example.runCatching", alias="rc")]))
        self.assertFalse(check("w", receiver="other", imports=[_make_import("kotlin.with", alias="w")]))
        self.assertFalse(check("with", receiver="other"))
        self.assertFalse(check("runCatching", bad_span=True))


class LiveKotlinPsiRootGuardTest(unittest.TestCase):
    parser = None

    @classmethod
    def setUpClass(cls):
        available, reason = _has_live_psi_classpath()
        if not available:
            raise unittest.SkipTest(reason)
        stack = contextlib.ExitStack()
        cls.addClassCleanup(stack.close)
        cls.parser = stack.enter_context(ui_source.Parser())

    def analyze(self, source: str, rel_path: str = "app/src/main/java/app/hermes/android/RootSample.kt"):
        nodes = json.loads(self.parser.parse(source))
        return check_root_size.analyze_root_file(nodes, source, rel_path)

    def test_composable_count_8_pass_9_fail(self):
        header = "package app.hermes.android\nimport androidx.compose.runtime.Composable\n"
        res_8 = self.analyze(header + "".join(f"@Composable fun Fn{i}() {{}}\n" for i in range(8)))
        self.assertEqual(res_8.composables, 8)
        self.assertEqual(res_8.violations, [])

        res_9 = self.analyze(header + "".join(f"@Composable fun Fn{i}() {{}}\n" for i in range(9)))
        self.assertEqual(res_9.composables, 9)
        self.assertEqual([(v.kind, v.line) for v in res_9.violations], [("composable", 1)])

    def test_composable_alias_shadowing_comments_strings_and_lambdas(self):
        source = '''package app.hermes.android
import androidx.compose.runtime.Composable as Comp
import com.example.Composable
import com.example.Composable as Fake

// @Comp fun Commented() {}
/* @androidx.compose.runtime.Composable fun BlockCommented() {} */
val snippet = "@Comp fun InString() {}"

@Comp
fun RealAlias(slot: @Comp () -> Unit) {
    val body: @Comp () -> Unit = @Comp { slot() }
    body()
}

@Suppress("@Comp fun InArg()")
@androidx.compose.runtime.Composable
fun RealQualified() {}

@Composable
fun ShadowedByNonCompose() {}

@Fake
fun FakeAlias() {}

@com.example.Composable
fun FakeQualified() {}
'''
        result = self.analyze(source)
        self.assertEqual(result.composables, 2)
        self.assertEqual(result.violations, [])

    def test_composable_wildcard_shadowed_by_explicit_non_compose(self):
        source = """package app.hermes.android
import androidx.compose.runtime.*
import com.example.Composable

@Composable
fun Shadowed() {}

@androidx.compose.runtime.Composable
fun Qualified() {}
"""
        result = self.analyze(source)
        self.assertEqual(result.composables, 1)
        self.assertEqual(result.violations, [])

    def test_state_positives_variants(self):
        cases = {
            "var_by_remember_mutableStateOf": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host() { var count by remember { mutableStateOf(0) } }\n",
                [(4, "remember encloses mutableStateOf")],
            ),
            "val_eq_remember_mutableStateOf": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host() { val count = remember { mutableStateOf(0) } }\n",
                [(4, "remember encloses mutableStateOf")],
            ),
            "multiline_remember_int": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableIntStateOf\n"
                "@Composable fun Host(key: Any) {\n"
                "    val count =\n"
                "        remember(\n"
                "            key,\n"
                "        ) {\n"
                "            mutableIntStateOf(0)\n"
                "        }\n"
                "}\n",
                [(6, "remember encloses mutableIntStateOf")],
            ),
            "qualified_runtime_remember_long": (
                "@androidx.compose.runtime.Composable fun Host() {\n"
                "    val ts = androidx.compose.runtime.remember {\n"
                "        androidx.compose.runtime.mutableLongStateOf(0L)\n"
                "    }\n"
                "}\n",
                [(2, "remember encloses mutableLongStateOf")],
            ),
            "qualified_saveable_remember": (
                "@androidx.compose.runtime.Composable fun Host() {\n"
                "    val text = androidx.compose.runtime.saveable.rememberSaveable {\n"
                "        androidx.compose.runtime.mutableStateOf(\"\")\n"
                "    }\n"
                "}\n",
                [(2, "rememberSaveable encloses mutableStateOf")],
            ),
            "aliased_remember_and_state": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember as keep\n"
                "import androidx.compose.runtime.mutableStateOf as box\n"
                "@Composable fun Host() { val v = keep { box(0) } }\n",
                [(4, "keep encloses box")],
            ),
            "remember_saveable": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "import androidx.compose.runtime.saveable.rememberSaveable\n"
                "@Composable fun Host() { val v = rememberSaveable { mutableStateOf(0) } }\n",
                [(4, "rememberSaveable encloses mutableStateOf")],
            ),
            "remember_serializable": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "import androidx.compose.runtime.saveable.rememberSerializable\n"
                "@Composable fun Host() { val v = rememberSerializable { mutableStateOf(0) } }\n",
                [(4, "rememberSerializable encloses mutableStateOf")],
            ),
            "var_by_custom_delegate": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "@Composable fun Host() { var v by remember { customDelegate() } }\n",
                [(3, "var ... by remember")],
            ),
            "var_by_qualified_custom_delegate": (
                "@androidx.compose.runtime.Composable fun Host() {\n"
                "    var v by androidx.compose.runtime.remember { customDelegate() }\n"
                "}\n",
                [(2, "var ... by remember")],
            ),
            "nested_helper_lambda": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableDoubleStateOf\n"
                "@Composable fun Host() { val v = remember { run { mutableDoubleStateOf(1.0) } } }\n",
                [(4, "remember encloses mutableDoubleStateOf")],
            ),
            "remember_run_mutableStateOf": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host() { val v = remember { run { mutableStateOf(0) } } }\n",
                [(4, "remember encloses mutableStateOf")],
            ),
            "remember_nested_run_chain": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host() { val v = remember { run { run { mutableStateOf(0) } } } }\n",
                [(4, "remember encloses mutableStateOf")],
            ),
            "remember_kotlin_run": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host() { val v = remember { kotlin.run { mutableStateOf(0) } } }\n",
                [(4, "remember encloses mutableStateOf")],
            ),
            "remember_mutableStateOf_also": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host() { val v = remember { mutableStateOf(0).also { } } }\n",
                [(4, "remember encloses mutableStateOf")],
            ),
            "remember_holder_apply": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host() { val v = remember { Holder().apply { mutableStateOf(0) } } }\n",
                [(4, "remember encloses mutableStateOf")],
            ),
            "remember_receiver_apply": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host(x: Any) { val v = remember { x.apply { mutableStateOf(0) } } }\n",
                [(4, "remember encloses mutableStateOf")],
            ),
            "remember_safe_let": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host(x: Any?) { val v = remember { x?.let { mutableStateOf(0) } } }\n",
                [(4, "remember encloses mutableStateOf")],
            ),
            "remember_with": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host(x: Any) { val v = remember { with(x) { mutableStateOf(0) } } }\n",
                [(4, "remember encloses mutableStateOf")],
            ),
            "remember_kotlin_with": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host(x: Any) { val v = remember { kotlin.with(x) { mutableStateOf(0) } } }\n",
                [(4, "remember encloses mutableStateOf")],
            ),
            "remember_key_expr_state_map": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateMapOf\n"
                "@Composable fun Host() { val v = remember(mutableStateMapOf<String, Int>()) { 1 } }\n",
                [(4, "remember encloses mutableStateMapOf")],
            ),
            "remember_named_calculation_lambda": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host(k: Any) { val v = remember(k, calculation = { mutableStateOf(0) }) }\n",
                [(4, "remember encloses mutableStateOf")],
            ),
            "remember_paren_calculation_lambda": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host() { val v = remember(calculation = ({ mutableStateOf(0) })) }\n",
                [(4, "remember encloses mutableStateOf")],
            ),
            "remember_labeled_calculation_lambda": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host() { val v = remember(calculation = lbl@{ mutableStateOf(0) }) }\n",
                [(4, "remember encloses mutableStateOf")],
            ),
            "remember_annotated_calculation_lambda": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                '@Composable fun Host() { val v = remember(calculation = @Suppress("x") { mutableStateOf(0) }) }\n',
                [(4, "remember encloses mutableStateOf")],
            ),
            "remember_saveable_named_init": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "import androidx.compose.runtime.saveable.rememberSaveable\n"
                "@Composable fun Host() { val v = rememberSaveable(init = { mutableStateOf(0) }) }\n",
                [(4, "rememberSaveable encloses mutableStateOf")],
            ),
            "remember_backticked_normalized_message": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host() { val v = `remember` { mutableStateOf(0) } }\n",
                [(4, "remember encloses mutableStateOf")],
            ),
            "remember_opaque_then_direct_state": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableIntStateOf\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host() { val v = remember { { mutableIntStateOf(0) }; mutableStateOf(0) } }\n",
                [(5, "remember encloses mutableStateOf")],
            ),
            "remember_nested_remember_flags_inner_only": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host() { val v = remember { remember { mutableStateOf(0) } } }\n",
                [(4, "remember encloses mutableStateOf")],
            ),
            "remember_holder_eager_state_arg": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host(k: Any) { val v = remember(k) { Holder(mutableStateOf(0)) } }\n",
                [(4, "remember encloses mutableStateOf")],
            ),
            "var_by_remember_returned_factory": (
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Host() { var v by remember { { mutableStateOf(0) } } }\n",
                [(4, "var ... by remember")],
            ),
        }
        for name, (source, expected) in cases.items():
            with self.subTest(case=name):
                result = self.analyze(source)
                self.assertEqual([(v.line, v.message) for v in result.violations], expected)

    def test_all_primitives_and_snapshot_collections(self):
        factories = [
            ("androidx.compose.runtime", "mutableIntStateOf", "0"),
            ("androidx.compose.runtime", "mutableLongStateOf", "0L"),
            ("androidx.compose.runtime", "mutableFloatStateOf", "0f"),
            ("androidx.compose.runtime", "mutableDoubleStateOf", "0.0"),
            ("androidx.compose.runtime", "mutableStateListOf", ""),
            ("androidx.compose.runtime", "mutableStateMapOf", ""),
            ("androidx.compose.runtime", "mutableStateSetOf", ""),
            ("androidx.compose.runtime.snapshots", "SnapshotStateList", ""),
            ("androidx.compose.runtime.snapshots", "SnapshotStateMap", ""),
            ("androidx.compose.runtime.snapshots", "SnapshotStateSet", ""),
        ]
        for pkg, name, arg in factories:
            with self.subTest(factory=f"{pkg}.{name}"):
                source = (
                    "import androidx.compose.runtime.Composable\n"
                    "import androidx.compose.runtime.remember\n"
                    f"import {pkg}.{name}\n"
                    f"@Composable fun Host() {{ val s = remember {{ {name}({arg}) }} }}\n"
                )
                result = self.analyze(source)
                self.assertEqual([(v.line, v.message) for v in result.violations], [(4, f"remember encloses {name}")])

    def test_state_negatives_all_zero_violations(self):
        source = '''package app.hermes.android
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable

class Holder {
    var owned by mutableStateOf(0)
}

@Composable
fun CleanHost(k: Any, foo: Any, value: Int) {
    val updated by rememberUpdatedState(value)
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    val derived = remember(k) { derivedStateOf { updated + 1 } }
    val pure = remember(k) { k.hashCode() }
    val holder = remember(k) { Holder() }
    val savedHolder = rememberSaveable(k, saver = HolderSaver) { Holder() }
    val receiverCall = foo.remember { mutableStateOf(0) }
    val safeCall = sentPhotos()?.remember { mutableStateOf(0) }
    val readOnlyDelegate by remember { customDelegate() }
    val unrelatedState = mutableStateOf(0)
    // remember { mutableStateOf(0) }
    /* remember { mutableStateOf(0) } */
    val literal = "remember { mutableStateOf(0) }"
    val rawLiteral = """
        var x by remember { mutableStateOf(0) }
    """.trimIndent()
}
'''
        result = self.analyze(source)
        self.assertEqual(result.violations, [])

    def test_cached_factory_lambdas_and_local_functions_not_flagged(self):
        cases = {
            "returned_lambda": "val f = remember { { mutableStateOf(0) } }",
            "holder_factory_arg": "val h = remember(k) { Holder(factory = { mutableStateOf(0) }) }",
            "local_named_function": "val f = remember {\n        fun make() = mutableStateOf(0)\n        ::make\n    }",
            "local_block_function": "val f = remember { fun make() { mutableStateOf(0) }; ::make }",
            "anonymous_function": "val f = remember { fun(): Any = mutableStateOf(0) }",
            "run_returning_lambda": "val f = remember { run { { mutableStateOf(0) } } }",
            "factory_containing_run": "val h = remember { Holder(factory = { run { mutableStateOf(0) } }) }",
            "local_var_lambda": "val f = remember { val mk = { mutableStateOf(0) }; mk }",
            "lambda_receiver_of_run": "val v = remember { ({ mutableStateOf(0) }).run { 1 } }",
            "non_stdlib_with_receiver": "val v = remember { other.with(k) { mutableStateOf(0) } }",
        }
        for name, snippet in cases.items():
            with self.subTest(case=name):
                source = (
                    "import androidx.compose.runtime.Composable\n"
                    "import androidx.compose.runtime.mutableStateOf\n"
                    "import androidx.compose.runtime.remember\n"
                    "@Composable fun Host(k: Any, other: Any) {\n"
                    f"    {snippet}\n"
                    "}\n"
                )
                result = self.analyze(source)
                self.assertEqual(result.violations, [], f"Expected 0 violations for {snippet!r}, got {result.violations}")

        shadowed_run = (
            "import androidx.compose.runtime.Composable\n"
            "import androidx.compose.runtime.mutableStateOf\n"
            "import androidx.compose.runtime.remember\n"
            "import com.example.run\n"
            "@Composable fun Host() { val v = remember { run { mutableStateOf(0) } } }\n"
        )
        self.assertEqual(self.analyze(shadowed_run).violations, [])

    def test_run_catching_and_iife_positives(self):
        cases = {
            "run_catching": (
                "val v = remember { runCatching { mutableStateOf(0) } }",
                "",
            ),
            "kotlin_run_catching": (
                "val v = remember { kotlin.runCatching { mutableStateOf(0) } }",
                "",
            ),
            "receiver_run_catching": (
                "val v = remember { k.runCatching { mutableStateOf(0) } }",
                "",
            ),
            "safe_run_catching": (
                "val v = remember { maybe?.runCatching { mutableStateOf(0) } }",
                "",
            ),
            "run_catching_get_or_null": (
                "val v = remember { runCatching { mutableStateOf(0) }.getOrNull() }",
                "",
            ),
            "aliased_kotlin_run_catching": (
                "val v = remember { rc { mutableStateOf(0) } }",
                "import kotlin.runCatching as rc\n",
            ),
            "aliased_kotlin_receiver_run_catching": (
                "val v = remember { k.rc { mutableStateOf(0) } }",
                "import kotlin.runCatching as rc\n",
            ),
            "kotlin_run_catching_despite_shadow": (
                "val v = remember { kotlin.runCatching { mutableStateOf(0) } }",
                "import com.example.runCatching\n",
            ),
            "unshadowed_run_catching_when_other_aliased": (
                "val v = remember { runCatching { mutableStateOf(0) } }",
                "import com.example.runCatching as rc\n",
            ),
            "iife_direct": (
                "val v = remember { { mutableStateOf(0) }() }",
                "",
            ),
            "iife_paren": (
                "val v = remember { ({ mutableStateOf(0) })() }",
                "",
            ),
            "iife_double_paren": (
                "val v = remember { (({ mutableStateOf(0) }))() }",
                "",
            ),
            "iife_invoke": (
                "val v = remember { { mutableStateOf(0) }.invoke() }",
                "",
            ),
            "iife_paren_invoke": (
                "val v = remember { ({ mutableStateOf(0) }).invoke() }",
                "",
            ),
            "iife_safe_invoke": (
                "val v = remember { { mutableStateOf(0) }?.invoke() }",
                "",
            ),
            "iife_paren_safe_invoke": (
                "val v = remember { ({ mutableStateOf(0) })?.invoke() }",
                "",
            ),
            "iife_labeled": (
                "val v = remember { lbl@{ mutableStateOf(0) }() }",
                "",
            ),
            "iife_annotated_paren_close": (
                'val v = remember { @Suppress(")") ({ mutableStateOf(0) })() }',
                "",
            ),
            "iife_inner_annotated_paren_close": (
                'val v = remember { (@Suppress(")") { mutableStateOf(0) })() }',
                "",
            ),
            "iife_with_param": (
                "val v = remember { { x: Int -> mutableStateOf(x) }(0) }",
                "",
            ),
            "iife_backticked_invoke": (
                "val v = remember { ({ x: Int -> mutableStateOf(x) }).`invoke`(0) }",
                "",
            ),
            "iife_nested_both_invoked": (
                "val v = remember { { { mutableStateOf(0) }() }() }",
                "",
            ),
            "iife_inside_run_catching": (
                "val v = remember { runCatching { { mutableStateOf(0) }() } }",
                "",
            ),
            "iife_comment_before_parens": (
                "val v = remember { { mutableStateOf(0) } /* c */ () }",
                "",
            ),
            "iife_comment_before_invoke": (
                "val v = remember { ({ mutableStateOf(0) }) /* c */ .invoke() }",
                "",
            ),
            "annotated_calculation_with_close_paren_string": (
                'val v = remember(calculation = @Suppress(")") { mutableStateOf(0) })',
                "",
            ),
        }
        for name, (snippet, extra_import) in cases.items():
            with self.subTest(case=name):
                source = (
                    "import androidx.compose.runtime.Composable\n"
                    "import androidx.compose.runtime.mutableStateOf\n"
                    "import androidx.compose.runtime.remember\n"
                    f"{extra_import}"
                    "@Composable fun Host(k: Any, maybe: Any?) {\n"
                    f"    {snippet}\n"
                    "}\n"
                )
                result = self.analyze(source)
                self.assertEqual(len(result.violations), 1, f"Expected 1 violation for {snippet!r}, got {result.violations}")

    def test_run_catching_shadowing_and_deferred_lambdas_negatives(self):
        cases = {
            "shadowed_run_catching": (
                "val v = remember { runCatching { mutableStateOf(0) } }",
                "import com.example.runCatching\n",
            ),
            "shadowed_receiver_run_catching": (
                "val v = remember { k.runCatching { mutableStateOf(0) } }",
                "import com.example.runCatching\n",
            ),
            "alias_shadowed_run_catching": (
                "val v = remember { runCatching { mutableStateOf(0) } }",
                "import com.example.other as runCatching\n",
            ),
            "aliased_non_stdlib_run_catching": (
                "val v = remember { rc { mutableStateOf(0) } }",
                "import com.example.runCatching as rc\n",
            ),
            "top_level_deferred_lambda": (
                "val f = { mutableStateOf(0) }",
                "",
            ),
            "remember_deferred_lambda": (
                "val f = remember { { mutableStateOf(0) } }",
                "",
            ),
            "remember_paren_deferred_lambda": (
                "val f = remember { ({ mutableStateOf(0) }) }",
                "",
            ),
            "run_catching_deferred_lambda": (
                "val f = remember { runCatching { { mutableStateOf(0) } } }",
                "",
            ),
            "outer_iife_returning_deferred_lambda": (
                "val f = remember { { { mutableStateOf(0) } }() }",
                "",
            ),
            "paren_lambda_also": (
                "val f = remember { ({ mutableStateOf(0) }).also { } }",
                "",
            ),
            "lambda_non_invoke_method": (
                "val f = remember { { mutableStateOf(0) }.foo() }",
                "",
            ),
            "iife_inside_deferred_factory": (
                "val h = remember { Holder(factory = { { mutableStateOf(0) }() }) }",
                "",
            ),
            "invoke_reference_not_call": (
                "val f = remember { ({ mutableStateOf(0) }).invoke }",
                "",
            ),
            "non_scope_call_with_lambda_arg": (
                "val v = remember { foo({ mutableStateOf(0) }) }",
                "",
            ),
            "non_scope_call_result_invoked": (
                "val v = remember { foo({ mutableStateOf(0) })() }",
                "",
            ),
            "non_scope_call_result_invoke_method": (
                "val v = remember { foo({ mutableStateOf(0) }).invoke() }",
                "",
            ),
        }
        for name, (snippet, extra_import) in cases.items():
            with self.subTest(case=name):
                source = (
                    "import androidx.compose.runtime.Composable\n"
                    "import androidx.compose.runtime.mutableStateOf\n"
                    "import androidx.compose.runtime.remember\n"
                    f"{extra_import}"
                    "@Composable fun Host(k: Any) {\n"
                    f"    {snippet}\n"
                    "}\n"
                )
                result = self.analyze(source)
                self.assertEqual(result.violations, [], f"Expected 0 violations for {snippet!r}, got {result.violations}")

    def test_structure_strips_strings_comments_and_backticks_in_delegate_header(self):
        source = (
            "package app.hermes.android\n"
            "import androidx.compose.runtime.remember\n"
            "internal fun Root() {\n"
            '    val fakeAnn: @Suppress("var") String /* var */ by remember { customDelegate() }\n'
            "    val `var` by remember { customDelegate() }\n"
            "    var real by remember { customDelegate() }\n"
            "}\n"
        )
        counts = check_root_size.structure(self.parser, source)
        self.assertEqual(counts, Counter({("state", "real"): 1}))

    def test_backticked_and_commented_qualified_calls_do_not_bypass(self):
        cases = [
            "val x = `remember` { `mutableStateOf`(0) }",
            "val x = androidx.compose.runtime.`remember` { androidx.compose.runtime.mutableStateOf(0) }",
            "var x by `remember` { customDelegate() }",
            "val x = remember { androidx.compose.runtime.`mutableStateOf`(0) }",
            "val x = androidx.compose\n    .runtime\n    .remember { androidx.compose.runtime.mutableStateOf(0) }",
            "val x = androidx.compose /* c */ .runtime.remember { androidx.compose.runtime.mutableStateOf(0) }",
            "val x = remember { androidx.compose /* c */ .runtime.mutableStateOf(0) }",
            "val x = androidx.`compose`.runtime.`remember` { androidx.compose.runtime.`mutableStateOf`(0) }",
        ]
        for snippet in cases:
            with self.subTest(snippet=snippet):
                source = (
                    "import androidx.compose.runtime.Composable\n"
                    "import androidx.compose.runtime.remember\n"
                    "import androidx.compose.runtime.mutableStateOf\n"
                    "import androidx.compose.runtime.getValue\n"
                    "import androidx.compose.runtime.setValue\n"
                    "@Composable\n"
                    "fun Host() {\n"
                    f"    {snippet}\n"
                    "}\n"
                )
                result = self.analyze(source)
                self.assertEqual(len(result.violations), 1, f"Expected 1 violation for {snippet!r}, got {result.violations}")

    def test_backticked_import_aliases_and_shadowing(self):
        positives = [
            "import androidx.compose.runtime.remember as `keep`\nimport androidx.compose.runtime.mutableStateOf\n@Composable fun H() { val x = `keep` { mutableStateOf(0) } }\n",
            "import androidx.compose.runtime.remember as `var`\n@Composable fun H() { var x by `var` { customDelegate() } }\n",
            "import androidx.compose.runtime.remember as `keep`\n@Composable fun H() { var x by `keep` { customDelegate() } }\n",
            "import androidx.compose.runtime.remember as `my keep`\nimport androidx.compose.runtime.mutableStateOf\n@Composable fun H() { val x = `my keep` { mutableStateOf(0) } }\n",
            "import androidx.compose.runtime.remember\nimport androidx.compose.runtime.mutableStateOf as `ms`\n@Composable fun H() { val x = remember { `ms`(0) } }\n",
            "import androidx.compose.runtime.`remember` as `keep`\nimport androidx.compose.runtime.mutableStateOf\n@Composable fun H() { val x = `keep` { mutableStateOf(0) } }\n",
            "import androidx.compose.runtime.remember as `keep`\nimport androidx.compose.runtime.mutableStateOf\n@Composable fun H() { val x = keep { mutableStateOf(0) } }\n",
            "import androidx.compose.runtime.remember\n@Composable fun H() { var `a'b` by remember { customDelegate() } }\n",
            'import androidx.compose.runtime.remember\n@Composable fun H() { var `a"b` by remember { customDelegate() } }\n',
        ]
        for body in positives:
            with self.subTest(body=body):
                result = self.analyze("import androidx.compose.runtime.Composable\n" + body)
                self.assertEqual(len(result.violations), 1, f"Expected 1 violation for {body!r}, got {result.violations}")

        quote_id = self.analyze(
            "import androidx.compose.runtime.Composable\n"
            "import androidx.compose.runtime.remember\n"
            '@Composable fun H() { var `a"b` by remember { customDelegate() } }\n'
        )
        self.assertEqual([(v.line, v.message) for v in quote_id.violations], [(3, "var ... by remember")])

        aliased_var = self.analyze(
            "import androidx.compose.runtime.Composable\n"
            "import androidx.compose.runtime.remember as `keep`\n"
            '@Composable fun H() { var `a"b` by `keep` { customDelegate() } }\n'
        )
        self.assertEqual([(v.line, v.message) for v in aliased_var.violations], [(3, "var ... by keep")])

        shadowed = (
            "import androidx.compose.runtime.Composable\n"
            "import androidx.compose.runtime.*\n"
            "import com.example.remember as `remember`\n"
            "@Composable fun H() { val x = `remember` { mutableStateOf(0) } }\n"
        )
        self.assertEqual(self.analyze(shadowed).violations, [])

        aliased_comp = (
            "import androidx.compose.runtime.Composable as `Comp`\n"
            "@`Comp` fun A() {}\n"
            "@Comp fun B() {}\n"
        )
        self.assertEqual(self.analyze(aliased_comp).composables, 2)

    def test_backticked_var_identifier_on_val_delegate_not_flagged(self):
        source = (
            "import androidx.compose.runtime.Composable\n"
            "import androidx.compose.runtime.remember\n"
            "import androidx.compose.runtime.getValue\n"
            "@Composable\n"
            "fun Host() {\n"
            "    val `var` by remember { customDelegate() }\n"
            "}\n"
        )
        result = self.analyze(source)
        self.assertEqual(result.violations, [])

    def test_non_compose_remember_and_shadowing_ignored(self):
        source = """package app.hermes.android
import androidx.compose.runtime.*
import com.example.remember

@Composable
fun Host() {
    val a = remember { mutableStateOf(0) }
    val b = androidx.compose.runtime.remember { com.example.mutableStateOf(0) }
    var c by remember { customDelegate() }
}
"""
        result = self.analyze(source)
        self.assertEqual(result.violations, [])

    def test_cli_structure_catches_nested_subdir_and_syntax_error(self):
        with TemporaryDirectory() as tmp:
            repo = Path(tmp)
            _init_temp_repo(repo)
            nested = "app/src/main/java/app/hermes/android/sub/RootNested.kt"
            _write_file(
                repo,
                nested,
                "import androidx.compose.runtime.Composable\n"
                "import androidx.compose.runtime.remember\n"
                "import androidx.compose.runtime.mutableStateOf\n"
                "@Composable fun Nested() { val s = remember { mutableStateOf(0) } }\n",
            )
            summary_file = repo / "summary.md"
            proc = _run_cli(repo, "--structure", env_overrides={"GITHUB_STEP_SUMMARY": str(summary_file)})
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn(f"{nested}:4: remember encloses mutableStateOf", proc.stdout)
            self.assertIn("Root*.kt: 1 files, 4 lines, 1 @Composable, 0 line / 0 composable / 1 state = 1 files, 1 state sites.", proc.stdout)
            self.assertFalse(summary_file.exists())

            broken = "app/src/main/java/app/hermes/android/sub/RootBroken.kt"
            _write_file(repo, broken, "fun broken(\n")
            proc = _run_cli(repo, "--structure")
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn(f"{broken}:2: Kotlin syntax error:", proc.stdout)
            self.assertIn("1 syntax = 2 files", proc.stdout)

    def test_cli_structure_catches_main_activity_regression_and_reports_root_files(self):
        with TemporaryDirectory() as tmp:
            repo = Path(tmp)
            _init_temp_repo(repo)
            _write_file(repo, check_root_size.SOURCE, GROWN_MAIN_ACTIVITY)
            _write_file(
                repo,
                "app/src/main/java/app/hermes/android/RootClean.kt",
                "import androidx.compose.runtime.Composable\n@Composable fun Clean() {}\n",
            )
            proc = _run_cli(repo, "--structure")
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("Root exceeds its limit by 1 lines.", proc.stderr)
            self.assertIn("Root*.kt: 1 files, 2 lines, 1 @Composable, 0 line / 0 composable / 0 state = 0 files, 0 state sites.", proc.stdout)


if __name__ == "__main__":
    unittest.main()
