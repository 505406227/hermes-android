"""Small fixtures exercising the same compiler frontend as the full inventory."""

from collections import defaultdict
import hashlib
import unittest
import zlib

from ui_check import delta, fingerprint, match_keys
from ui_events import Inventory
from ui_graph import FileGraph, Index
from ui_source import Parser, Source, selected


KOTLIN = '''package app.hermes.android
import androidx.compose.runtime.Composable
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.Switch
import androidx.compose.ui.Modifier

enum class Mode(val label: String) { Read("读取"), Share("分享") }
fun show() {}
fun show(title: String) {}
fun execute(before: () -> Unit) {}

@Composable fun Tile(title: String, enabled: Boolean, go: () -> Unit) {
    Button(onClick = go, enabled = enabled) { Text(title) }
}
@Composable fun EventPanel(onDismiss: () -> Unit, onSave: () -> Unit, before: () -> Unit = {}) {
    Button(onClick = { onDismiss(); onSave() }) { Text("保存") }
    Button(onClick = { execute(before) }) { Text("检查") }
}
@Composable fun OptionalRow(onClick: (() -> Unit)? = null) {
    if (onClick != null) Button(onClick = onClick) { Text("可选") }
}
@Composable fun MissingPage() {
    Button(onClick = {}) { Text("孤立") }
}
@Composable fun HomeScreen() {
    val emoji = "🍰"
    var counter = 0
    var error = ""
    LaunchedEffect(counter) { show("effect") }
    val label = stringResource(R.string.back)
    Tile("返回", enabled = false, ::show)
    Tile("返回", true) { show("取消") }
    Button(onClick = { counter++ }) { Text(label) }
    Button(onClick = { error = "稍后重试" }) { Text(if (counter == 0) "打开" else "关闭") }
    Switch(checked = true, onCheckedChange = null)
    Mode.entries.forEach { value -> Button(onClick = { show(value.label) }) { Text(value.label) } }
    for (i in 1..3) Button(onClick = { show(i.toString()) }) { Text("第$i") }
    Modifier.combinedClickable(onClick = { show() }, onLongClick = { show("详细") })
    EventPanel(onDismiss = { show() }, onSave = { show("保存") })
    OptionalRow()
    val local = { show() }
    Button(onClick = local) { Text("别名") }
    val callback = { name: String -> show(name) }
    when (counter) { 1, 2 -> show(); else -> callback("其他") }
}
'''

MANIFEST = '''<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application>
<activity android:name=".Share"><intent-filter><action android:name="android.intent.action.SEND"/>
<data android:mimeType="text/plain"/><data android:mimeType="image/*"/>
</intent-filter></activity><service android:name=".Local"/></application></manifest>'''
STRINGS = '<resources><string name="back">返回上一级</string></resources>'
EXTENSION = """document.addEventListener('click', pick);
switch (command) {
  case "copy": copySelection(); break;
  case "open": openTarget(); break;
}
"""


class Rows(defaultdict):
    def __init__(self):
        super().__init__(list)

    def stream(self, key):
        return self[key]

    def write(self, key, row):
        self[key].append(row)


def collect(parser, kotlin):
    sources = []
    for path, text in (("java/Fixture.kt", kotlin), ("AndroidManifest.xml", MANIFEST),
                       ("res/values/strings.xml", STRINGS), ("assets/test.js", EXTENSION)):
        packed = zlib.compress(parser.parse(text)) if path.endswith(".kt") else b""
        src = Source("app/src/main/" + path, text, hashlib.sha256(text.encode()).hexdigest(), packed)
        if any(row[0] == "!" for row in src.rows()):
            raise SyntaxError(path)
        sources.append(src)
    index = Index(sources)
    out = Rows()
    inv = Inventory(index, out)
    for src in sources:
        graph = FileGraph(src, index)
        out["calls"].extend(c.record() for c in graph.calls)
        inv.scan(graph)
    inv.finish()
    return out


class InventoryTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        with Parser() as parser:
            cls.rows = collect(parser, KOTLIN)
            cls.changed = collect(parser, "\n// A new line\n" + KOTLIN.replace("返回", "上一步"))

    def test_source_scope(self):
        self.assertTrue(selected("app/src/main/java/Foo.kt"))
        self.assertTrue(selected("app/src/debug/AndroidManifest.xml"))
        self.assertFalse(selected("app/src/androidTest/java/NotAFeature.kt"))
        self.assertFalse(selected("app/build/src/main/java/Foo.kt"))

    def test_template_instances_not_merged(self):
        tiles = [r for r in self.rows["actions"] if r["control"] == "Tile"]
        self.assertEqual(2, len(tiles))
        self.assertEqual(2, len({r["id"] for r in tiles}))
        self.assertEqual({"false", "true"}, {r["semantics"]["enabled"] for r in tiles})
        self.assertEqual('"返回"', tiles[0]["label"])
        self.assertTrue(all(r["callbackPath"] == ["onClick", "go"] for r in tiles))
        self.assertFalse(self.rows["collisions"])

    def test_controls_alias_and_state(self):
        actions = self.rows["actions"]
        self.assertEqual({"onClick", "onLongClick"},
                         {r["event"] for r in actions if r["control"] == "combinedClickable"})
        states = [r for r in actions if "counter ++" in r["writes"]]
        self.assertEqual("返回上一级", states[0]["resources"]["back"][0]["text"])
        self.assertTrue(any(r["labelStates"] and 'error = "稍后重试"' in r["writes"] for r in actions))
        self.assertTrue(any(h["expression"] == '"稍后重试"' for h in self.rows["hints"]))
        self.assertTrue(any(r["aliases"] and r["aliases"][0]["name"] == "local" for r in actions))
        self.assertTrue(any(r["control"] == "Switch" and r["reason"] == "null"
                            for r in self.rows["exclusions"]))

    def test_callbacks_and_missing_callers(self):
        actions = self.rows["actions"]
        self.assertTrue(any(r["label"] == '"检查"' and r["status"] == "operation" for r in actions))
        self.assertTrue(any("callback-as-argument" in r["review"] for r in actions))
        self.assertTrue(any(r["status"] == "omitted-by-callers" for r in actions))
        self.assertTrue(any(r["name"] == "MissingPage" for r in self.rows["unbound"]))
        self.assertTrue(any({n["parameter"] for n in e["next"]} == {"onDismiss", "onSave"}
                            for e in self.rows["flow"]))

    def test_enum_and_loop(self):
        labels = {r["label"] for r in self.rows["actions"] if r["labelSource"] == "option-enum"}
        self.assertEqual({'"读取"', '"分享"'}, labels)
        values = {r["option"][0] for r in self.rows["actions"] if r["label"] == '"第$i"'}
        self.assertEqual({"1", "2", "3"}, values)
        self.assertEqual({"1", "2", "else"}, {r["value"] for r in self.rows["routes"]})

    def test_effect_dependency_is_not_callback(self):
        effects = [r["handler"] for r in self.rows["effects"] if r.get("control") == "LaunchedEffect"]
        self.assertEqual(["trailing"], [item["event"] for item in effects])

    def test_platform(self):
        self.assertEqual(2, sum(r["status"] == "intent" for r in self.rows["actions"]))
        self.assertEqual(1, sum(r["status"] == "internal-component" for r in self.rows["actions"]))
        self.assertEqual({"copy", "open"}, {r["event"] for r in self.rows["actions"] if r["status"] == "web-command"})
        self.assertTrue(any(r["event"] == "click" for r in self.rows["actions"]))

    def test_equivalence_candidates_are_not_accepted_automatically(self):
        row = next(r for r in self.rows["actions"] if r["control"] == "Tile")
        old_row = {"matchKeys": match_keys(row)}
        replacement = dict(row, control="NewAction", trace=["new-control"], label='"返回"')
        new_row = {"matchKeys": match_keys(replacement)}
        self.assertEqual(old_row, new_row)
        changes = list(delta({"old": old_row}, {"a": new_row, "b": new_row}))
        lost = next(change for change in changes if change["id"] == "old")
        self.assertEqual("removed", lost["change"])
        self.assertEqual(["a", "b"], [peer["id"] for peer in lost["candidates"]])

    def test_identity_and_diff(self):
        def mapped(out):
            return {r["id"]: {"digest": fingerprint(r)} for r in out["actions"]}
        old = mapped(self.rows)
        new = mapped(self.changed)
        self.assertEqual(set(old), set(new))
        self.assertEqual(2, sum(r["change"] == "changed" for r in delta(old, new)))
        self.assertEqual({"removed", "added"}, {r["change"] for r in delta({"a": {}}, {"b": {}})})


if __name__ == "__main__":
    unittest.main()
