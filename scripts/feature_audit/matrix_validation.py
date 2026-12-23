"""Protect per-operation acceptance against stale or partial checks."""

from __future__ import annotations

from collections import defaultdict

from matrix_facts import SHA, field_types, insist, valid_id
from matrix_index import digest


DEGRADED_AVAILABILITY = {"partial", "unavailable"}
LIMITED_AVAILABILITY = {"partial", "unavailable", "unknown"}


def run_key(record):
    """Distinguish runs across layer, mode, build, environment and case name."""
    return (
        record.get("layer", ""),
        record.get("mode", ""),
        record.get("build", ""),
        record.get("environment", ""),
        record.get("case", ""),
    )


def run_bucket(record):
    """Classify verification tier explicitly, preserving execution mode."""
    layer = record.get("layer", "")
    mode = record.get("mode", "")
    if layer == "source" or mode == "static":
        return "source_static"
    if layer == "compile":
        return "compile"
    if layer in {"unit", "integration", "release"}:
        return layer
    if layer == "device":
        return f"device_{mode}" if mode in {"real", "automated", "simulated"} else "device_other"
    if layer == "emulator":
        return f"emulator_{mode}" if mode in {"real", "automated", "simulated"} else "emulator_other"
    if layer in {"hermes", "model", "external"}:
        if mode == "real":
            return "real_service"
        if mode in {"automated", "simulated"}:
            return f"service_{mode}"
        return "service_other"
    return "unknown"


def effective_outcome(record):
    """Keep partial, unavailable and unknown availability distinct from a full pass."""
    result = record.get("result", "")
    if result == "pass" and record.get("availability") in LIMITED_AVAILABILITY:
        return record["availability"]
    return result or "unknown"


def run_conflicts(runs):
    """Classify conflicting outcomes on the same run_key. Distinct run_keys never conflict."""
    by_key = defaultdict(set)
    for record in runs:
        by_key[run_key(record)].add(effective_outcome(record))
    pass_outcomes = {"pass", "partial", "unavailable", "unknown"}
    fail_keys = {rk for rk, outs in by_key.items() if "fail" in outs and (outs & pass_outcomes)}
    avail_keys = {rk for rk, outs in by_key.items() if len(outs & pass_outcomes) > 1}
    pending_keys = {
        rk for rk, outs in by_key.items()
        if len(outs) > 1 and ("untested" in outs or "na" in outs)
    }
    return dict(
        fail=fail_keys,
        availability=avail_keys,
        pending=pending_keys,
        all=fail_keys | avail_keys | pending_keys,
    )


def accepted_cases(key, author, claims, valid_cases):
    """Return case names signed by valid independent current-fingerprint accept claims."""
    author_key = author.strip().casefold()
    valid_set = set(valid_cases)
    signed = set()
    for claim, _ in claims:
        if (claim["fingerprint"] == key
                and claim["reviewer"].strip().casefold() != author_key
                and claim["verdict"] == "accept"
                and set(claim["cases"]) <= valid_set):
            signed.update(claim["cases"])
    return signed


def validation_record(row, tasks):
    fields = set("id reviewer fingerprint verdict cases note".split())
    insist(row.keys() == fields, f"Validation requires {sorted(fields)}")
    field_types(row, {"cases"})
    valid_id(row["id"], tasks)
    insist(row["reviewer"].strip() and row["note"].strip(), "Name the reviewer and explain the scope")
    insist(row["verdict"] in ("accept", "fix", "unknown"), "Invalid validation verdict")
    insist(row["verdict"] != "accept" or row["cases"], "Acceptance requires explicit cases")
    insist(SHA.fullmatch(row["fingerprint"]), "Bad validation fingerprint")


def acceptance(source, signature, author, runs, claims, approved, *, require_digest=False):
    """Verify per run_key; separate degraded passes from normal passes; ignore stale claims once superseded."""
    key = digest(source, signature, sorted(digest(record) for record in runs))
    valid_runs, wrong_digest = [], []
    for record in runs:
        if require_digest:
            mismatch = record.get("digest") != source
        else:
            mismatch = "digest" in record and record["digest"] != source
        (wrong_digest if mismatch else valid_runs).append(record)
    all_failed = [record for record in valid_runs if record.get("result") == "fail"]
    exec_runs = [
        record for record in valid_runs
        if record.get("layer") not in {"compile", "source"} and record.get("mode") != "static"
    ]
    non_exec_failed = [
        record for record in valid_runs
        if record.get("result") == "fail" and record not in exec_runs
    ]
    failed_keys = {run_key(record) for record in exec_runs if record.get("result") == "fail"}
    pending_keys = {run_key(record) for record in exec_runs if record.get("result") == "untested"}
    unknown_avail_keys = {
        run_key(record) for record in exec_runs
        if record.get("result") == "pass" and record.get("availability") == "unknown"
    }
    degraded_pass_keys = {
        run_key(record) for record in exec_runs
        if record.get("result") == "pass" and record.get("availability") in DEGRADED_AVAILABILITY
    }
    normal_pass_keys = {
        run_key(record) for record in exec_runs
        if record.get("result") == "pass" and record.get("availability") in (None, "available")
    }
    conflicts = run_conflicts(exec_runs)
    avail_conflict_keys = conflicts["availability"]
    conflict_keys = conflicts["fail"]
    blocked_conflict_keys = conflicts["all"]
    clean_normal_keys = normal_pass_keys - blocked_conflict_keys - failed_keys - pending_keys - unknown_avail_keys
    clean_degraded_keys = degraded_pass_keys - blocked_conflict_keys - failed_keys - pending_keys - unknown_avail_keys
    normal_cases = {rk[4] for rk in clean_normal_keys}
    cases = {rk[4] for rk in (clean_normal_keys | clean_degraded_keys)}
    gaps = []
    if not approved:
        gaps.append("功能、策略或引导仍需复核")
    if wrong_digest:
        gaps.append("存在缺少或非当前代码指纹的验证记录")
    if not cases:
        gaps.append("缺少实际执行断言")
    if failed_keys or pending_keys:
        gaps.append("存在失败或未执行用例")
    if non_exec_failed:
        gaps.append("存在当前构建或静态检查失败")
    if conflict_keys:
        gaps.append("同一运行记录存在失败与通过冲突")
    if avail_conflict_keys:
        gaps.append("同一运行记录存在可用性冲突")
    if unknown_avail_keys:
        gaps.append("存在可用性未知记录")
    if clean_degraded_keys and not clean_normal_keys:
        gaps.append("仅有降级/受限可用性通过，缺少正常可用路径断言")
    current_claims = [(claim, path) for claim, path in claims if claim["fingerprint"] == key]
    stale_claims = [(claim, path) for claim, path in claims if claim["fingerprint"] != key]
    if not current_claims:
        gaps.append("缺少当前验收指纹的独立验收" if stale_claims else "独立验收人未核对全部场景")
    author_key = author.strip().casefold()
    accepted_current = False
    signed_cases = set()
    for claim, path in current_claims:
        if claim["reviewer"].strip().casefold() == author_key:
            gaps.append(f"{path} 不能自验")
        elif claim["verdict"] != "accept" or not set(claim["cases"]) <= cases:
            gaps.append(f"{path} 验收有异议或用例未通过")
        else:
            accepted_current = True
            signed_cases.update(claim["cases"])
    if current_claims and not accepted_current and not any("不能自验" in g or "验收有异议" in g for g in gaps):
        gaps.append("独立验收人未核对全部场景")
    if clean_normal_keys and accepted_current and not (signed_cases & normal_cases):
        gaps.append("独立验收未覆盖正常可用场景")
    return key, sorted(cases), gaps
