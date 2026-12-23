"""Kotlin REST, streaming and RPC transport bindings from the production PSI tree."""

from __future__ import annotations

from collections import defaultdict
from pathlib import Path
import re

from service_index import PHONE, HERMES, REMOTE, RUNTIME, RELAY, OS
from ui_source import norm


def values(c):
    return [norm(c.src.span(start, end)) for _, start, end, _ in c.arguments]


def literal(arg):
    return arg[1:-1] if re.fullmatch(r'"[^"]*"', arg) else ""


def template(path):
    return re.sub(r"\$\{([^}]+)}|\$(\w+)", lambda m: "{" + (m[1] or m[2]) + "}", path)


def segment(value):
    return literal(value) or "{" + value.removesuffix(".toString()") + "}"


def verb(c, group):
    methods = [literal(arg) for arg in values(c)]
    for method in methods:
        if method in {"GET", "POST", "PUT", "PATCH", "DELETE", "HEAD"}:
            return method
    for call in group:
        if call.name in {"post", "put", "patch", "delete"} and len(call.arguments) <= 1:
            if "Request" in call.receiver or "Builder" in call.receiver:
                return call.name.upper()
    return "GET"


def suffix(parts):
    return "".join("/" + segment(p) for p in parts)


def rest(service, c, method, path, *, via="", condition="", **kw):
    path = template(path)
    if not path.startswith("/") or not method:
        raise ValueError((c.signature, c.line, method, path))
    name = c.owner.name
    area = path.split("/")[2] if path.startswith(("/api/", "/v1/")) else "auth"
    auth = area == "auth" or name in {"signInWithPassword", "signIn", "refreshCall"}
    remote = auth or name in {"probeServerHealth", "supportsNativeLogin"}
    side = method not in {"GET", "HEAD"} or name in {"rescanDashboardPlugins", "getSkillHubScan"}
    policy, effect = ("mutation", "change") if side else ("read", "read")
    if name in {"listPrs", "testConnection", "testPlatform", "testMcpServer", "tools",
                "validateCustomEndpoint", "validateProviderCredential", "runSecurityAudit", "runDoctor"}:
        policy, effect = "private", "user-check"
    if auth or "/oauth" in path or "/onboarding/" in path:
        policy, effect = "oauth", "auth" if side or "authorize" in path else "auth-status"
    if name in {"downloadProfileArchive", "readAgentFile", "downloadBackup", "revealEnvVar", "createFileTicket",
                "mintCloudAgentToken", "listCredentialPool", "getRawYamlConfig", "getPortalStatus",
                "fetchPortalStatus", "mintWsTicket", "ticketedRequest", "requestSttLease", "requestTtsLease",
                "transcribeAudioFile", "synthesizeSpeech", "getOAuthStatus", "getNousHandoffStatus"}:
        policy, effect = "private", "sensitive"
    if not side and ("/hub" in path or "/catalog" in path or name.startswith("searchHuggingFace")):
        policy = "market"
    if name in {"installMcpCatalogEntry", "installAgentPlugin", "installCatalogPlatform", "updateAgentPlugin",
                "installRuntime", "startDownload", "installSkillHub", "downloadBrowsedModel", "updateAllAgentPlugins"}:
        policy, effect = "artifact", "acquire"
    if not side and name in {"download", "readDataUrl", "prepareManagedSave", "downloadFile", "streamDownload"}:
        policy = "media"
    args = dict(transport="http(s)", executor=PHONE, requirement="required" if remote else "conditional",
                effect=effect, policy=policy, via=via, downstream=REMOTE if remote else HERMES,
                condition=condition, evidence="bound-request")
    args.update(kw)
    return service.call(c, "hermes.rest." + area, method, path, **args)


# Paths assembled using shared fields, alternate endpoints and HTTP clients in another file.
# A tuple means multiple invocations in lexical order. A list means branches of one invocation.
FIELD_ROUTES = {
    "AnalyticsAndPreviewClient": ("executeStrictGetObject", {
        "fetchAnalytics": ("/api/analytics/usage", "/api/analytics/models"),
        "fetchEnhancedAnalytics": ("/api/analytics/usage", "/api/analytics/models"),
        "fetchExternalPreview": ["/api/git/github-pr", "/api/linear/issue"],
        "fetchGitHubPrPreviewInternal": "/api/git/github-pr",
        "fetchLinearIssuePreviewInternal": "/api/linear/issue",
    }),
    "Api": ("dashboardObject", {
        "getSessionMessagesOutcome": "/api/sessions/{session}/messages",
        "relayRows": "/api/sessions/{session}/messages", "metadata": "/api/sessions/{session}",
        "profileHistory": "/api/profiles/sessions", "load": "/api/sessions",
    }),
    "VoiceAudioClient": ("executePostJson", {
        "transcribeAudioFile": "POST /api/audio/transcribe", "synthesizeSpeech": "POST /api/audio/speak",
    }),
    "NativeGateway": ("dashboardJson", {
        "fetchDirectory": ("/api/profiles", "/api/profiles/active"),
        "ticketedRequest": "POST /api/auth/ws-ticket",
    }),
    "MultiServerAndCloudClient": ("executeStrictJson", {
        "fetchCloudMachines": ["GET /api/cloud/machines", "POST /api/cloud/machines/refresh"],
        "fetchCloudAgents": "/api/cloud/agents", "startCloudAgent": "POST /api/cloud/agents/{id}/start",
        "connectCloudAgent": "POST /api/cloud/agents/{id}/connect",
        "mintCloudAgentToken": "POST /api/cloud/agents/{id}/token",
    }),
    "SessionControlClient": ("executeStrictHttpJson executeStrictDelete", {
        "fetchMutationSnapshot": ("/api/sessions/{id}/mutation-snapshot", "/api/sessions/{id}/mutation-snapshot"),
        "patchSessionRaw": "PATCH /api/sessions/{id}", "deleteSession": "DELETE /api/sessions/{id}",
        "searchSessions": "/api/sessions/search", "expandMessage": "/api/sessions/{id}/messages/{mid}",
        "fetchModelCatalogHttp": "/api/model/options", "bulkDeleteSessions": "POST /api/sessions/bulk-delete",
        "emptySessionCount": "/api/sessions/empty/count", "deleteEmptySessions": "DELETE /api/sessions/empty",
        "fetchSessionMetadata": "/api/sessions/{id}", "reviewSession": "/api/sessions/{id}",
        "readProjectPath": ["/api/fs/list", "/api/fs/read-text"],
    }),
    "ScheduledTaskClient": ("request requestStrict", {
        "listForOwner": "/api/cron/jobs", "get": "/api/cron/jobs/{id}",
        "pausedTarget": "/api/cron/jobs/paused/{draft}",
        "submitCreation": ("POST /api/cron/jobs", "POST /api/cron/jobs/paused/{draft}"),
        "editDirect": "PUT /api/cron/jobs/{id}", "edit": "PUT /api/cron/jobs/{id}",
        "act": ["POST /api/cron/jobs/{id}/" + a for a in ("pause", "resume", "trigger")],
        "cancelRun": "POST /api/cron/jobs/{id}/cancel", "deliveryTargets": "/api/cron/delivery-targets",
        "safeBlueprintPrefills": "/api/cron/blueprints", "blueprints": "/api/cron/blueprints",
        "instantiateBlueprint": "POST /api/cron/blueprints/instantiate", "deleteJob": "DELETE /api/cron/jobs/{id}",
        "listedHistory": "/api/cron/jobs/{id}/runs", "runReply": "/api/sessions/{id}/messages",
        "verifyCompressionChain": ("/api/sessions/{id}", "/api/sessions/{id}/timeline"),
    }),
    "ServerDeliveryClient": ("request json", {
        "download": "/api/media", "checkDirectory": "/api/files", "stat": "/api/fs/stat",
        "prepareManagedSave": ("/api/media", "/api/fs/download"),
        "reportSource": "/api/fs/download", "readFile": "/api/fs/download",
    }),
    "ReportExports": ("json", {
        "preview": "/api/fs/export-report/preflight", "export": "POST /api/fs/export-report",
    }),
    "AutoArchivePolicy": ("executeJson", {"read": "/api/config", "save": "PUT /api/config"}),
    "BotCreation": ("awaitReceipt", {"submit": "POST /api/profiles"}),
}

DIRECT = {
    ("AccountBillingClient", "fetchPortalStatus"): "/api/portal",
    ("ConversationTimeline", "fetchIndex"): "/api/sessions/{id}/timeline",
    ("HermesFeatures", "fetchApiCapabilities"): "/v1/capabilities",
    ("HermesLoginProtocol", "fetchAuthProviders"): "/api/auth/providers",
    ("HermesLoginProtocol", "verifyIdentity"): "/api/auth/me",
    ("HermesLoginProtocol", "supportsNativeLogin"): "/api/status",
    ("MultiServerAndCloudClient", "probeServerHealth"): "/api/status",
    ("SystemOpsClient", "downloadBackup"): "/api/ops/backup/download",
    ("TerminalClient", "mintWsTicket"): "POST /api/auth/ws-ticket",
}

# Each selector is an actual per-operation wrapper. The shared network sink is
# inventoried separately. Do not infer a call from a capability key or comment.
BUILDERS = {
    "ProviderManagementClient": "executeJsonObject",
    "ModelAdvancedClient": "executeJsonObject",
    "MessagingChannelsClient": "executeJson",
    "WorkspaceFileClient": "executeJson executeBytes execute",
    "VaultAndConfigClient": "executeJson",
    "LiveVoiceClient": "executeJson requestAudioLease",
    "SystemOpsClient": "executeString",
    "KanbanClient": "executeStrictJson executeWrite",
    "AgentDistributionClient": "executeJson executeBinaryPost executeBinary",
    "GatewayConnectionClient": "executeStrictJson",
    "SessionBatchActions": "executeWrite",
    "GitClient": "endpoint postJsonObject",
    "LocalModelsClient": "getJson getJsonOrNullIfUnsupported postJson executeJson",
}


def field_routes(service, file, name, group):
    controls, routes = FIELD_ROUTES[file]
    calls = [c for c in group if c.name in controls.split() and not (
        file in {"ServerDeliveryClient", "ScheduledTaskClient"} and c.receiver)]
    if file == "NativeGateway" and name == "fetchDirectory":
        # Bind the two precise reads at their callers. The legacy form used
        # dashboardJson directly instead of the scoped local read helper.
        reads = [c for c in group if c.name == "read" and not c.receiver]
        if reads:
            if calls or tuple(literal(values(c)[0]) if c.arguments else "" for c in reads) != routes[name]:
                service.unresolved(reads[0].src.path, reads[0].line, name, "changed directory reads")
                return
            calls = reads
    if file == "NativeGateway" and name == "read" and calls:
        if (len(calls) != 3 or any(not c.signature.endswith(".NativeGateway.fetchDirectory.read")
                                  or values(c) != ["request", "limit"] for c in calls)):
            service.unresolved(calls[0].src.path, calls[0].line, name, "changed directory transport")
            return
        for c, branch in zip(calls, ("unobserved", "shared automatic read", "fresh manual read")):
            service.call(c, "hermes.http", "dispatch", "{fetchDirectory.read path}", kind="transport",
                         transport="http(s)", requirement="conditional", downstream=HERMES, effect="dispatch",
                         policy="read", via="fetchDirectory.read → dashboardJson", condition=branch)
        return
    if file == "ServerDeliveryClient" and name == "json":
        return
    if not calls:
        return
    cases = routes.get(name)
    cases = cases if isinstance(cases, tuple) else (cases,)
    if len(calls) != len(cases) or None in cases:
        service.unresolved(calls[0].src.path, calls[0].line, name, "new HTTP field dispatch")
        return
    for c, case in zip(calls, cases):
        for route in case if isinstance(case, list) else [case]:
            method, path = route.split(" ") if " " in route else ("GET", route)
            if (file, name) == ("AnalyticsAndPreviewClient", "fetchExternalPreview"):
                branch = "GitHubPr" if path == "/api/git/github-pr" else "LinearIssue"
                rest(service, c, method, path, via=c.name, policy="private",
                     condition="explicit preview of ExternalPreviewRef." + branch)
            else:
                rest(service, c, method, path, via="ServerDeliveryClient.json" if file == "ReportExports" else c.name)


def builder_routes(service, file, name, group):
    calls = [c for c in group if c.name in BUILDERS[file].split()]
    if not calls:
        return
    if ((file == "WorkspaceFileClient" and name == "executeJson") or
            (file == "LiveVoiceClient" and name == "requestAudioLease") or
            (file == "GitClient" and name == "postJsonObject") or
            (file == "KanbanClient" and name == "executeWrite") or
            (file == "LocalModelsClient" and name in ("getJson", "getJsonOrNullIfUnsupported", "postJson"))):
        return
    paths, parts = [], []
    for item in group:
        if item.name not in {"buildUrl", "buildUrlBuilder", "resolve", "profileUrl", "connectionPath",
                             "url", "endpoint", "postJsonObject", "withProfile", "withOptionalProfile",
                             "addPathSegments", "addPathSegment", "requestAudioLease", "postJson", "getJson",
                             "getJsonOrNullIfUnsupported"} or not item.arguments:
            continue
        args = values(item)
        text = literal(args[0])
        if item.name == "addPathSegment":
            parts.append(args[0])
        elif item.name == "profileUrl":
            paths.append("/api/profiles" + suffix(args))
        elif item.name == "connectionPath":
            paths.append("/api/gateway-connections" + suffix(args))
        elif text.lstrip("/").startswith("api/"):
            paths.append("/" + text.lstrip("/"))
    if file == "GatewayConnectionClient" and name in {"listConnections", "saveConnection"}:
        paths = ["/api/gateway-connections"]
    elif file == "KanbanClient":
        paths = ["/api/plugins/kanban"]
    elif file == "SessionBatchActions":
        paths = ["/api/sessions"]
    elif file == "WorkspaceFileClient" and name in {"downloadFile", "streamDownload"}:
        # The baseline uses endpoint(route). The integrated client has an explicit
        # endpoint for each namespace and one shared streaming transport.
        downloads = ["/api/fs/download", "/api/files/download"]
        if len(calls) != 1 or name == "streamDownload" and sorted(paths) != sorted(downloads):
            service.unresolved(calls[0].src.path, calls[0].line, name, "unexpected file download routes")
            return
        for path in downloads:
            rest(service, calls[0], "GET", path, via=calls[0].name)
        return
    if len(calls) != len(paths):
        service.unresolved(calls[0].src.path, calls[0].line, name, "cannot bind HTTP builder")
        return
    for i, (c, path) in enumerate(zip(calls, paths)):
        method = verb(c, group)
        if c.name == "executeBinary":
            # The nullable body selects GET or POST on the shared OkHttp request.
            if name == "readAgentFile" and path == "/api/fs/download" and values(c) == ["url", "null"]:
                method = "GET"
            elif (name == "downloadProfileArchive" and path == "/api/profiles/{name}/export/download"
                  and values(c)[1:] == ["body"]):
                method = "POST"
            else:
                service.unresolved(c.src.path, c.line, name, "changed archive download request")
                continue
        if c.name in {"postJsonObject", "postJson", "executeBinaryPost", "requestAudioLease"}:
            method = "POST"
        if file == "VaultAndConfigClient" and name == "revealEnvVar":
            method = "GET" if i else "POST"
        rest(service, c, method, path + suffix(parts), via=c.name)


SPECIAL = {
    "ClientRelease", "VsCodeThemeImporter", "RichMediaEmbeds", "ProviderModels", "TranscriptStream",
    "ModelRelay", "PublicLinks", "OnboardingModels", "AgentProgressNotification", "PushRelayProtocol",
}

# Classify every OkHttp sink, including helpers with private delegate wrappers.
WRAPPERS = {
    "AgentDistributionClient": "executeJson executeBinaryPost executeBinary",
    "AnalyticsAndPreviewClient": "executeStrictGetObject", "Api": "dashboardObject",
    "AutoArchivePolicy": "executeJson", "BotCreation": "awaitReceipt",
    "CapabilityManagementClient": "executeJson", "GatewayConnectionClient": "executeStrictJson",
    "GitClient": "executeRawRequest", "HermesLoginProtocol": "post", "KanbanClient": "executeStrictJson",
    "LiveVoiceClient": "executeJson", "LocalModelsClient": "executeJson", "MemoryEditorClient": "executeJson",
    "MessagingChannelsClient": "executeJson", "MobileCapabilitiesClient": "getJson",
    "MobileConnectorClient": "send", "MobileConnectorProtocolV2": "send", "ModelAdvancedClient": "executeJsonObject",
    "MultiServerAndCloudClient": "executeStrictJson", "NativeGateway": "dashboardJson",
    "PhoneMcp": "request", "ProviderManagementClient": "executeJsonObject",
    "ScheduledTaskClient": "newCall request requestStrict", "ServerDeliveryClient": "request",
    "SessionBatchActions": "executeWrite", "SessionControlClient": "executeStrictHttpJson executeStrictDelete",
    "SystemOpsClient": "executeString", "VaultAndConfigClient": "executeJson", "VoiceAudioClient": "executePostJson",
    "WorkspaceFileClient": "executeJson executeBytes execute",
}

WS_ROUTES = {
    ("NativeGateway", "dial"): ("rpc", ["/api/ws"]),
    ("BotScreenClient", "openStream"): ("display", ["/api/display/ws", "{same-origin observe.path}"]),
    ("NativeVoiceSocket", "dial"): ("audio", ["/api/audio/transcribe-stream", "/api/audio/speak-stream"]),
    ("LiveVoiceClient", "driveTranscribeOnDirectOriginSocket"): ("audio", ["/api/audio/transcribe-stream"]),
    ("LiveVoiceClient", "driveSpeakOnDirectOriginSocket"): ("audio", ["/api/audio/speak-stream"]),
    ("LiveVoiceMediaSession", "driveTranscribeOnDirectOriginSocket"): ("audio", ["/api/audio/transcribe-stream"]),
    ("LiveVoiceMediaSession", "driveSpeakOnDirectOriginSocket"): ("audio", ["/api/audio/speak-stream"]),
}
WS_ROUTES["TerminalClient", "connectTab"] = ("terminal", ["/api/host-terminal", "/api/pty", "/api/console"])
WS_ROUTES["TerminalClient", "closeTab"] = ("terminal", ["/api/host-terminal"])


def websocket(service, file, name, c):
    if (file, name, c.name) == ("ObservedSocket", "openObservedSocket", "newWebSocket"):
        args = values(c)
        if args not in (["request", "listener"], ["request", "callbacks"]):
            service.unresolved(c.src.path, c.line, c.name, "changed shared socket transport")
            return
        service.call(c, "socket.upgrade", "dispatch", "{openObservedSocket request}", kind="transport",
                     transport="ws(s)", requirement="conditional", effect="dispatch", policy="stream",
                     via="openObservedSocket", condition="observed" if args[1] == "callbacks" else "unobserved")
        return
    via = "openObservedSocket" if c.name == "openObservedSocket" else ""
    if (file, name) in WS_ROUTES:
        area, routes = WS_ROUTES[file, name]
        for route in routes:
            service.call(c, "hermes.ws." + area, name, route, transport="ws(s)", requirement="conditional",
                         effect="connect" if name != "closeTab" else "terminate", policy="stream", downstream=HERMES,
                         via=via)
    elif (file, name) in {("LiveVoiceClient", "runDirectLiveWebSocket"), ("LiveVoiceMediaSession", "runDirectLiveWebSocket")}:
        for provider in ("gemini", "elevenlabs", "xai", "gpt"):
            service.call(c, "voice.direct." + provider, "connect", "{grant.transportUrl}", transport="ws(s)",
                         effect="audio", policy="stream", condition=provider + " lease", via=via)
    else:
        service.unresolved(c.src.path, c.line, c.name, "new WebSocket dispatch")


def external_http(service, file, name, c):
    def add(sid, op, endpoint, policy="read", effect="read", **kw):
        service.call(c, sid, op, endpoint, policy=policy, effect=effect, **kw)

    github = "https://github.com/505406227/hermes-android/releases/"
    if file == "ClientRelease":
        if c.name == "asset":
            arg = values(c)[1]
            path = "SHA256SUMS.txt" if "SHA256SUMS" in arg else "Hermes-Android-{version}-{code}-{abi}.apk"
            op = "HEAD" if "head" in c.code else "GET"
            add("github.release.asset", op, github + "download/{tag}/" + path,
                "artifact", "download", via="asset")
        elif c.name == "newCall":
            if name == "pointer":
                add("github.release.pointer", "HEAD", github + "latest", "market")
            elif name == "latest":
                for path in ("latest", "tags/{tag}"):
                    add("github.release.api", "GET", "https://api.github.com/repos/505406227/hermes-android/releases/" + path,
                        "market")
            elif name == "asset":
                for host in ("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com",
                             "github-releases.githubusercontent.com"):
                    for op in ("GET", "HEAD"):
                        add("github.release.asset", op, "https://" + host + "/{validated-release-asset}",
                            "artifact", "download", kind="transport", condition="validated destination or redirect")
            else:
                return False
        return True
    if file == "PushRelayProtocol" and c.name == "call" and values(c):
        op = literal(values(c)[0])
        if op:
            add("relay.control", "POST", "/v1/" + op, "relay" if op == "firebase" else "mutation",
                "read" if op == "firebase" else "change", downstream=RELAY, via="configured relay")
        return True
    if c.name != "newCall":
        return False
    if file == "PushRelayProtocol":
        add("relay.control", "POST", "/v1/{operation}", "private", "dispatch", kind="transport", downstream=RELAY)
    elif file == "AgentProgressNotification":
        add("relay.activity", "GET", "/v1/activity", "relay", downstream=RELAY)
    elif file == "VsCodeThemeImporter" and name == "searchThemes":
        add("visualstudio.gallery", "POST", "https://marketplace.visualstudio.com/_apis/public/gallery/extensionquery",
            "market", "query")
    elif file == "VsCodeThemeImporter" and name == "downloadAndImport":
        add("visualstudio.vsix", "GET", "{catalog VSIX asset URI}", "artifact", "download")
    elif file == "TranscriptStream" and name == "open" and values(c) == ["request"]:
        add("media.remote", "GET", "{validated public HTTPS transcript media URL}", "media", "stream",
            requirement="conditional", via="playback → TranscriptStream.open",
            condition="explicit playback, current grant and consent, HTTP Range, redirects disabled")
    elif file == "RichMediaEmbeds":
        for sid, path in (("youtube", "www.youtube.com/oembed"), ("vimeo", "vimeo.com/api/oembed.json"),
                          ("twitter", "publish.twitter.com/oembed"), ("spotify", "open.spotify.com/oembed")):
            add("media.oembed." + sid, "GET", "https://" + path, "media", requirement="enhancement")
        for sid, domain in (("google", "maps.google.com"), ("google", "google.com"), ("google", "www.google.com"),
                            ("apple", "maps.apple.com"), ("osm", "openstreetmap.org"), ("osm", "www.openstreetmap.org")):
            add("media.maps." + sid, "GET", "https://" + domain + "/{validated-map-link}", "media",
                requirement="enhancement", condition="per-account consent before cache or fetch")
        add("media.opengraph", "GET", "{validated canonical URL}", "media", requirement="enhancement",
            kind="declaration", evidence="adapter-only-default-extractor-limits-to-known-providers")
    elif file == "OnboardingModels":
        add("hermes.onboarding.adapter", "POST", "{injected endpoint}", "private", "dispatch",
            evidence="adapter-no-production-caller", requirement="unknown", transport="http(s)")
    elif file == "PublicLinks":
        add("feed.public", "GET", "{validated feed URL and redirects}", "media", via="ModelRelay.serve")
    elif file in {"ModelRelay", "ProviderModels"}:
        if file == "ModelRelay":
            add("model.chat", "POST", "{provider.url}/chat/completions", "mutation", "generate",
                via="loopback POST /v1/chat/completions", transport="http(s)")
        for path, condition in [
                ("https://api.anthropic.com/v1/models?limit=1000", "Anthropic v1"),
                ("{provider.url}/v1/models", "Anthropic protocol, base without /v1"),
                ("{provider.url}/models", "Anthropic protocol /v1 or OpenAI-compatible base")]:
            add("model.discovery", "GET", path, "market", via="ProviderModels.request", condition=condition,
                transport="http(s)")
    else:
        return False
    return True


def scan_http(service, graph):
    file = Path(graph.src.path).stem
    groups = defaultdict(list)
    for c in graph.calls:
        if c.kind == "C" and c.owner:
            groups[c.owner].append(c)
    for symbol, group in groups.items():
        name = symbol.name
        if file in FIELD_ROUTES:
            field_routes(service, file, name, group)
        if file in BUILDERS:
            builder_routes(service, file, name, group)
        for c in group:
            if file == "ProviderModels" and name in {
                    "ollamaTagsRequest", "ollamaShowRequest", "lmStudioModelsRequest", "lmStudioLoadRequest",
            } and c.name == "Builder" and c.receiver == "Request":
                op, path = {"ollamaTagsRequest": ("GET", "/api/tags"), "ollamaShowRequest": ("POST", "/api/show"),
                            "lmStudioModelsRequest": ("GET", "/api/v1/models"),
                            "lmStudioLoadRequest": ("POST", "/api/v1/models/load")}[name]
                service.call(c, "model.discovery", op, "{provider.root}" + path, kind="declaration",
                             requirement="unknown", transport="http(s)", effect="construct", policy="private",
                             evidence="builder-no-production-caller")
            if c.name in {"ollamaTagsRequest", "ollamaShowRequest", "lmStudioModelsRequest", "lmStudioLoadRequest"}:
                service.unresolved(c.src.path, c.line, c.name, "native model helper gained a caller")
            if c.name in {"newWebSocket", "openObservedSocket"}:
                websocket(service, file, name, c)
            elif file == "OfficialHermesPlay" and name == "head" and c.name == "newCall":
                package = "ai.nousresearch.hermes.mobile"
                url = "https://play.google.com/store/apps/details?id="
                if (f'PACKAGE_ID = "{package}"' not in c.src.text or
                        f'URL = "{url}$PACKAGE_ID"' not in c.src.text or ".head()" not in c.src.text):
                    service.unresolved(c.src.path, c.line, name, "Play target or verb changed")
                    continue
                service.call(c, "link.play.google.com", "HEAD", url + package,
                             requirement="enhancement", effect="check", policy="read",
                             condition="visible, validated route or manual retry, scoped freshness check",
                             evidence="official-web-response-only", via="ServiceChecks.officialPlay")
            elif file in SPECIAL and c.name in {"newCall", "asset", "call"} and external_http(service, file, name, c):
                continue
            elif c.name == "newCall":
                if (file, name) in DIRECT:
                    route = DIRECT[file, name]
                    method, path = route.split(" ") if " " in route else ("GET", route)
                    rest(service, c, method, path)
                elif file == "HermesLoginProtocol" and name == "signInWithPassword":
                    if values(c)[0] == "authorizeReq":
                        rest(service, c, "GET", "/auth/native/authorize")
                    else:
                        rest(service, c, "POST", "/auth/password-login")
                elif name in WRAPPERS.get(file, "").split():
                    service.call(c, "hermes.http", "dispatch", "{bound route}", kind="transport",
                                 transport="http(s)", requirement="conditional", downstream=HERMES,
                                 effect="dispatch", policy="unknown")
                else:
                    service.unresolved(c.src.path, c.line, c.signature, "new HTTP transport")
            elif file == "HermesLoginProtocol" and c.name == "post" and literal(values(c)[0]):
                rest(service, c, "POST", literal(values(c)[0]))
            elif file == "HermesLoginProtocol" and c.display == "browser.open":
                rest(service, c, "GET", "/auth/native/authorize", executor=OS, transport="browser")
            elif file in {"CapabilityManagementClient", "MemoryEditorClient"} and c.name == "executeJson":
                method, url = map(literal, values(c)[:2])
                rest(service, c, method, url, via=c.name)
            elif file == "MobileCapabilitiesClient" and c.name == "getJson":
                rest(service, c, "GET", literal(values(c)[0]), via=c.name)
            elif file == "PhoneMcp" and c.name == "request" and not c.receiver:
                method, tail = map(literal, values(c)[:2])
                rest(service, c, method, "/api/mcp/servers" + tail, via=c.name)
            elif file in {"MobileConnectorClient", "MobileConnectorProtocolV2"} and c.name == "send":
                args = values(c)
                if file == "MobileConnectorProtocolV2":
                    params = {k: c.src.span(a, b).strip() for k, a, b in c.params()}
                    method = literal(params.get("method", ""))
                    raw_path = params.get("path", "")
                    if raw_path == "path" and c.signature.endswith(".MobileConnectorProtocolV2.submitResult.deliver"):
                        # The nested sender captures the frozen result's path. Do
                        # not bind a mutable, unrelated or computed expression.
                        prop = graph.variable(raw_path, c.start)
                        if prop and prop[7] and re.match(r"val\s+path\s*=", c.src.span(prop[1], prop[2])):
                            raw_path = c.src.span(prop[5], prop[6])
                    path = literal(raw_path)
                    if not method or not path:
                        service.unresolved(c.src.path, c.line, c.signature, "unbound connector request")
                        continue
                else:
                    path = literal(args[0])
                    method = "PUT" if name == "register" else "POST" if len(args) > 1 else "GET"
                rest(service, c, method, "/api/plugins/hermes-mobile-app-connector/" + path, via=c.name)
