"""Expand the pinned provider, model and generated tool tables without importing upstream code."""

from __future__ import annotations

import ast

from service_python import dotted, literal, kw, endpoint

STATIC = "hermes_cli/models_catalog_static.py"
CODEX = "hermes_cli/codex_models.py"
MODELS = "hermes_cli/models.py"
AUTH = "hermes_cli/auth.py"
CONSTANTS = "hermes_cli/auth_constants.py"
OVERLAYS = "hermes_cli/providers.py"
GENERATED = {
    "plugins/platforms/a2a/tools.py": "a2a",
    "plugins/video_gen/xai/__init__.py": "video_gen",
    "tools/kanban_tools.py": "kanban",
    "tools/discord_tool.py": "discord",
}


def fields(tree):
    for node in tree.body:
        if isinstance(node, ast.AnnAssign):
            yield dotted(node.target), node.value
        if isinstance(node, ast.Assign) and len(node.targets) == 1:
            yield dotted(node.targets[0]), node.value


def ids(items):
    rows = {}
    for item in items:
        value = literal(item)
        if not value or value in rows:
            raise ValueError(f"Revisit model table at line {item.lineno}")
        rows[value] = item
    return rows


class Registry:
    def __init__(self):
        self.tables = {}

    def read(self, visitor, tree):
        path = visitor.path
        if visitor.scope != "pinned-runtime":
            return
        if path in {STATIC, CODEX, MODELS, AUTH, CONSTANTS, OVERLAYS}:
            self.tables[path] = visitor, dict(fields(tree))
        if path in GENERATED:
            self.tools(visitor, tree)

    def finish(self):
        if not self.tables:
            return
        self.models()
        self.profiles()

    def models(self):
        visitor, tables = self.tables[STATIC]
        codex_visitor, codex = self.tables[CODEX]
        router = ids(tables["OPENROUTER_MODELS"].generators[0].iter.elts)
        gateway = tables["VERCEL_AI_GATEWAY_MODELS"]
        vercel = ids([gateway.left.elts[0].elts[0], *gateway.right.generators[0].iter.elts])
        chatgpt = ids(codex["DEFAULT_CODEX_MODELS"].elts)
        templates = {literal(item.elts[0]) for item in codex["_FORWARD_COMPAT_TEMPLATE_MODELS"].elts}
        if not templates <= chatgpt.keys():
            raise ValueError("Codex synthesis changed")
        grok = ids(tables["_XAI_STATIC_FALLBACK"].elts)
        grok.update(ids(tables["_XAI_CURATED_EXTRAS"].elts))
        excluded = set(ids(tables["_OPENROUTER_ONLY"].elts))

        def record(v, provider, entries, origin):
            for model, node in entries.items():
                v.add(node, "model.curated", model, provider, kind="model", action="configuration",
                      transport="none", requirement="none", policy="local", called=origin,
                      evidence="static-model-id", via=provider,
                      condition="catalog candidate only; inference needs the selected runtime and provider")

        record(visitor, "openrouter", router, "OPENROUTER_MODELS")
        catalog = tables["_PROVIDER_MODELS"].args[0]
        for key, value in zip(catalog.keys, catalog.values):
            name = literal(key)
            v = visitor
            if isinstance(value, ast.List):
                entries = ids(value.elts)
            elif name == "nous":
                if dotted(value.generators[0].iter) != "OPENROUTER_MODELS" or not value.generators[0].ifs:
                    raise ValueError("Review Nous model filtering")
                entries = {k: m for k, m in router.items() if k not in excluded and not k.endswith(":free")}
            elif name == "ai-gateway" and dotted(value.generators[0].iter) == "VERCEL_AI_GATEWAY_MODELS":
                entries = vercel
            elif name == "openai-codex" and dotted(value.func) == "_codex_curated_models":
                v, entries = codex_visitor, chatgpt
            elif name in {"xai", "xai-oauth"} and dotted(value.func) == "_xai_finalize_catalog":
                entries = grok
            elif isinstance(value, ast.Call) and dotted(value.func) == "list":
                entries = ids(tables[dotted(value.args[0])].elts)
            else:
                raise ValueError(f"Unclassified model catalog {name}")
            visitor.add(key, "model.builtin", name, "_PROVIDER_MODELS", kind="preset",
                        action="configuration", transport="none", requirement="none", policy="local",
                        evidence="static-provider-row", static_entries=len(entries))
            record(v, name, entries, "_PROVIDER_MODELS")
        for item in tables["CANONICAL_PROVIDERS"].generators[0].iter.elts:
            visitor.add(item, "model.picker", literal(item.elts[0]), "CANONICAL_PROVIDERS", kind="preset",
                        action="configuration", transport="none", requirement="none", policy="local",
                        evidence="provider-picker-candidate")
        v, models = self.tables[MODELS]
        bindings = models["_PROVIDER_CATALOG_FETCHERS"]
        for key, fn in zip(bindings.keys, bindings.values):
            target = (dotted(next(c.func for c in ast.walk(fn) if isinstance(c, ast.Call)))
                      if isinstance(fn, ast.Lambda) else dotted(fn))
            rid = v.add(key, "model.discovery", literal(key), target, kind="binding",
                        action="catalog-fetch", transport="provider", policy="market",
                        evidence="provider-catalog-fetcher", via="provider_model_ids")
            v.graph.calls[rid].add(v.module + "." + target)

    def profiles(self):
        _, constants = self.tables[CONSTANTS]
        values = {name: literal(item) for name, item in constants.items() if item is not None}
        for name, node in constants.items():
            if isinstance(node, ast.JoinedStr):
                for item in node.values:
                    if isinstance(item, ast.FormattedValue):
                        name_in_url = dotted(item.value)
                        if values.get(name_in_url):
                            values[name] = values[name].replace("{" + name_in_url + "}", values[name_in_url])
        visitor, auth = self.tables[AUTH]

        def add(v, item, name, role, location, auth_type=""):
            v.add(item, "model.profile", name, location, kind="preset",
                  action="configuration", transport="provider-defined", policy="runtime",
                  called=role, evidence="declared-profile", auth_mode=auth_type,
                  condition="provider configuration, credentials, region and environment overrides apply")

        for item in auth["_REGISTRY_ROWS"].elts:
            if isinstance(item, ast.Tuple):
                add(visitor, item, literal(item.elts[0]), "inference_base_url",
                    endpoint(item.elts[2], values), "api_key")
            elif dotted(item.func) == "ProviderConfig":
                for key in ("inference_base_url", "portal_base_url"):
                    if node := kw(item, key):
                        add(visitor, node, literal(item.args[0]), key, endpoint(node, values), literal(item.args[2]))
            else:
                raise ValueError("Revisit auth registry")
        v, overrides = self.tables[OVERLAYS]
        fields = overrides["HERMES_OVERLAYS"]
        for key, item in zip(fields.keys, fields.values):
            if base := kw(item, "base_url_override"):
                url = literal(base, values)
                add(v, item, literal(key), "base_url_override",
                    url if url.startswith("moa://") else endpoint(base, values))
            elif kw(item, "base_url_env_var"):
                add(v, item, literal(key), "base_url_env_var", "{configured provider origin}")
        for name in ("MINIMAX_OAUTH_CN_BASE", "MINIMAX_OAUTH_CN_INFERENCE"):
            add(self.tables[CONSTANTS][0], constants[name], "minimax-oauth/cn", name, values[name])

    def tools(self, v, tree):
        group = GENERATED[v.path]
        tables = dict(fields(tree))
        if group == "a2a":
            data = tables["_TOOLS"]
            pairs = [(key, item.elts[0]) for key, item in zip(data.keys, data.values)]
        else:
            if group == "kanban":
                items = tables["_TOOLS"].elts
            else:
                loop, = [n for n in ast.walk(tree) if isinstance(n, ast.For) and isinstance(n.iter, ast.Tuple)
                         and any(isinstance(c, ast.Call) and dotted(c.func).endswith((".register_tool", ".register"))
                                 for c in ast.walk(n))]
                items = loop.iter.elts
            pairs = [(item.elts[0], item.elts[2]) for item in items]

        def record(key, handler, toolset, method, role):
            target = dotted(handler)
            rid = v.add(key, "upstream.tools", method, toolset, kind="registration", called=role,
                        action="register", transport="tool", evidence="expanded-tool-table", via=target)
            v.graph.calls[rid].add(v.module + "." + target)
        for key, handler in pairs:
            tool = literal(key)
            record(key, handler, tool if group == "discord" else group, tool, "register")
        if group == "discord":
            core = set(ast.literal_eval(tables["_CORE_ACTION_NAMES"].args[0]))
            for entry in tables["_ACTION_MANIFEST"].elts:
                action = literal(entry.elts[0])
                record(entry.elts[0], entry.elts[1], "discord" if action in core else "discord_admin",
                       action, "discord-action")
