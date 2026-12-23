"""Separate contact candidates from catalog entries, local operations and protocol bindings."""

from __future__ import annotations

from collections import defaultdict

# These are source observations with explicit limits, not automatic classifications
# of the originating UI action. A single action can have several independent legs.
DECLARATIONS = {"asset", "declaration", "dependency", "guard", "import", "literal", "manifest", "model",
                "preset", "registration", "resource", "retired", "tool"}
INBOUND = {"event", "handler", "reverse"}
CANDIDATES = {"receiver-candidate", "adapter-candidate", "implementation-dependent", "command-dependent"}


def classify(row):
    kind, scope, evidence = (row[k] for k in ("kind", "scope", "evidence"))
    if scope == "build":
        return "build-only", "Build or packaging input. Application reachability does not apply."
    if scope == "documentation":
        return "reference", "Documentation reference only. No automatic navigation."
    if kind == "catalog":
        return "install-source", "Market metadata only. Host installation, eligibility and grants unknown."
    if kind in DECLARATIONS:
        if kind == "model":
            return "reference", "Model identifier or file only. Selection, artifact download and inference not exercised."
        if kind == "resource":
            return "reference", "Asset metadata only. Rendering or transfer is not implied."
        if scope.startswith("merged-"):
            return "reference", "Single-variant SDK or merge reference. No execution or other variant inferred."
        if scope == "connector":
            return "reference", "Pinned optional connector contract only. Installation and grants unknown."
        return "reference", "Declaration or local reference. No network operation inferred."
    if kind in INBOUND:
        return "inbound", "Protocol reception or parser. No outward reachability inferred."
    if kind == "signal":
        return "signal", "OS connectivity signal only. No service status inferred."
    if row["requirement"] == "none":
        return "local-leg", "This leg does not require Internet. Its caller or continuation can use other services."
    if kind == "link" or row["transport"] in {"browser", "external-handler"}:
        return "handoff", "User handoff only. A successful intent does not prove access."
    if kind in {"background", "schedule", "binding", "dispatch", "intent"}:
        return "delegate", "Execution depends on configuration, an authorized event or explicit invocation."
    if kind in {"sdk", "python-sdk", "shell"} or evidence in CANDIDATES:
        return "conditional", "Provider, local process or SDK implementation undecided. No device trace supplied."
    if scope == "connector":
        return "transport-site", "Pinned optional connector only. No deployed host, account or relay exercised."
    if scope in {"pinned-runtime", "android-runtime", "relay"}:
        return "transport-site", "Code path only. No configured deployment or downstream service exercised."
    if evidence in {"adapter-no-production-caller", "builder-no-production-caller"}:
        return "conditional", "No production caller established. Must not trigger an automatic probe."
    if kind == "device":
        return "conditional", "Device action depends on prior authorization and current platform permission."
    return "transport-site", "Call site only. No credential, user endpoint or external API exercised."


def annotate(service):
    direct = defaultdict(set)
    handlers = defaultdict(set)
    for a, b, relation in service.edges:
        if relation == "protocol-match":
            direct[a].add(b)
        elif relation == "handler":
            handlers[a].add(b)
    for row in service.rows.values():
        row["evidence_class"], row["qualification"] = classify(row)
        if targets := direct.get(row["id"]):
            row["handlers"] = sorted(targets)
        if names := handlers.get(row["id"]):
            row["handler_symbols"] = sorted(names)
