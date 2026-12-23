"""Shared rows for inverse service evidence. This module never contacts a service."""

from __future__ import annotations

from collections import Counter, defaultdict
from dataclasses import dataclass, field
from hashlib import sha256
import json
from pathlib import Path

from ui_source import ROOT, digest


# Service identity is scoped by execution plane. Never join rows on host alone.
PHONE = "phone"
HERMES = "selected-hermes"
REMOTE = "remote-hermes"
RUNTIME = "packaged-hermes"
OS = "android-or-handler"
RELAY = "push-relay"
BUILD = "build-host"

# Values identify adaptation decisions, NOT assertions that a screen implements them.
POLICIES = {
    "local": "Local dispatch only. Keep available within OS permissions and active account scope.",
    "loopback": "Check runtime ownership and process state. Never gate loopback on Internet status.",
    "read": "Keep scoped cache and stale label. Coalesce authorized visible reads, reject stale replies.",
    "private": "No automatic probe or replay. Recheck permission, identity and intent before each use.",
    "mutation": "Keep draft and last status. Reconcile by read if possible. Never repeat on reconnect.",
    "stream": "Preserve progress. Distinguish disconnected from finished. Reacquire grants on explicit restart.",
    "oauth": "Keep entry. Explain provider or browser error. Use a fresh user-initiated flow.",
    "media": "Show local preview, title and local alternative. Load external content on demand.",
    "market": "Keep installed items and scoped cache. Refresh catalog on demand with bounded backoff.",
    "artifact": "Keep installed version. Validate partial files. Reconfirm acquisition and installation.",
    "link": "Preserve text and copy action. Open by explicit intent. Dispatch is not network evidence.",
    "relay": "Report relay and push capability separately. Keep permitted manual refresh available.",
    "signal": "Observe system signal only. Invalidate superseded evidence, never replay sensitive work.",
    "runtime": "Observe the actual runtime operation. Resolve destination at use, never probe a preset.",
    "build": "Resolve during build or packaging only. Do not probe from the app.",
    "unknown": "Destination is late-bound. Preserve intent and report unknown until actual use.",
}


@dataclass
class Inventory:
    rows: dict = field(default_factory=dict)
    files: dict = field(default_factory=dict)
    notes: list = field(default_factory=list)
    edges: set = field(default_factory=set)

    def source(self, file, source, scope):
        checksum = sha256(source.encode("utf-8")).hexdigest()
        prev = self.files.setdefault(file, dict(file=file, sha256=checksum, scope=scope))
        if prev["sha256"] != checksum:
            raise ValueError(f"Different source versions for {file}")

    def add(self, file, line, owner, target, service_id, operation, endpoint, *,
            kind="operation", transport="https", executor=PHONE, requirement="required",
            effect="read", policy="read", evidence="source", scope="production",
            call_id="", declaration="", downstream="", via="", condition="", **more):
        if policy not in POLICIES or not service_id or not endpoint or not operation or not line:
            raise ValueError((file, line, service_id, operation, endpoint, policy))
        if requirement not in {"required", "optional", "enhancement", "none", "conditional", "unknown"}:
            raise ValueError(requirement)
        if file not in self.files:
            raise ValueError(f"Untracked input {file}")
        identity = call_id or f"{file}#{owner}:{line}:" + str(more.get("column", 0))
        rid = "net-" + digest(identity, target, kind, executor, service_id, operation, endpoint, condition)
        row = dict(id=rid, file=file, line=line, owner=owner, target=target, service_id=service_id,
                   operation=operation, endpoint=endpoint, transport=transport, executor=executor,
                   requirement=requirement, effect=effect, policy=policy, evidence=evidence, scope=scope,
                   kind=kind, availability="not-applicable" if requirement == "none" else "unknown",
                   verification="static", runtime_evidence="not-executed")
        for key, value in dict(call_id=call_id, declaration=declaration, downstream=downstream,
                               via=via, condition=condition, **more).items():
            if value:
                row[key] = value
        old = self.rows.setdefault(rid, row)
        if old != row:
            raise ValueError(f"Ambiguous service evidence {old} vs {row}")
        return rid

    def call(self, c, *args, **kwargs):
        return self.add(c.src.path, c.line, c.signature, c.name, *args, call_id=c.id,
                        declaration=c.owner.id if c.owner else "", **kwargs)

    def unresolved(self, file, line, code, reason):
        self.notes.append(dict(file=file, line=line, target=code, reason=reason))

    def tables(self):
        key = lambda r: (r["file"], r["line"], r["id"])
        catalog = defaultdict(list)
        for row in self.rows.values():
            catalog[row["service_id"]].append(row)
        yield "files", sorted(self.files.values(), key=lambda r: r["file"])
        yield "calls", sorted(self.rows.values(), key=key)
        yield "catalog", (
            dict(service_id=sid, records=len(rows), endpoints=len({r["endpoint"] for r in rows}),
                 **{k: sorted({r[k] for r in rows}) for k in
                    ("executor", "transport", "scope", "kind", "effect", "requirement", "policy")})
            for sid, rows in sorted(catalog.items()))
        yield "edges", (dict(source=a, target=b, relation=why) for a, b, why in sorted(self.edges))
        yield "policies", (dict(policy=k, decision=v) for k, v in sorted(POLICIES.items()))
        yield "review", sorted(self.notes, key=lambda r: (r["file"], r["line"]))

    def write(self, output: Path):
        if not output.resolve().is_relative_to((ROOT / "build").resolve()):
            raise ValueError("Generated evidence must stay in build/")
        output.mkdir(parents=True, exist_ok=True)
        counts = Counter()
        for name, data in self.tables():
            target = output / f"service-{name}.jsonl"
            tmp = target.with_suffix(".partial")
            if tmp.is_symlink() or target.is_symlink():
                raise ValueError(target)
            counts[name] = 0
            with tmp.open("w", encoding="utf-8", newline="\n") as fh:
                for row in data:
                    fh.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")
                    counts[name] += 1
            tmp.replace(target)
        return counts
