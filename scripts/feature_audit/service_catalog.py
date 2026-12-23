"""Track provider configuration, source attribution, assets and URL literals.

Presets, validation inputs, and executable calls remain different evidence classes.
No catalog entry, even a fixed endpoint, authorizes a network probe.
"""

from __future__ import annotations

from collections import defaultdict
from pathlib import Path
import re
from xml.etree import ElementTree as ET
from urllib.parse import urlsplit

from service_http import literal, template, values
from service_index import PHONE, HERMES, RUNTIME, OS
from service_rpc import point, strings
from ui_source import ROOT


def presets(sources):
    constants = {}
    for src in sources:
        file = Path(src.path).stem
        if file == "ProviderModels":
            row = next(row for row in src.rows() if row[0] == "D" and row[3] == "ZHIPU_PROBE_ENDPOINTS")
            for i, url in enumerate(re.findall(r'"(https://[^"]+)"', src.span(row[1], row[2]))):
                constants[f"ZHIPU_PROBE_ENDPOINTS[{i}]"] = url
        if file in {"AccountProvider", "PhoneProtocol", "AboutHermes", "ClientRelease"} and src.packed:
            for row in src.rows():
                if row[0] == "D" and (m := re.search(r'=\s*"(https://[^"]+)"', src.span(row[1], row[2]))):
                    constants[file + "." + row[3]] = m[1]
                    constants[row[3]] = m[1]
        if src.path.endswith("/values/site.xml"):
            for node in ET.fromstring(src.text):
                if node.attrib.get("name") == "client_repository":
                    constants["repository"] = node.text or ""
    if not constants.get("repository"):
        raise ValueError("Cannot bind project attribution")
    return constants


def provider(service, graph, constants, c):
    args = {p: c.src.span(start, end) for p, start, end in c.params()}
    file = Path(c.src.path).stem
    local = c.name == "LocalServiceTemplate"
    region = c.name == "ProviderRegionVariant"
    raw = args.get("baseUrl", args.get("defaultBaseUrl", ""))
    url = literal(raw) or constants.get(raw)
    if raw and not url and raw != '""':
        service.unresolved(c.src.path, c.line, c.name, "provider URL expression changed")
        return
    if not url:
        url = "{configured endpoint or provider SDK}"
    name = literal(args["label"] if local else args["id"])
    parent = next((a for a in c.ancestors() if a.name == "ProviderCatalogEntry"), None)
    if parent:
        parent_args = {p: literal(c.src.span(a, b)) for p, a, b in parent.params()}
        name = parent_args["id"] + "/" + name
    if not name:
        service.unresolved(c.src.path, c.line, c.name, "provider ID expression changed")
        return
    condition = "local template" if local else "regional override" if region else "provider editor"
    api = args.get("apiMode", args.get("defaultApiMode", "")).rsplit(".", 1)[-1]
    service.call(c, "model.preset." + ("phone" if local else "hermes"), name, url,
                 kind="preset", executor=PHONE if local else HERMES, condition=condition,
                 requirement="conditional", transport="provider-defined", effect="configuration",
                 policy="runtime", evidence="selectable-preset", via=file,
                 api_mode=api or "API_MODE_CHAT_COMPLETIONS", discovery=args.get("discoveryKind"),
                 auth_modes=re.findall(r"ProviderAuthMethod\.(\w+)", args.get("authMethods", "")),
                 plugin=literal(args.get("officialPluginPackage", "")))


def accounts(service, graph):
    for row in graph.src.rows():
        if row[0] != "E":
            continue
        args = [graph.src.span(a, b) for _, a, b, _ in row[4]]
        slug, _, base = map(literal, args[:3])
        for i, source in enumerate(args[2:]):
            for host in re.findall(r'"([^"]+)"', source):
                role = ("inference", "oauth-portal", "guest-dns")[i]
                service.add(graph.src.path, graph.src.at(row[1]), "AccountProvider." + row[3], role,
                            "account." + slug, role, host, kind="preset",
                            executor=[RUNTIME, OS, PHONE][i], requirement="conditional",
                            transport=["https", "browser", "dns"][i], effect="configuration",
                            policy=["runtime", "oauth", "runtime"][i],
                            evidence=["device-code-base", "allowed-domain-or-subdomain", "ToolHosts.refresh"][i])


def link(service, c, sid, url, policy="link", **opts):
    args = dict(kind="link", executor=OS, transport="external-handler", requirement="optional",
                effect="external-navigation", policy=policy, evidence="dispatch-only")
    args.update(opts)
    return service.call(c, sid, "open", url, **args)


def attribution(service, graph, constants):
    for c in graph.calls:
        if c.name == "OfficialMobileLink":
            link(service, c, "link.play.google.com",
                 "https://play.google.com/store/apps/details?id=ai.nousresearch.hermes.mobile",
                 via="OfficialMobileLink → PublicPageLink → ProjectLinkHandlers.open",
                 condition="visible UI, explicit tap, Play Store or HTTPS browser")
            continue
        if c.name != "LinkRow":
            continue
        # The copy action has its own label. Resolve the formal URL parameter,
        # including older LinkRow signatures and named arguments.
        args = {k: c.src.span(a, b).strip() for k, a, b in c.params()}
        raw = args.get("url", "")
        url = (literal(raw) or constants.get(raw, "")).replace("$repository", constants["repository"])
        if not url.startswith("https://") or "$" in url or not urlsplit(url).hostname:
            service.unresolved(c.src.path, c.line, c.name, "unbound attribution")
            continue
        host = urlsplit(url).hostname
        scoped = "PublicPageLink(" in graph.src.text
        via = "LinkRow → PublicPageLink → ProjectLinkHandlers.open" if scoped else "LinkRow → LocalUriHandler.openUri"
        sid = "link.external" if scoped and host not in {"github.com", "nousresearch.com"} else "link." + host
        link(service, c, sid, url, via=via, label=literal(args.get("title", "")))


URL = re.compile(r'^(?:https?|wss?|market)://[^ \n"<>]+$')
DOMAIN = re.compile(r"^\.?([a-zA-Z0-9_-]+\.)+[a-z]{2,15}$")
LITERAL_SOURCES = {
    "OfficialHermesPlay": "attribution", "AboutHermes": "attribution", "AccountBillingClient": "billing-portal",
    "AnalyticsAndPreviewClient": "preview-link", "ExternalIssuePreviewCard": "preview-link",
    "ClientRelease": "release", "RichMediaEmbeds": "media", "VsCodeThemeImporter": "theme-market",
    "ProviderModels": "model", "PhoneProtocol": "model", "AccountProvider": "account",
    "ProviderCatalog": "provider", "ServiceChoice": "model", "ToolHosts": "host-validation",
    "DashboardServerStore": "server-input", "MessageDocuments": "document-link",
    "PreviewOrigin": "loopback", "WebPreviewTabs": "loopback", "HermesLoginProtocol": "callback",
    "PhoneShell": "sandbox", "PhoneGateway": "virtual", "LoginTabs": "handler-lookup",
    "SystemOpsClient": "unused-diagnostic-alternatives",
    "LibraryArtifactIndex": "XML-namespace", "PhoneMcpPage": "placeholder",
}
HOST_INPUTS = {
    "AccountProvider", "ClientRelease", "ProviderModels", "PhoneProtocol", "Provider", "ProviderVault",
    "MultiServerAndCloudClient", "ExternalIssuePreviewCard", "AnalyticsAndPreviewClient",
    "RichMediaEmbeds", "DashboardServerStore", "WorkspaceFileClient", "PublicLinks", "PhoneGatewaySheet",
    "ProviderCatalog", "MessageDocuments",
}


def scan_catalog(service, graph, constants):
    file = Path(graph.src.path).stem
    if file == "AccountProvider":
        accounts(service, graph)
    if file in {"AboutHermes", "ProjectIntroduction"}:
        attribution(service, graph, constants)
    for c in graph.calls:
        if c.name in {"ProviderCatalogEntry", "ProviderRegionVariant", "LocalServiceTemplate"}:
            provider(service, graph, constants, c)
    for offset, text in strings(graph):
        if URL.fullmatch(text):
            if re.search(r"//(host:|(?:\w+\.)?example\.(com|invalid))", text):
                role = "example"
            elif file == "Provider" and text.startswith("http://127[.]"):
                role = "loopback-pattern"
            elif text == "https://play.google.com/store/apps/details?id=ai.nousresearch.hermes.mobile":
                role = "attribution"
            else:
                role = LITERAL_SOURCES.get(file)
            if not role:
                service.unresolved(graph.src.path, graph.src.at(offset), file, "new URL constant")
                role = "unknown"
            point(service, graph, offset, "url", "literal." + role, "URL", template(text),
                  kind="literal", transport="none", requirement="none", policy="local",
                  effect="constant", evidence="source-literal-only")
        elif file in HOST_INPUTS and DOMAIN.fullmatch(text) and text.rsplit(".", 1)[-1] in {
            "com", "org", "net", "io", "ai", "invalid", "app", "cn", "us", "be", "gl", "co", "me", "dev",
        }:
            point(service, graph, offset, "host", "literal.hostname", "host", text, kind="literal",
                  transport="none", requirement="none", policy="local", effect="constant",
                  evidence="source-literal-only")
