"""Non-executing Python transport and registration inventory for the pinned runtime.

Direct symbol edges are deliberately narrower than a Python call graph:
attributes on opaque clients are recorded at the call site rather than bound
to every same-named method in the repository.
"""

from __future__ import annotations

import ast
from collections import defaultdict
import re
import warnings

from service_index import PHONE, RUNTIME, RELAY, BUILD, HERMES

WEB = {"get", "put", "post", "patch", "delete", "head", "options", "websocket"}
RPC_DECORATORS = {"method", "_room_method", "_pet_method", "_session_method", "_rpc", "_projects_method",
                  "_scoped_rpc", "_profile_handler", "_projects_handler", "_mcp_rpc"}
MODULES = set("""
httpx requests httpx2 httpcore urllib urllib3 aiohttp aiohttp_socks websockets websocket
socket smtplib imaplib poplib telnetlib ftplib http grpc webbrowser
""".split())
PROVIDERS = set("""
openai anthropic google googleapiclient google_auth_oauthlib huggingface_hub boto3 botocore azure
telegram discord mcp slack_sdk simplematrixbotlib stripe websockets aio_pika twilio a2a
websocket playwright selenium composio ollama httpx_sse sseclient telethon
""".split())
TRANSPORT_CALLS = set("""
urlopen urlretrieve getaddrinfo gethostbyname gethostbyname_ex gethostbyaddr create_connection
ws_connect websocket_connect create_datagram_endpoint open_connection create_server start_server
sendto sendall gethostbyname_ex getfqdn
""".split())
CLIENT_BUILDERS = set("""
Client AsyncClient ClientSession Session HTTPConnection HTTPSConnection HTTPConnectionPool HTTPSConnectionPool
SMTP SMTP_SSL IMAP4 IMAP4_SSL HTTPAdapter PoolManager WebSocketApp WebSocket ClientWebSocketResponse
AsyncOpenAI OpenAI Anthropic AsyncAnthropic AsyncAzureOpenAI AzureOpenAI HfApi
""".split())
EXT_CALLS = set("""
hf_hub_download snapshot_download model_info list_models list_repo_files hf_hub_url
get_hf_file_metadata download_url login_oauth download_file download_to_drive from_pretrained
send_message send_document send_photo send_media_group send_video send_audio send_chat_action send_voice
send_file edit_message_text delete_message sendmail create_dm set_webhook delete_webhook get_updates
start_polling run_polling send_json send_bytes send_str send_text receive_json receive_bytes
get_file get_me chat_postMessage conversations_history conversations_list files_upload_v2
""".split())
DELEGATES = set("""
spawn_profile_action spawn_profile_command run_profile_action spawn_action _spawn_action
run_profile_cli run_profile_command_async run_hermes_cli run_cli run_subprocess
register_provider register_tool register_platform register_backend
""".split())
SHELL = set("run Popen check_call check_output call getoutput getstatusoutput create_subprocess_exec create_subprocess_shell".split())
WEB_CLIENT = re.compile(
    r"^(?:_?(?:requests?|httpx2?|aiohttp|urllib3)|(?:[\w.]+\.)?_?(?:http|http_client|https|client|session|transport|"
    r"api_client|api_session|http_session|httpclient|connection|conn|opener|httpx_client|request_client|rest|httpx|httpx2))$",
    re.I,
)
HOST_RE = re.compile(r"(?i)^(?:https?|wss?|sftp|ftp|ssh|git(?:\+https)?|smtp|grpc)://")
RPC_ID = re.compile(r"\w+(?:\.[A-Za-z0-9_]+)+")
SECRET_FIELDS = re.compile(r"(?i)(?:key|authorization|password|secret|token|signature|bearer)(?:=|/)")
URL_TOKEN = re.compile(r"""[^\s<>'"\\]+""")


def dotted(node):
    if isinstance(node, ast.Name):
        return node.id
    if isinstance(node, ast.Attribute):
        root = dotted(node.value)
        return f"{root}.{node.attr}" if root else ""
    if isinstance(node, ast.Call):
        return dotted(node.func) + "()"
    return ""


def safe_target(value):
    """Keep a static route or template; never persist query values or userinfo."""
    target = value.split("?", 1)[0].split("#", 1)[0].strip()
    if not target or len(target) > 350 or "\n" in target:
        return "{runtime destination}"
    if "://" in target:
        scheme, hostpath = target.split("://", 1)
        authority, _, path = hostpath.partition("/")
        if "@" in authority:
            authority = authority.rsplit("@", 1)[-1]
        if not authority:
            return "{configured origin}"
        target = scheme + "://" + authority + ("/" + path if path else "")
    if SECRET_FIELDS.search(target) or re.search(r"\b[A-Za-z0-9_-]{60,}\b", target):
        return "{runtime destination}"
    return target


def module_name(path):
    return path.removesuffix(".py").removesuffix("/__init__").replace("/", ".")


def kw(node, key, default=None):
    return next((item.value for item in node.keywords if item.arg == key), default)


def arg(node, index=0):
    return node.args[index] if len(node.args) > index else None


def literal(node, constants=None, depth=0):
    if depth > 6:
        return ""
    if isinstance(node, ast.Constant) and isinstance(node.value, str):
        return node.value
    if isinstance(node, (ast.Name, ast.Attribute)) and constants:
        return constants.get(dotted(node), "")
    if isinstance(node, ast.JoinedStr):
        return "".join(literal(s, constants, depth+1) if isinstance(s, ast.Constant) else
                       "{" + (dotted(s.value).split(".")[-1] or "value") + "}" for s in node.values)
    if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Add):
        a, b = literal(node.left, constants, depth+1), literal(node.right, constants, depth+1)
        if a or b:
            return (a or "{prefix}") + (b or "{suffix}")
    if isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute) and node.func.attr in {
        "format", "rstrip", "strip", "lstrip",
    }:
        return literal(node.func.value, constants, depth+1)
    return ""


def endpoint(node, constants):
    value = literal(node, constants)
    if value and (HOST_RE.match(value) or value.startswith(("/", "{"))):
        return safe_target(value)
    return "{" + (dotted(node) or "runtime destination") + "}"


def route_key(verb, path):
    route = re.sub(r"\{[^/}]+}", "{}", path.split("?", 1)[0].rstrip("/"))
    return f"{verb} {route}"


class Graph:
    def __init__(self, service):
        self.service = service
        self.definitions = set()
        self.aliases = defaultdict(set)
        self.calls = defaultdict(set)
        self.handlers = defaultdict(list)
        from service_registry import Registry
        self.registry = Registry()

    def scan(self, path, source, scope, output_path=None):
        file = output_path or path
        self.service.source(file, source, scope)
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", SyntaxWarning)
            tree = ast.parse(source, path)
        visitor = Visitor(self, file, path, scope)
        visitor.visit(tree)
        self.registry.read(visitor, tree)
        total = sum(isinstance(item, ast.Call) for item in ast.walk(tree))
        if visitor.calls != total:
            self.service.unresolved(file, 1, "ast.Call", f"visited {visitor.calls} / {total}")
        self.service.files[file].update(calls=visitor.calls, total_calls=total, definitions=visitor.functions)

    def finish(self):
        self.registry.finish()
        # Keep only paths that can reach an inventoried sink. Do not infer
        # that an optional upstream method is available on the connected host.
        incoming = defaultdict(set)
        for site, targets in self.calls.items():
            for target in targets:
                if target in self.definitions and site != target:
                    incoming[target].add(site)
                elif len(self.aliases.get(target, ())) == 1:
                    alias, = self.aliases[target]
                    if alias in self.definitions and site != alias:
                        incoming[alias].add(site)
        pending = {row["owner"] for row in self.service.rows.values() if row["kind"] in {
            "python-call", "python-sdk", "shell", "dispatch", "resource", "declaration",
        }}
        seen = set()
        while pending:
            target = pending.pop()
            if target in seen:
                continue
            seen.add(target)
            for site in incoming.get(target, ()):
                self.service.edges.add((site, target, "symbol"))
                if site not in seen:
                    pending.add(site)
        for row in self.service.rows.values():
            if row["kind"] not in {"operation", "binding"}:
                continue
            sid, op, path = row["service_id"], row["operation"], row["endpoint"]
            if sid.startswith("hermes.rpc."):
                key = "RPC " + op
            elif sid.startswith("hermes.rest."):
                key = route_key(op, path)
            elif sid.startswith("hermes.ws.") and path.startswith("/"):
                key = route_key("WS", path)
            elif sid in {"relay.control", "relay.activity"}:
                key = route_key(op, path)
            else:
                continue
            handlers = self.handlers.get(key, [])
            row["server_binding"] = "pinned-route" if handlers else "external-or-unresolved"
            for hid in handlers:
                self.service.edges.add((row["id"], hid, "protocol-match"))
                target_row = self.service.rows[hid]
                if behavior := target_row.get("behavior"):
                    row.setdefault("binding_limits", {})[hid] = behavior
                if codes := target_row.get("unsupported_or_expired"):
                    row.setdefault("conditional_errors", {})[hid] = codes


class Visitor(ast.NodeVisitor):
    def __init__(self, graph, file, path, scope):
        self.graph = graph
        self.file, self.path, self.scope = file, path, scope
        self.module = module_name(path)
        self.prefix = self.module if path.endswith("/__init__.py") else self.module.rpartition(".")[0]
        self.owner = self.module
        self.cls = ""
        self.imports = {}
        self.constants = {}
        self.instances = {}
        self.calls = self.functions = 0
        self.package = scope == "pinned-runtime"
        self.executor = (RELAY if scope == "relay" else BUILD if scope == "build" else
                         HERMES if scope == "connector" else RUNTIME)
        self.graph.definitions.add(self.owner)

    def add(self, node, service, op, target, *, kind="python-call", action="dispatch",
            policy="runtime", transport="https", requirement="conditional", evidence="python-ast",
            called="", **opts):
        if self.scope == "build":
            policy = "build"
        if self.package:
            opts.setdefault("condition", "pinned code, subject to host version, installation, configuration and grants")
        rid = self.graph.service.add(
            self.file, node.lineno, self.owner, called or op, service, op, target,
            kind=kind, effect=action, policy=policy, transport=transport, requirement=requirement,
            evidence=evidence, executor=self.executor, scope=self.scope, column=node.col_offset, **opts)
        self.graph.service.edges.add((self.owner, rid, "source"))
        return rid

    def name(self, node):
        name = dotted(node)
        prefix, sep, rest = name.partition(".")
        if prefix == "self" and self.cls:
            return self.cls + sep + rest
        return self.imports.get(prefix, prefix) + sep + rest

    def visit_Import(self, node):
        for item in node.names:
            self.imports[item.asname or item.name.partition(".")[0]] = (
                item.name if item.asname else item.name.partition(".")[0])
            self.sdk(node, item.name)

    def visit_ImportFrom(self, node):
        origin = node.module or ""
        if node.level:
            pieces = self.prefix.split(".")
            origin = ".".join([*pieces[:max(0, len(pieces) - node.level + 1)], origin]).rstrip(".")
        for item in node.names:
            local = item.asname or item.name
            self.imports[local] = origin + "." + item.name
            if self.owner == self.module and item.name != "*":
                self.graph.aliases[self.module + "." + local].add(self.imports[local])
        if not node.level:
            self.sdk(node, origin)

    def sdk(self, node, module):
        root = module.partition(".")[0]
        if module in {"urllib.parse", "urllib.error", "http.cookies", "http.server", "http.cookiejar"}:
            return
        if root in MODULES | PROVIDERS:
            self.add(node, "python.import." + root, "import", module, kind="import", transport="none",
                     policy="local", requirement="none", action="import", evidence="import-only")

    def assign(self, target, value):
        key = dotted(target)
        if not key:
            return
        text = literal(value, self.constants)
        if text and (key.isupper() or re.search(r"(?i)(url|host|base|endpoint|server|route|origin|path|domain)$", key)):
            self.constants[key] = text
        elif key in self.constants:
            del self.constants[key]
        if isinstance(value, ast.Call):
            self.instances[key] = self.name(value.func)

    def visit_Assign(self, node):
        for target in node.targets:
            self.assign(target, node.value)
            if isinstance(target, ast.Subscript) and dotted(target.value) == "handlers":
                self.rpc_field(target, literal(target.slice), node.value)
        self.generic_visit(node)

    def visit_AnnAssign(self, node):
        if node.value:
            self.assign(node.target, node.value)
        self.generic_visit(node)

    def visit_With(self, node):
        for item in node.items:
            if item.optional_vars:
                self.assign(item.optional_vars, item.context_expr)
        self.generic_visit(node)

    visit_AsyncWith = visit_With

    def visit_ClassDef(self, node):
        old = self.cls, self.owner, self.constants, self.imports, self.instances
        self.owner += "." + node.name
        self.cls = self.owner
        self.constants, self.imports, self.instances = self.constants.copy(), self.imports.copy(), self.instances.copy()
        self.graph.definitions.add(self.owner)
        self.generic_visit(node)
        self.cls, self.owner, self.constants, self.imports, self.instances = old

    def visit_FunctionDef(self, node):
        self.functions += 1
        old = self.owner, self.constants, self.imports, self.instances
        self.owner += "." + node.name
        # RPC handlers repeatedly use "def _". Never merge their symbols.
        if node.name == "_" or self.owner in self.graph.definitions:
            self.owner += "@" + str(node.lineno)
        self.graph.definitions.add(self.owner)
        self.constants, self.imports, self.instances = self.constants.copy(), self.imports.copy(), self.instances.copy()
        for item in node.decorator_list:
            if isinstance(item, ast.Call) and self.route(item, node):
                self.calls += 1
                for child in ast.iter_child_nodes(item):
                    self.visit(child)
            else:
                self.visit(item)
        self.visit(node.args)
        for parameter in getattr(node, "type_params", ()):
            self.visit(parameter)
        if node.returns:
            self.visit(node.returns)
        for statement in node.body:
            self.visit(statement)
        self.owner, self.constants, self.imports, self.instances = old

    visit_AsyncFunctionDef = visit_FunctionDef

    def route(self, node, function):
        route = literal(arg(node), self.constants)
        label = dotted(node.func)
        name = label.split(".")[-1]
        if name in WEB and route.startswith("/"):
            if self.path.startswith("plugins/") and "/dashboard/" in self.path and not route.startswith("/api/"):
                route = "/api/plugins/" + self.path.split("/")[1] + route
            verb = "WS" if name == "websocket" else name.upper()
        elif name in RPC_DECORATORS and self.path.startswith("tui_gateway/") and route:
            verb = "RPC"
            if name == "_mcp_rpc":
                route = "mcp." + route
        else:
            return
        rid = self.handler(node, verb, route, label)
        row = self.graph.service.rows[rid]
        body = [item for item in function.body
                if not (isinstance(item, ast.Expr) and isinstance(item.value, ast.Constant))]
        codes = sorted({k.value.value for k in ast.walk(function) if isinstance(k, ast.keyword)
                        and k.arg == "status_code" and isinstance(k.value, ast.Constant)
                        and k.value.value in (410, 501)})
        if codes:
            row["unsupported_or_expired"] = codes
        if len(body) == 1 and isinstance(body[0], ast.Raise) and codes:
            row["behavior"] = "unconditional-error"
        if len(body) == 1 and isinstance(body[0], ast.Return) and isinstance(body[0].value, ast.Dict):
            if all(isinstance(v, ast.List) and not v.elts for v in body[0].value.values):
                row["behavior"] = "constant-empty-lists"
        return True

    def handler(self, node, verb, route, called, target=""):
        if not route:
            return
        key = ("RPC " + route) if verb == "RPC" else route_key(verb, route)
        rid = self.add(node, "upstream.handler", verb, route, kind="handler", transport="json-rpc/ws" if verb == "RPC" else
                       "ws(s)" if verb == "WS" else "http(s)", called=called, action="receive",
                       evidence="registered-handler", via=target)
        self.graph.handlers[key].append(rid)
        self.graph.service.edges.add((rid, target or self.owner, "handler"))
        return rid

    def rpc_field(self, node, key, fn):
        if not self.path.startswith("gateway/session_") or not RPC_ID.fullmatch(key):
            return
        target = ""
        if isinstance(fn, ast.Call) and dotted(fn.func) == "partial":
            target = self.name(arg(fn))
        elif isinstance(fn, ast.Attribute) and dotted(fn).startswith("self."):
            target = self.name(fn)
        elif self.path == "gateway/session_group_controls.py" and isinstance(fn, ast.Name):
            target = self.name(fn)
        if target:
            if "." not in target:
                target = self.module + "." + target
            self.handler(node, "RPC", key, "session handler", target)

    def visit_Dict(self, node):
        if self.path.startswith("gateway/session_"):
            for k, v in zip(node.keys, node.values):
                if k is not None:
                    self.rpc_field(k, literal(k), v)
        self.generic_visit(node)

    def visit_Tuple(self, node):
        if self.path == "gateway/platforms/api_server.py" and len(node.elts) >= 3:
            method, path, fn = node.elts[:3]
            if literal(method).lower() in WEB and literal(path).startswith("/") and isinstance(fn, ast.Attribute):
                self.handler(node, literal(method), literal(path), "api_server", self.name(fn))
        self.generic_visit(node)


    def visit_Constant(self, node):
        text = node.value
        if isinstance(text, str) and HOST_RE.match(text) and len(text) <= 500 and not re.search(r"\s", text):
            uri = safe_target(text)
            if uri not in {"{configured origin}", "{runtime destination}"}:
                self.add(node, "upstream.url" if self.package else "source.url", "constant", uri,
                         kind="literal", policy="local", action="constant", transport="none",
                         requirement="none", evidence="source-literal-only")

    def visit_JoinedStr(self, node):
        text = literal(node, self.constants)
        if HOST_RE.match(text) and not re.search(r"\s", text):
            self.add(node, "upstream.url" if self.package else "source.url", "template", safe_target(text),
                     kind="literal", policy="local", action="constant", transport="none", requirement="none",
                     evidence="source-template-only")
        for item in node.values:
            if isinstance(item, ast.FormattedValue):
                self.visit(item)

    def handle_registration(self, node, name, method):
        if method == "register_tool" or (name.endswith("registry.register") and kw(node, "toolset") is not None):
            tool = literal(kw(node, "name", arg(node)), self.constants) or "{dynamic tool}"
            handler = kw(node, "handler")
            tag = literal(kw(node, "toolset"), self.constants) or "{dynamic toolset}"
            rid = self.add(node, "upstream.tools", tool, tag, kind="registration", called=name, action="register",
                           transport="tool", evidence="registered-tool", via=dotted(handler))
            if handler:
                for fn in ast.walk(handler):
                    if isinstance(fn, ast.Call) or fn == handler:
                        target = self.name(fn.func if isinstance(fn, ast.Call) else fn)
                        if target:
                            target = target if "." in target else self.module + "." + target
                            self.graph.calls[rid].add(target)
            return True
        if method in {"register_platform", "register_provider", "register_backend"} or (
                method.startswith("register_") and method.endswith("_provider")):
            ident = literal(kw(node, "name", arg(node))) or dotted(arg(node)) or "{registration}"
            if self.path.startswith("plugins/") and ident in {"{registration}", "provider", "self"}:
                ident = self.path.split("/")[2]
            self.add(node, "upstream." + method.removeprefix("register_"), method, ident,
                     kind="registration", transport="plugin", called=name, action="register")
            return True
        if self.path.startswith("plugins/model-providers/") and (
                kw(node, "base_url") or kw(node, "fallback_models") or kw(node, "signup_url")):
            key = literal(kw(node, "name")) or self.path.split("/")[2]
            url = endpoint(kw(node, "base_url"), self.constants)
            self.add(node, "model.upstream", key, url, kind="preset", action="configuration", called=name,
                     api_mode=literal(kw(node, "api_mode")))
            for field in ("signup_url", "models_url", "auth_url", "token_url"):
                if kw(node, field):
                    self.add(node, "model.upstream", field, endpoint(kw(node, field), self.constants),
                             kind="preset", policy="oauth" if field != "models_url" else "market",
                             action="configuration", called=name, via=key)
            models = kw(node, "fallback_models")
            if isinstance(models, (ast.Tuple, ast.List)):
                for model in models.elts:
                    if ident := literal(model):
                        self.add(model, "model.default", ident, url, kind="model", called=name, action="configuration",
                                 via=key, evidence="provider-fallback-model")
            return True
        return False

    def visit_Call(self, node):
        self.calls += 1
        if isinstance(node.func, (ast.Name, ast.Attribute)):
            self.handle_call(node)
        self.generic_visit(node)

    def handle_call(self, node):
        name = self.name(node.func)
        if not name:
            return
        short = dotted(node.func)
        receiver, _, method = short.rpartition(".")
        top = name.partition(".")[0]
        head = name.rpartition(".")[0]
        instance = self.instances.get(receiver, "")
        if not receiver:
            self.graph.calls[self.owner].add(self.module + "." + short)
            if "." in name:
                self.graph.calls[self.owner].add(name)
        elif receiver == "self" or receiver.split(".")[0] in self.imports:
            self.graph.calls[self.owner].add(name)
        if instance and method:
            self.graph.calls[self.owner].add(instance + "." + method)
        if method in {"run_in_threadpool", "to_thread", "config_scoped_to_thread", "run_in_executor",
                      "partial", "Thread", "create_task"}:
            callback = kw(node, "target", arg(node, 1 if method == "run_in_executor" else 0))
            if isinstance(callback, (ast.Name, ast.Attribute)):
                dest = self.name(callback)
                if dest:
                    self.graph.calls[self.owner].add(dest if "." in dest else self.module + "." + dest)
        if self.path.startswith("tui_gateway/methods_") and method in {
            "_billing_route", "_billing_view", "_correction_method", "_register_project_mutator", "_passthrough", "_rpc",
        }:
            route = literal(arg(node))
            if method == "_register_project_mutator":
                route = "projects." + route
            if RPC_ID.fullmatch(route):
                factory = name if "." in name else self.module + "." + name
                rid = self.handler(node, "RPC", route, method, factory)
                self.graph.service.rows[rid]["evidence"] = "handler-factory"
            return
        if self.handle_registration(node, name, method):
            return
        if self.path.endswith("phone_documents/feeds.py") and short == "client.request":
            self.add(node, "runtime.feed", "POST", "/phone/feed", transport="loopback", policy="loopback",
                     called=short, downstream=PHONE, requirement="none", via="ModelRelay.serve")
            return
        if self.path.endswith("phone_documents/folder.py") and short == "route.request":
            op = literal(arg(node))
            self.add(node, "hermes.ws.reverse", op, op, transport="json-rpc/ws", policy="private", called=short,
                     downstream=PHONE, via="PhoneBridge", requirement="none", action="device")
            return
        if self.scope == "relay" and short == "self.http.post":
            self.add(node, "google.fcm.server", "POST", "https://fcm.googleapis.com/v1/projects/{project}/messages:send",
                     called=short, downstream="google", requirement="required", action="push", policy="relay")
            return
        if self.path.endswith("phone_accounts.py") and method in {
            "_start_device_code_flow", "curated_models_for_provider", "static_catalog", "clear_provider_auth",
        }:
            remote = method in {"_start_device_code_flow", "curated_models_for_provider"}
            self.add(node, "runtime.account", method, name, called=short, kind="dispatch",
                     policy="oauth" if method == "_start_device_code_flow" else "market" if remote else "private",
                     action="catalog" if method == "curated_models_for_provider" else "authorize" if remote else "library",
                     requirement="conditional" if remote else "none", transport="provider" if remote else "python")
            return
        first = kw(node, "url", kw(node, "uri", arg(node)))
        value = literal(first, self.constants)
        root = instance.partition(".")[0] or top
        host = HOST_RE.match(value)
        known = top in MODULES | PROVIDERS or root in MODULES | PROVIDERS
        if method in {"get", "put", "patch", "delete"} and not host:
            known = (top in {"requests", "httpx", "httpx2", "aiohttp", "urllib3"} or
                     root in {"requests", "httpx", "httpx2", "aiohttp", "urllib3"}) and "()" not in short
        if method == "get":
            # JWT claim keys can themselves be URLs. These receivers are mappings.
            if (receiver in {"claims", "google", "params", "query", "form", "proxies", "request", "webbrowser"}
                    or receiver.endswith((".json()", "get_caller_identity()", "loads()"))):
                return
            if not known and receiver in {"session", "connection"} and not host and (
                    dotted(first) in {"key", "k", "pin", "flag", "SESSION_KEY", "stream_segments.SESSION_KEY",
                                      "_GOAL_COMPRESSION_RECOVERY_ATTEMPTS"}):
                return
        if method in {"request", "post"} and not known and not host:
            if not receiver or receiver in {"sync_diagnostics", "watch", "deferred", "hooks", "builder"}:
                return
            if self.path.startswith(("agent/transports/codex_app_server", "hermes_cli/codex_runtime_plugin_migration",
                                     "hermes_cli/plugin_host_wire", "hermes_cli/plugin_host_child")):
                service = "codex" if "codex" in self.path else "plugin"
                self.add(node, f"upstream.{service}.ipc", value or "{method}", "child process", called=short,
                         kind="ipc", transport="stdio", policy="private", action="delegate", requirement="none",
                         downstream="separate process may use a provider")
                return
            if self.scope == "connector" and short == "value.request":
                self.add(node, "connector.device", "request", "{phone operation}", called=short,
                         kind="dispatch", transport="json-rpc/ws", policy="private", downstream=PHONE,
                         action="device", requirement="conditional")
                return
        if name == "socket.socket" and dotted(first) == "socket.AF_UNIX":
            self.add(node, "python.ipc", "socket", "AF_UNIX", called=short, kind="ipc",
                     transport="unix", policy="local", action="construct", requirement="none")
            return
        if (method in CLIENT_BUILDERS and known or name.endswith(("requests.Session", "httpx.Client", "aiohttp.ClientSession"))):
            url = kw(node, "base_url", kw(node, "endpoint_url", first))
            self.add(node, "python.client." + root, method, endpoint(url, self.constants),
                     called=short, kind="declaration", action="construct", transport="sdk",
                     evidence="client-construction-only")
            return
        is_path = value.startswith(("/api/", "/v1/", "/v2/", "/oauth/", "/auth/"))
        is_client = known or bool(WEB_CLIENT.fullmatch(receiver))
        if method in WEB | {"request", "stream", "send", "open", "fetch"}:
            if method in {"get", "put", "patch", "delete"} and not (host or is_path or known or (
                    is_client and first and not isinstance(first, ast.Constant))):
                return
            if method == "request" and RPC_ID.fullmatch(value):
                self.add(node, "upstream.peer", value, value, called=short, transport="rpc", policy="private")
                return
            if method == "open" and not (host or top == "webbrowser" or receiver == "opener"):
                return
            if method in {"send", "stream", "fetch"} and not (
                    known or host or re.search(r"(client|ws|socket|transport|session|http|source|github|adapter)", receiver, re.I)):
                return
            if host or is_path or is_client or method in {"request", "post", "head", "fetch"} or (
                    method == "send" and re.search(r"ws|adapter|socket", receiver)):
                operation = method.upper()
                if method in {"request", "stream"}:
                    verb = literal(kw(node, "method", arg(node)), self.constants)
                    operation = verb.upper() if verb.lower() in WEB else "REQUEST"
                    first = kw(node, "url", arg(node, 1))
                    host = HOST_RE.match(literal(first, self.constants))
                target = endpoint(first, self.constants) if method != "send" else "{active connection}"
                self.add(node, "python.http" if method not in {"send", "open"} else "python.delegate",
                         operation, target, transport="http(s)" if method != "send" else "connection",
                         called=short, action="read" if operation in {"GET", "HEAD"} else "dispatch",
                         policy="runtime" if operation in {"GET", "HEAD"} else "private",
                         evidence="transport-call" if known or host else "receiver-candidate",
                         requirement="conditional" if known or host else "unknown")
                return
        if method in TRANSPORT_CALLS or name in {
            "webbrowser.open", "webbrowser.open_new", "webbrowser.open_new_tab",
            "socket.socket", "socket.socketpair", "socket.create_server",
        } or (method in {"connect", "connect_ex", "bind", "listen", "accept"} and (
                is_client or re.search("sock|websocket|listener", receiver, re.I) or host)):
            self.add(node, "python.transport", method, endpoint(first, self.constants), called=short,
                     transport="network-or-ipc", policy="runtime", action="transport", evidence="transport-call")
            return
        if method in EXT_CALLS | {"get_caller_identity", "fetch_models", "invoke_model", "invoke_model_with_response_stream",
                                   "get_current_user", "send_activity", "list_foundation_models", "list_inference_profiles",
                                   "list_deployments", "generate_content_stream", "batch_generate_content", "chat_stream",
                                   "start_chat", "create_chat_completion", "send_photo", "send_media_group", "send_animation",
                                   "send_location", "get_chat", "get_chat_member", "set_my_commands", "answer_callback_query",
                                   "set_message_reaction", "edit_message_caption", "edit_message_reply_markup"} or (
                known and method in {"send", "stream", "connect", "create", "generate_content",
               "execute", "response", "chat", "completions", "list", "predict", "generate", "transcribe"}) or (
                method in {"create", "stream", "generate", "execute", "invoke", "generate_content"} and
                re.search(r"messages|chat|completion|responses|model|speech|api|audio|voice|sdk|client", receiver)):
            self.add(node, "python.sdk", method, short, kind="python-sdk", action="sdk", transport="sdk",
                     policy="runtime", requirement="conditional" if known else "unknown",
                     evidence="sdk-method" if known else "adapter-candidate", via=instance)
            return
        if method in SHELL and (top == "subprocess" or "subprocess" in name):
            command = arg(node)
            if isinstance(command, (ast.Tuple, ast.List)) and command.elts:
                command = command.elts[0]
            text = literal(command, self.constants)
            binary = text.split()[0] if text and re.fullmatch(r"[\w./-]+", text.split()[0]) else "{executable}"
            self.add(node, "python.process", method, binary, called=short, kind="shell", transport="process",
                     policy="private", action="process", requirement="unknown", evidence="command-dependent")
            return
        if method in DELEGATES or method in {"run_command", "run_in_terminal", "client_call", "call_tool"}:
            self.add(node, "upstream.delegate", method, name, called=short, kind="dispatch", transport="host",
                     policy="private", action="delegate", requirement="unknown", evidence="implementation-dependent")
