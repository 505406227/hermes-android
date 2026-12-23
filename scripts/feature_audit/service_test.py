"""Small offline regression fixtures for the static service audit."""

from collections import defaultdict, namedtuple
from hashlib import sha256
from io import BytesIO
from types import SimpleNamespace
import unittest
from zipfile import ZipFile

from service_android import handlers
from service_catalog import attribution
from service_check import BOUNDARIES, action_candidates
from service_components import manifest
from service_connector import NAME, inspect
from service_evidence import annotate
from service_http import builder_routes, scan_http
from service_index import Inventory
from service_rpc import bind_calls
from service_python import Graph, route_key, safe_target


class KotlinChecks(unittest.TestCase):
    def scan(self, file, owner, *calls):
        ledger = Inventory()
        src = SimpleNamespace(path=file + ".kt", text="PublicPageLink(", span=lambda a, b: a)
        ledger.source(src.path, src.text, "production")
        signature = "app.hermes.android." + file + "." + owner
        symbol = namedtuple("Symbol", "name id")(owner.split(".")[-1], signature)
        graph = SimpleNamespace(src=src, calls=[])
        for line, (target, *values) in enumerate(calls, 1):
            fields = [(k, v, v, "") for k, v in values[0].items()] if values and isinstance(values[0], dict) else [
                (None, value, value, "") for value in values]
            graph.calls.append(SimpleNamespace(
                src=src, owner=symbol, name=target, signature=signature, kind="C", arguments=fields,
                line=line, id=signature + str(line), receiver="", display=target,
                params=lambda fields=fields: [field[:3] for field in fields]))
        scan_http(ledger, graph)
        if file == "AboutHermes":
            attribution(ledger, graph, {"repository": "https://github.com/505406227/hermes-android"})
        if file == "TaskRecoveryHost":
            for call in graph.calls:
                handlers(ledger, call, file)
        annotate(ledger)
        return ledger

    def test_attribution_uses_url_slot_and_retains_copy_as_local(self):
        for extras in ({"index": "1", "count": "4"}, {"copyLabel": '"copy"', "links": "links"}):
            args = dict(title='"feedback"', **extras, url='"$repository/issues"')
            ledger = self.scan("AboutHermes", "FeedbackLink", ("LinkRow", args))
            self.assertFalse(ledger.notes)
            row, = ledger.rows.values()
            self.assertEqual("https://github.com/505406227/hermes-android/issues", row["endpoint"])
            self.assertEqual("handoff", row["evidence_class"])
        bad = self.scan("AboutHermes", "FeedbackLink", ("LinkRow", {"copyLabel": '"https://example.com"'}))
        self.assertTrue(bad.notes)
        self.assertFalse(bad.rows)

    def test_binary_archive_read_and_export_are_distinct(self):
        for body, method, owner, builder, args, path in [
            ("null", "GET", "readAgentFile", ("resolve", '"/api/fs/download"'), "url", "/api/fs/download"),
            ("body", "POST", "downloadProfileArchive", ("profileUrl", "name", '"export"', '"download"'),
             'profileUrl(name, "export", "download")', "/api/profiles/{name}/export/download"),
        ]:
            ledger = self.scan("AgentDistributionClient", owner, builder, ("executeBinary", args, body))
            self.assertFalse(ledger.notes)
            row, = ledger.rows.values()
            self.assertEqual((method, path, "private"), (row["operation"], row["endpoint"], row["policy"]))
            self.assertTrue(self.scan("AgentDistributionClient", owner, builder, ("executeBinary", args, "other")).notes)
        transport = self.scan("AgentDistributionClient", "executeBinary", ("newCall", "request"))
        self.assertEqual(["transport"], [r["kind"] for r in transport.rows.values()])

    def test_directory_operations_are_bound_at_callers(self):
        paths = ["/api/profiles", "/api/profiles/active"]
        reads = [("read", '"' + path + '"', "limit") for path in paths]
        ledger = self.scan("NativeGateway", "fetchDirectory", *reads)
        self.assertEqual(paths, [r["endpoint"] for r in ledger.rows.values()])
        self.assertTrue(self.scan("NativeGateway", "fetchDirectory", reads[0]).notes)
        calls = [("dashboardJson", "request", "limit")] * 3
        delegated = self.scan("NativeGateway", "fetchDirectory.read", *calls)
        self.assertEqual(["transport"] * 3, [r["kind"] for r in delegated.rows.values()])
        self.assertTrue(self.scan("NativeGateway", "other.read", *calls).notes)

    def test_nested_connector_result_uses_only_the_frozen_local_path(self):
        file = "MobileConnectorProtocolV2"
        signature = "app.hermes.android." + file + ".submitResult.deliver"
        path = '"devices/${binding.id}/results/${request.id}"'
        for keyword in ("val", "var"):
            source = keyword + " path = " + path
            src = SimpleNamespace(path=file + ".kt", text=source, span=lambda a, b: a)
            symbol = namedtuple("Symbol", "name id")("deliver", signature)
            call = SimpleNamespace(
                src=src, owner=symbol, name="send", signature=signature, kind="C", start=100, line=2,
                id="nested", receiver="", arguments=[("method", '"POST"', 0, ""), ("path", "path", 0, "")],
                params=lambda: [("method", '"POST"', 0), ("path", "path", 0)])
            graph = SimpleNamespace(src=src, calls=[call], variable=lambda name, at:
                                    ["D", source, 50, name, "", path, 50, True])
            ledger = Inventory()
            ledger.source(src.path, source, "production")
            scan_http(ledger, graph)
            if keyword == "var":
                self.assertTrue(ledger.notes)
                self.assertFalse(ledger.rows)
            else:
                self.assertFalse(ledger.notes)
                row, = ledger.rows.values()
                self.assertEqual("POST", row["operation"])
                self.assertEqual("/api/plugins/hermes-mobile-app-connector/devices/{binding.id}/results/{request.id}",
                                 row["endpoint"])
        direct = self.scan(file, "getRequest", ("send", {"method": '"GET"', "path": '"requests/$requestId"'}))
        self.assertEqual(["/api/plugins/hermes-mobile-app-connector/requests/{requestId}"],
                         [r["endpoint"] for r in direct.rows.values()])

    def test_preview_and_session_get(self):
        preview = self.scan("AnalyticsAndPreviewClient", "fetchExternalPreview", ("executeStrictGetObject", "url"))
        self.assertEqual({("/api/git/github-pr", "private"), ("/api/linear/issue", "private")},
                         {(r["endpoint"], r["policy"]) for r in preview.rows.values()})
        details = self.scan("SessionControlClient", "reviewSession", ("executeStrictHttpJson", "url"))
        row, = details.rows.values()
        self.assertEqual(("GET", "/api/sessions/{id}"), (row["operation"], row["endpoint"]))

    def test_socket_delegation_keeps_routes_distinct(self):
        sinks = self.scan("ObservedSocket", "openObservedSocket",
                          ("newWebSocket", "request", "listener"), ("newWebSocket", "request", "callbacks"))
        self.assertEqual(["transport"] * 2, [r["kind"] for r in sinks.rows.values()])
        self.assertIn("openObservedSocket", BOUNDARIES)
        for file, owner, paths in [
            ("BotScreenClient", "openStream", ["/api/display/ws", "{same-origin observe.path}"]),
            ("TerminalClient", "connectTab", ["/api/host-terminal", "/api/pty", "/api/console"]),
            ("TerminalClient", "closeTab", ["/api/host-terminal"]),
            ("LiveVoiceClient", "driveSpeakOnDirectOriginSocket", ["/api/audio/speak-stream"]),
            ("LiveVoiceClient", "driveTranscribeOnDirectOriginSocket", ["/api/audio/transcribe-stream"]),
        ]:
            for dispatch in ("openObservedSocket", "newWebSocket"):
                calls = self.scan(file, owner, (dispatch,))
                self.assertEqual(paths, [r["endpoint"] for r in calls.rows.values()])
        voice = self.scan("LiveVoiceClient", "runDirectLiveWebSocket", ("openObservedSocket",))
        self.assertEqual({"voice.direct." + s for s in ("gpt", "xai", "gemini", "elevenlabs")},
                         {r["service_id"] for r in voice.rows.values()})
        self.assertTrue(self.scan("Other", "newFeature", ("openObservedSocket",)).notes)

    def test_transcript_playback_and_storage_recovery(self):
        stream = self.scan("TranscriptStream", "open", ("newCall", "request"))
        row, = stream.rows.values()
        self.assertEqual(("media.remote", "GET", "unknown"), (row["service_id"], row["operation"], row["availability"]))
        storage = self.scan("TaskRecoveryHost", "ErrorRecoveryHost",
                            ("startActivity", "Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)"))
        row, = storage.rows.values()
        self.assertEqual(("local-leg", "none"), (row["evidence_class"], row["requirement"]))
        self.assertTrue(self.scan("TaskRecoveryHost", "ErrorRecoveryHost", ("startActivity", "anotherIntent")).notes)


class EvidenceChecks(unittest.TestCase):
    def parse(self, text, file="hermes_cli/demo.py", finish=True):
        ledger = Inventory()
        graph = Graph(ledger)
        graph.scan(file, text, "pinned-runtime", "upstream/" + file)
        if finish:
            graph.finish()
            annotate(ledger)
        self.assertEqual([], ledger.notes)
        return graph

    def test_static_is_not_live(self):
        graph = self.parse('import httpx\nclient = httpx.Client()\nclient.get("https://a.example/path")\n')
        rows = list(graph.service.rows.values())
        self.assertTrue(any(r["kind"] == "python-call" and r["operation"] == "GET" for r in rows))
        for row in rows:
            self.assertIn(row["availability"], {"unknown", "not-applicable"})
            self.assertEqual(row["runtime_evidence"], "not-executed")
            if row["kind"] in {"literal", "declaration", "import"}:
                self.assertEqual(row["evidence_class"], "reference")

    def test_mapping_key_and_socket_are_not_http(self):
        graph = self.parse('import socket\nclaims.get("https://host.example/metadata")\nsocket.socket(socket.AF_UNIX)\n')
        self.assertFalse(any(r["kind"] == "python-call" for r in graph.service.rows.values()))
        self.assertTrue(any(r["transport"] == "unix" for r in graph.service.rows.values()))

    def test_workspace_download_namespaces_and_json_transport(self):
        def bound(name, transport, paths=(), method=None):
            records = Inventory()
            src = SimpleNamespace(path="WorkspaceFileClient.kt", span=lambda a, b: '"' + paths[a] + '"')
            records.source(src.path, "", "production")

            def call(target, fields=()):
                return SimpleNamespace(src=src, name=target, line=1, id=name + "." + target, arguments=fields,
                                       receiver="Request.Builder()", signature=name, owner=SimpleNamespace(name=name, id=name))

            group = [call("endpoint", [(None, i, i, "")]) for i in range(len(paths))]
            if method:
                group.append(call(method))
            builder_routes(records, "WorkspaceFileClient", name, [*group, call(transport)])
            return records

        endpoints = ("/api/fs/download", "/api/files/download")
        for old in (True, False):
            entries = (bound("downloadFile", "executeBytes") if old else
                       bound("streamDownload", "execute", endpoints))
            self.assertFalse(entries.notes)
            self.assertEqual({("GET", path, "media") for path in endpoints},
                             {(r["operation"], r["endpoint"], r["policy"]) for r in entries.rows.values()})
        self.assertTrue(bound("streamDownload", "execute", endpoints[:1]).notes)
        wrapper = bound("executeJson", "execute")
        self.assertFalse(wrapper.notes or wrapper.rows)
        for name, url, method in (("uploadStream", "/api/files/upload-stream", "post"),
                                  ("deleteFile", "/api/files", "delete"),
                                  ("writeText", "/api/fs/write-text", "post")):
            rows = bound(name, "executeJson", [url], method).rows.values()
            self.assertEqual([(method.upper(), url, "mutation")],
                             [(r["operation"], r["endpoint"], r["policy"]) for r in rows])

    def test_route_parameters_preserve_verb(self):
        self.assertEqual(route_key("GET", "/a/{path}/?mode=two"), route_key("GET", "/a/{key}"))
        self.assertNotEqual(route_key("PATCH", "/a/{path}"), route_key("GET", "/a/{path}"))

    def test_removed_route_not_mistaken_for_success(self):
        graph = self.parse('''@router.get("/api/mcp/catalog")
async def old():
    return {"entries": [], "diagnostics": []}
@router.post("/api/mcp/catalog/install")
async def gone():
    raise HTTPException(status_code=410)
''', finish=False)
        ledger = graph.service
        ledger.source("fixture.kt", "", "production")
        first = ledger.add("fixture.kt", 1, "demo", "read", "hermes.rest.mcp", "GET", "/api/mcp/catalog")
        second = ledger.add("fixture.kt", 2, "demo", "install", "hermes.rest.mcp", "POST", "/api/mcp/catalog/install")
        graph.finish()
        self.assertEqual(["constant-empty-lists"], list(ledger.rows[first]["binding_limits"].values()))
        self.assertEqual(["unconditional-error"], list(ledger.rows[second]["binding_limits"].values()))
        self.assertEqual([[410]], list(ledger.rows[second]["conditional_errors"].values()))

    def test_distinct_rpc_handlers_named_underscore(self):
        graph = self.parse('''@method("session.first")
def _():
    pass
@method("session.second")
def _():
    pass
''', "tui_gateway/methods_example.py")
        targets = {b for _, b, rel in graph.service.edges if rel == "handler"}
        self.assertEqual(len(targets), 2)

    def test_callback_forwarded_to_host_worker(self):
        graph = self.parse('''from urllib.request import urlopen
def upstream():
    return urlopen("https://host.example/t")
def dispatch():
    return run_in_threadpool(upstream)
''')
        self.assertIn(("hermes_cli.demo.dispatch", "hermes_cli.demo.upstream", "symbol"), graph.service.edges)

    def test_no_query_or_userinfo_in_upstream_urls(self):
        self.assertEqual("https://test.invalid/service", safe_target(
            "https://userinfo@test.invalid/service?unused=value#private"))
        self.assertEqual("{runtime destination}", safe_target("https://test.invalid/token/opaque"))

    def test_fingerprint_and_record_collisions_fail(self):
        inv = Inventory()
        inv.source("input", "origin", "production")
        with self.assertRaises(ValueError):
            inv.source("input", "different", "production")
        inv.add("input", 1, "owner", "call", "unit", "GET", "/")
        with self.assertRaises(ValueError):
            inv.add("input", 1, "owner", "call", "unit", "GET", "/", effect="mutation")

    def test_optional_connector_is_verified_without_extraction(self):
        raw = BytesIO()
        with ZipFile(raw, "w") as archive:
            archive.writestr(f"hermes-official-plugins-fixture/{NAME}/plugin.yaml", b"fixture")
        expected = {"plugin.yaml": sha256(b"fixture").hexdigest()}
        self.assertEqual({"plugin.yaml": b"fixture"}, inspect(raw.getvalue(), "fixture", expected))
        with self.assertRaises(ValueError):
            inspect(raw.getvalue(), "fixture", {"plugin.yaml": sha256(b"other").hexdigest()})

    def test_slash_metadata_is_a_reference_on_both_snapshots(self):
        for name in ("SlashCommandSpec", "UpstreamSlashCommandSpec"):
            inventory = Inventory()
            src = SimpleNamespace(path="SlashCommandOverlay.kt", span=lambda a, b: '"session.mutate"')
            inventory.source(src.path, "", "production")
            call = SimpleNamespace(src=src, kind="C", name=name, line=1, signature="commands", id="fixture",
                                   owner=SimpleNamespace(id="commands"),
                                   params=lambda: [("label", 0, 0), ("rpcMethod", 0, 0)])
            bind_calls(inventory, SimpleNamespace(calls=[call]), "SlashCommandOverlay")
            annotate(inventory)
            row, = inventory.rows.values()
            self.assertEqual(row["operation"], "session.mutate")
            self.assertEqual(row["evidence"], "slash-metadata")
            self.assertEqual(row["evidence_class"], "reference")

    def test_queries_do_not_prove_network_access(self):
        inventory = Inventory()
        manifest(inventory, "AndroidManifest.xml", '''<manifest xmlns:android="http://schemas.android.com/apk/res/android">
          <queries><package android:name="com.android.vending"/></queries><application/>
        </manifest>''')
        annotate(inventory)
        row, = inventory.rows.values()
        self.assertEqual(row["evidence"], "package-visibility-only")
        self.assertEqual(row["availability"], "not-applicable")

    def test_trace_uses_only_corresponding_event_and_terminates_on_cycles(self):
        action = dict(id="demo", trace=["start"], callbackPath=["pressed"], calls=[])
        match = action_candidates(
            action, dict.fromkeys(("start", "x", "y", "z")), {("start", "pressed"): ["x"], ("start", "else"): ["z"]},
            {"y": ["site"], "z": ["different"]}, {"x": ["y"], "y": ["x"]})
        self.assertEqual([{"path": ["x", "y"], "evidence": ["site"]}], match["candidates"])

    def test_missing_trace_is_never_called_offline(self):
        match = action_candidates({"id": "demo"}, {}, {}, defaultdict(set), {})
        self.assertEqual(match["result"], "no-static-join")


if __name__ == "__main__":
    unittest.main()
