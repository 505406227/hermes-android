"""Bridge Android's private pipes to the two documented Hermes gateway commands."""
import contextlib
import fcntl
import hashlib
import io
import json
import os
import re
import signal
import subprocess as sp
import sys
import time
from pathlib import Path
from urllib.parse import urlsplit

USER = Path("/home/phone")
HOME = USER / ".hermes"
STATE = HOME / "gateway_state.json"
CLI = [sys.executable, "-I", "-B", "-S", "-u", "-X", "utf8", "/runtime/cli.py", "gateway"]
VALID_API_MODES = frozenset(("chat_completions", "anthropic_messages", "codex_responses"))
CONNECTOR_PLUGIN = "hermes-mobile-app-connector"
WEEKLY_PLUGIN = "phone_weekly_reminder"
PHONE_TOOL_PLUGINS = ("phone_calendar", WEEKLY_PLUGIN)
OWNERSHIP_FILE = ".phone-app-managed.json"
sys.path[:0] = ["/runtime", "/deps"]


def emit(line):
    print(line, flush=True)


def resolve_api_mode(raw):
    if raw is None:
        return "chat_completions"
    if not isinstance(raw, str):
        raise ValueError("api_mode")
    mode = raw.strip().lower()
    if not mode:
        return "chat_completions"
    if mode not in VALID_API_MODES:
        raise ValueError("api_mode")
    return mode


def service_profiles(data):
    profiles = []
    for entry in data.get("profiles", []):
        port, grant = entry["port"], entry["grant"]
        if not isinstance(port, int) or not 1024 <= port <= 65535 or not re.fullmatch("[a-f0-9]{64}", grant):
            raise ValueError("profile")
        if not re.fullmatch("[a-f0-9]{32}", entry["id"]) or not re.fullmatch(
            r"[a-zA-Z0-9][a-zA-Z0-9_./:+@~-]{0,191}", entry["model"]
        ):
            raise ValueError("model")
        name = entry["label"].strip()
        if not 1 <= len(name) <= 80 or any(ord(ch) < 32 or 127 <= ord(ch) <= 159 for ch in name):
            raise ValueError("name")
        api_mode = resolve_api_mode(entry.get("api_mode"))
        # The host is an OpenAI-compatible proxy, even when the upstream also speaks /api/tags.
        label = "Ollama Cloud" if name.lower() == "ollama" else name
        profiles.append(dict(
            name=label, provider_key="phone-" + entry["id"], base_url=f"http://127.0.0.1:{port}/v1",
            api_key=grant, model=entry["model"], api_mode=api_mode, discover_models=True,
        ))
    return profiles


def profile_yaml():
    from ruamel.yaml import YAML
    # Upstream can add unquoted model ids containing ':' to a flow mapping.
    # The YAML 1.1 C scanner rejects those ids, even though a 1.2 reader accepts them.
    yaml = YAML(typ="safe", pure=True)
    yaml.default_flow_style = False
    return yaml


def _append_provider_record(target, pk, api_key, base_url):
    if (
        isinstance(pk, str) and pk
        and isinstance(api_key, str) and api_key
        and isinstance(base_url, str) and base_url
    ):
        records = target.setdefault(pk, [])
        if not any(rec["api_key"] == api_key and rec["base_url"] == base_url for rec in records):
            records.append(dict(api_key=api_key, base_url=base_url))


def _load_managed_providers():
    path = HOME / OWNERSHIP_FILE
    if not path.exists():
        return {}, False
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}, True
    if not isinstance(raw, dict):
        return {}, True
    providers = raw.get("providers")
    if not isinstance(providers, dict):
        return {}, True
    cleaned = {}
    for key, record in providers.items():
        if isinstance(record, dict):
            _append_provider_record(cleaned, key, record.get("api_key"), record.get("base_url"))
    retained = raw.get("retained_providers")
    if isinstance(retained, dict):
        for key, records in retained.items():
            if isinstance(records, list):
                for record in records:
                    if isinstance(record, dict):
                        _append_provider_record(cleaned, key, record.get("api_key"), record.get("base_url"))
    return cleaned, True


def _is_legacy_app_entry(entry):
    """Exact schema written by pre-ledger builds (50/52) into custom_providers."""
    if not isinstance(entry, dict):
        return False
    pk = entry.get("provider_key")
    base_url = entry.get("base_url")
    api_key = entry.get("api_key")
    name = entry.get("name")
    model = entry.get("model")
    if not (
        isinstance(pk, str)
        and re.fullmatch(r"phone-[a-f0-9]{32}", pk)
        and isinstance(base_url, str)
        and re.fullmatch(r"http://127\.0\.0\.1:([0-9]{4,5})/v1", base_url)
        and isinstance(api_key, str)
        and re.fullmatch(r"[a-f0-9]{64}", api_key)
        and entry.get("discover_models") is True
        and isinstance(name, str)
        and bool(name.strip())
        and isinstance(model, str)
        and re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_./:+@~-]{0,191}", model)
    ):
        return False
    port = int(base_url.rsplit(":", 1)[1].split("/", 1)[0])
    return 1024 <= port <= 65535


_UNSET = object()


def _is_sha256_hex(value):
    return isinstance(value, str) and re.fullmatch(r"[a-f0-9]{64}", value) is not None


def _current_config_sha256():
    path = HOME / "config.yaml"
    if not path.exists():
        return None, False
    try:
        return hashlib.sha256(path.read_bytes()).hexdigest(), False
    except OSError:
        return None, True


def _load_seeded_plugins(current_config_sha256=_UNSET):
    path = HOME / OWNERSHIP_FILE
    if not path.exists():
        return set(), False
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return set(), True
    if not isinstance(raw, dict):
        return set(), True
    seeded = raw.get("seeded_plugins")
    if seeded is None:
        confirmed = set()
    elif isinstance(seeded, list):
        confirmed = {item for item in seeded if isinstance(item, str) and item}
    else:
        return set(), True
    if "pending_seeded" not in raw:
        return confirmed, False
    pending = raw["pending_seeded"]
    if not isinstance(pending, dict):
        return confirmed, True
    pending_plugins = pending.get("plugins")
    valid_pending_plugins = (
        {item for item in pending_plugins if isinstance(item, str) and item}
        if isinstance(pending_plugins, list)
        else set()
    )
    if (
        not isinstance(pending_plugins, list)
        or not pending_plugins
        or not all(isinstance(item, str) and item for item in pending_plugins)
        or "pre_config_sha256" not in pending
        or "target_config_sha256" not in pending
    ):
        return confirmed | valid_pending_plugins, True
    pre_sha = pending["pre_config_sha256"]
    target_sha = pending["target_config_sha256"]
    if (pre_sha is not None and not _is_sha256_hex(pre_sha)) or not _is_sha256_hex(target_sha):
        return confirmed | valid_pending_plugins, True
    if current_config_sha256 is _UNSET:
        current_sha, read_failed = _current_config_sha256()
        if read_failed:
            return confirmed | valid_pending_plugins, True
    else:
        current_sha = current_config_sha256
    if current_sha == pre_sha:
        # Step B never replaced config.yaml (or config.yaml is still absent on first_init).
        return confirmed, False
    # Step B landed (matches target_config_sha256) or config.yaml was edited afterwards.
    # Promoting pending_seeded guarantees a manual plugin removal/disable is never undone.
    # If the user edited config.yaml after a failed Step B without Step B landing, we also
    # promote rather than overwrite their edit (enabled/disabled checks already guard explicit choices).
    return confirmed | valid_pending_plugins, False


def _seed_phone_plugins_on_upgrade(cfg, seeded_plugins, ledger_corrupt=False):
    """Record each default once so subsequent plugin or toolset removals survive restarts."""
    if ledger_corrupt:
        return seeded_plugins | set(PHONE_TOOL_PLUGINS), set()
    plugins = cfg.get("plugins")
    if not isinstance(plugins, dict):
        return seeded_plugins, set()
    disabled = plugins.get("disabled")
    enabled = plugins.get("enabled")
    if disabled is not None and not isinstance(disabled, list):
        return seeded_plugins, set()
    confirmed = seeded_plugins | {name for name in PHONE_TOOL_PLUGINS if name in (disabled or ())}
    if not isinstance(enabled, list):
        return confirmed, set()

    # Only extend earlier app defaults. Preserve custom selections and independent opt-outs.
    has_defaults = "phone_documents" in enabled or CONNECTOR_PLUGIN in enabled
    toolsets = cfg.get("platform_toolsets")
    cli = toolsets.get("cli") if isinstance(toolsets, dict) else None
    # Hermes' picker saves the plugins it offered. A known but unchecked CLI toolset
    # stays off even when only config.yaml survived an upgrade.
    known = cfg.get("known_plugin_toolsets")
    known_cli = known.get("cli") if isinstance(known, dict) else None
    if isinstance(known_cli, list) and isinstance(cli, list):
        confirmed.update(name for name in PHONE_TOOL_PLUGINS if name in known_cli and name not in cli)
    pending = set()
    for plugin in PHONE_TOOL_PLUGINS:
        if plugin in confirmed:
            continue
        if plugin in enabled:
            confirmed.add(plugin)
        elif has_defaults:
            enabled.append(plugin)
            if isinstance(cli, list) and plugin not in cli:
                cli.append(plugin)
            pending.add(plugin)
    return confirmed, pending


def _atomic_write_bytes(path, data):
    tmp = path.with_suffix(".partial")
    opened = False
    try:
        if os.name != "nt":
            flags = os.O_WRONLY | os.O_CREAT | os.O_TRUNC | getattr(os, "O_NOFOLLOW", 0)
            fd = os.open(tmp, flags, 0o600)
            opened = True
            try:
                os.fchmod(fd, 0o600)
                output = os.fdopen(fd, "wb")
            except BaseException:
                os.close(fd)
                raise
        else:
            output = tmp.open("wb")
            opened = True
        with output:
            output.write(data)
            output.flush()
            os.fsync(output.fileno())
        tmp.replace(path)
    except BaseException:
        if opened:
            with contextlib.suppress(OSError):
                tmp.unlink()
        raise
    if os.name != "nt":
        dir_fd = os.open(path.parent, os.O_RDONLY | getattr(os, "O_DIRECTORY", 0))
        try:
            os.fsync(dir_fd)
        finally:
            os.close(dir_fd)


def _build_retained_providers(managed_providers, owned_entries, app_profiles):
    active = {
        entry["provider_key"]: (entry["api_key"], entry["base_url"])
        for entry in app_profiles
    }
    retained = {}
    for pk, records in managed_providers.items():
        for rec in records:
            if active.get(pk) != (rec["api_key"], rec["base_url"]):
                _append_provider_record(retained, pk, rec["api_key"], rec["base_url"])
    for entry in owned_entries:
        pk = entry.get("provider_key")
        api_key = entry.get("api_key")
        base_url = entry.get("base_url")
        if active.get(pk) != (api_key, base_url):
            _append_provider_record(retained, pk, api_key, base_url)
    for pk in retained:
        retained[pk].sort(key=lambda rec: (rec["api_key"], rec["base_url"]))
    return retained


def _save_managed_providers(app_profiles, seeded_plugins=None, retained_providers=None, pending_seeded=None):
    path = HOME / OWNERSHIP_FILE
    payload = {
        "version": 1,
        "providers": {
            entry["provider_key"]: dict(api_key=entry["api_key"], base_url=entry["base_url"])
            for entry in app_profiles
        },
    }
    if retained_providers:
        payload["retained_providers"] = retained_providers
    if seeded_plugins:
        payload["seeded_plugins"] = sorted(seeded_plugins)
    if pending_seeded:
        payload["pending_seeded"] = pending_seeded
    data = (json.dumps(payload, sort_keys=True, indent=2) + "\n").encode("utf-8")
    _atomic_write_bytes(path, data)


def _is_owned_provider_entry(entry, managed_providers, app_by_key, allow_legacy=False):
    if not isinstance(entry, dict):
        return False
    pk = entry.get("provider_key")
    if not isinstance(pk, str) or not pk:
        return False
    api_key = entry.get("api_key")
    if not isinstance(api_key, str) or not api_key:
        return False
    prior_recs = managed_providers.get(pk)
    if prior_recs and any(rec["api_key"] == api_key for rec in prior_recs):
        return True
    active = app_by_key.get(pk)
    if active is not None and api_key == active["api_key"]:
        return True
    return allow_legacy and _is_legacy_app_entry(entry)


def _reconcile_custom_providers(existing_providers, app_profiles, managed_providers, allow_legacy=False):
    app_by_key = {entry["provider_key"]: entry for entry in app_profiles}
    user_entries = []
    existing_app = {}
    for entry in existing_providers:
        if _is_owned_provider_entry(entry, managed_providers, app_by_key, allow_legacy):
            existing_app[entry["provider_key"]] = entry
        else:
            user_entries.append(entry)
    reconciled_app = []
    for fresh in app_profiles:
        prior = existing_app.get(fresh["provider_key"])
        try:
            same_mode = isinstance(prior, dict) and resolve_api_mode(prior.get("api_mode")) == fresh["api_mode"]
        except ValueError:
            same_mode = False
        if isinstance(prior, dict) and prior.get("base_url") == fresh["base_url"] and same_mode:
            reconciled_app.append({**prior, **fresh})
        else:
            reconciled_app.append(dict(fresh))
    return user_entries + reconciled_app


def _match_app_profile(cur, app_profiles, owned_provider_keys):
    cur_provider = cur.get("provider")
    if isinstance(cur_provider, str) and cur_provider in owned_provider_keys:
        for entry in app_profiles:
            if entry["provider_key"] == cur_provider:
                return entry
    if cur_provider == "custom":
        cur_key = cur.get("api_key")
        if isinstance(cur_key, str) and cur_key:
            for entry in app_profiles:
                if entry["api_key"] == cur_key:
                    return entry
    return None


def configure(data):
    # Only a scoped localhost grant enters Hermes. Existing chats pin its fingerprint across restarts.
    port, grant, name = data["port"], data["grant"], data["model"]
    if not isinstance(port, int) or not 0 < port < 65536 or not re.fullmatch("[a-f0-9]{64}", grant):
        raise ValueError("relay")
    if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_./:+@~-]{0,191}", name):
        raise ValueError("model")
    owner = data.get("export_owner", "")
    if owner and not re.fullmatch("[a-f0-9]{64}", owner):
        raise ValueError("invalid document owner")
    os.environ.update(PHONE_FEED_PORT=str(port), PHONE_FEED_GRANT=grant, PHONE_EXPORT_OWNER=owner)
    zone = str(data.get("zone", "UTC"))
    os.environ["TZ"] = zone if re.fullmatch("[a-zA-Z0-9+_/-]+", zone) and not zone.startswith("/") else "UTC"
    time.tzset()
    login = data.get("login")
    if login is not None:
        from phone_accounts import PROVIDERS
        if login not in PROVIDERS:
            raise ValueError("provider")
        # Hermes selects the native provider adapter and owns token refresh. No relay credential
        # or previous custom endpoint may override the provider's actual transport.
        initial_model = dict(default=name, provider=login)
    else:
        api_mode = resolve_api_mode(data.get("api_mode"))
        initial_model = dict(default=name, provider="custom", base_url=f"http://127.0.0.1:{port}/v1",
                             api_key=grant, api_mode=api_mode)
    app_profiles = service_profiles(data)
    path = HOME / "config.yaml"
    first_init = not path.exists()
    if first_init:
        pre_config_sha256 = None
        managed_providers, _ = _load_managed_providers()
        owned_entries = []
        # Leave tools.tool_search and auxiliary.title_generation at Hermes's native defaults.
        cfg = dict(
            platform_toolsets=dict(
                cli=["todo", "memory", "session_search", "phone_documents", *PHONE_TOOL_PLUGINS, "skills", "computer_use"],
            ),
            terminal=dict(cwd=str(USER)),
            plugins=dict(enabled=["phone_documents", *PHONE_TOOL_PLUGINS, CONNECTOR_PLUGIN]),
            skills=dict(external_dirs=["/app/skills"]),
            custom_providers=app_profiles,
            model=initial_model,
        )
        confirmed_seeded = set()
        pending_plugins = set(PHONE_TOOL_PLUGINS)
        seeded_plugins = pending_plugins
    else:
        pre_config_bytes = path.read_bytes()
        pre_config_sha256 = hashlib.sha256(pre_config_bytes).hexdigest()
        cfg = profile_yaml().load(pre_config_bytes.decode("utf-8"))
        if not isinstance(cfg, dict):
            raise ValueError("config")
        # Preserve user edits to platform_toolsets, skills, and plugins across restarts.
        prior_seeded, ledger_corrupt = _load_seeded_plugins(pre_config_sha256)
        confirmed_seeded, pending_plugins = _seed_phone_plugins_on_upgrade(
            cfg, prior_seeded, ledger_corrupt=ledger_corrupt
        )
        seeded_plugins = confirmed_seeded | pending_plugins
        managed_providers, has_ledger = _load_managed_providers()
        allow_legacy = not has_ledger
        existing_raw = cfg.get("custom_providers")
        existing_providers = existing_raw if isinstance(existing_raw, list) else []
        app_by_key = {entry["provider_key"]: entry for entry in app_profiles}
        owned_entries = [
            entry
            for entry in existing_providers
            if _is_owned_provider_entry(entry, managed_providers, app_by_key, allow_legacy)
        ]
        owned_provider_keys = {entry["provider_key"] for entry in owned_entries}
        legacy_by_key = {entry["provider_key"]: entry["api_key"] for entry in owned_entries} if allow_legacy else {}
        app_keys = {entry["api_key"] for entry in app_profiles if entry.get("api_key")}
        managed_keys = {
            record["api_key"]
            for records in managed_providers.values()
            for record in records
        }
        legacy_keys = set(legacy_by_key.values())
        known_app_keys = app_keys | managed_keys | legacy_keys
        cfg["custom_providers"] = _reconcile_custom_providers(
            existing_providers, app_profiles, managed_providers, allow_legacy
        )
        cur = cfg.get("model")
        if data.get("apply_model") is True:
            cfg["model"] = initial_model
        elif isinstance(cur, str) and cur.strip():
            pass
        elif not isinstance(cur, dict) or not cur.get("default"):
            cfg["model"] = initial_model
        else:
            cur_provider = cur.get("provider")
            cur_key = cur.get("api_key")
            prior_recs = managed_providers.get(cur_provider, ()) if isinstance(cur_provider, str) else ()
            matches_prior = isinstance(cur_key, str) and any(rec["api_key"] == cur_key for rec in prior_recs)
            active_rec = app_by_key.get(cur_provider) if isinstance(cur_provider, str) else None
            matches_active = active_rec is not None and cur_key == active_rec["api_key"]
            is_app_model = (
                matches_prior
                or matches_active
                or (isinstance(cur_provider, str) and cur_provider in legacy_by_key and cur_key == legacy_by_key[cur_provider])
                or (isinstance(cur_provider, str) and cur_provider in owned_provider_keys and not cur_key)
                or (cur_provider == "custom" and isinstance(cur_key, str) and cur_key in known_app_keys)
            )
            if is_app_model:
                model_owned_keys = set(owned_provider_keys)
                if matches_prior or matches_active:
                    model_owned_keys.add(cur_provider)
                matched = _match_app_profile(cur, app_profiles, model_owned_keys)
                if matched is not None:
                    cur["base_url"] = matched["base_url"]
                    cur["api_key"] = matched["api_key"]
                    cur["api_mode"] = matched["api_mode"]
                else:
                    cfg["model"] = initial_model
    gateway_cfg = cfg.get("gateway")
    if not isinstance(gateway_cfg, dict):
        gateway_cfg = {}
        cfg["gateway"] = gateway_cfg
    gateway_cfg.update(managed_workers=False, multiplex_profiles=True)
    webapp_cfg = cfg.get("webapp")
    if not isinstance(webapp_cfg, dict):
        webapp_cfg = {}
        cfg["webapp"] = webapp_cfg
    webapp_cfg["enabled"] = False
    buf = io.StringIO()
    profile_yaml().dump(cfg, buf)
    new_cfg_bytes = buf.getvalue().encode("utf-8")
    target_config_sha256 = hashlib.sha256(new_cfg_bytes).hexdigest()
    retained_providers = _build_retained_providers(managed_providers, owned_entries, app_profiles)
    pending_payload = (
        {
            "plugins": sorted(pending_plugins),
            "pre_config_sha256": pre_config_sha256,
            "target_config_sha256": target_config_sha256,
        }
        if pending_plugins
        else None
    )
    # Two-phase commit so a crash around config.yaml replacement neither orphans prior
    # app-managed providers nor records an upgrade-seeded plugin before config.yaml lands.
    # Step A: pre-write active providers alongside retained prior ownership and pending seeds.
    _save_managed_providers(
        app_profiles,
        confirmed_seeded,
        retained_providers=retained_providers,
        pending_seeded=pending_payload,
    )
    # Step B: atomically replace config.yaml with the exact bytes hashed above.
    _atomic_write_bytes(path, new_cfg_bytes)
    # Step C: finalize the ledger by dropping retained_providers and pending_seeded.
    _save_managed_providers(app_profiles, seeded_plugins)


def connect(gateway, diagnostics):
    start = time.monotonic()
    while time.monotonic() - start < 95:
        if gateway.poll() is not None:
            raise RuntimeError("startup")
        try:
            state = json.loads(STATE.read_text(encoding="utf-8-sig"))
            if state.get("pid") == gateway.pid and state.get("gateway_state") in ("running", "degraded"):
                break
        except (OSError, ValueError):
            pass
        time.sleep(0.3)
    # The gateway reports running before it opens its inbound gate. Slow model
    # discovery can use the full 20 s warm-up. Bound retries by elapsed time,
    # leaving room for broker startup and the Android worker's outer watchdog.
    deadline = time.monotonic() + 45
    delay = 1
    while time.monotonic() < deadline:
        if gateway.poll() is not None:
            raise RuntimeError("stopped")
        broker = sp.Popen(CLI + ["tickets", "--serve"], cwd=USER, stdin=sp.PIPE, stdout=sp.PIPE, stderr=diagnostics)
        try:
            hello = json.loads(broker.stdout.readline(32768))
            if hello.get("type") == "hello" and hello["protocol"] == 1:
                endpoint = hello["endpoint"]
                origin = urlsplit(endpoint["api_origin"])
                if (origin.scheme != "http" or origin.netloc != f"127.0.0.1:{origin.port}"
                        or not origin.port or origin.path not in ("", "/") or origin.query or origin.fragment
                        or Path(endpoint["profile_id"]).resolve() != HOME.resolve()):
                    raise ValueError("endpoint")
                return broker, origin.port
            # Discovery has a five-second deadline even while a phone is warming its
            # tools. Retry only a transient absence or timeout, never an unverifiable peer.
            issue = hello.get("error", {})
            busy = issue.get("code") == "inaccessible" and issue.get("reason_code") == "control_timeout"
            if issue.get("code") not in ("absent", "starting") and not busy:
                raise RuntimeError("broker")
        except BaseException:
            stop(broker, True)
            raise
        stop(broker, True)
        if time.monotonic() + delay >= deadline:
            break
        time.sleep(delay)
        delay = min(4, delay * 2)
    raise RuntimeError("timed out")


def stop(child, is_broker):
    if child is None or child.poll() is not None:
        return
    try:
        if is_broker:
            child.stdin.close()
        else:
            child.send_signal(signal.SIGINT)
        child.wait(6 if is_broker else 18)
    except (OSError, sp.TimeoutExpired):
        if child.poll() is None:
            child.kill()
            child.wait(5)


def ticket(broker, seq, purpose):
    """Only the ticket exchange may be retried. No user operation has been sent yet."""
    for attempt in range(2):
        request_id = 2 * seq + attempt
        broker.stdin.write(json.dumps(dict(id=request_id, purpose=purpose)).encode() + b"\n")
        broker.stdin.flush()
        response = json.loads(broker.stdout.readline(32768))
        if type(response.get("id")) is not int or response["id"] != request_id:
            raise ValueError("mismatched grant")
        if response.get("ok") is False and isinstance(response.get("error"), dict):
            # A well-formed refusal affects this request only. The broker continues
            # to serve requests. Never retry policy refusals or identity changes.
            error = response["error"]
            if (attempt == 0 and error.get("code") == "ticket_unavailable"
                    and error.get("message") == "gateway refused the ticket: TimeoutError"):
                continue
            return None
        token = response.get("ticket")
        if response.get("ok") is not True or not isinstance(token, str) or not re.fullmatch(r"[a-zA-Z0-9_-]{1,4096}", token):
            raise ValueError("invalid grant")
        return token


def main():
    os.umask(0o077)
    HOME.mkdir(mode=0o700, exist_ok=True)
    lock = (USER / ".runtime.lock").open("a")
    fcntl.flock(lock.fileno(), fcntl.LOCK_EX)
    for k in ("LD_PRELOAD", "LD_LIBRARY_PATH", "PROOT_LOADER", "PROOT_TMP_DIR"):
        os.environ.pop(k, None)
    os.environ.update(HOME=str(USER), HERMES_HOME=str(HOME), TMPDIR="/tmp",
                      HERMES_TUI_NO_EARLY_DISABLE="1", HERMES_NONINTERACTIVE="1", HF_HUB_OFFLINE="1",
                      PIP_DISABLE_PIP_VERSION_CHECK="1", HERMES_NO_UPDATE_CHECK="1",
                      HERMES_SKIP_UPDATE_CHECK="1", NO_PROXY="127.0.0.1,localhost,::1")
    configure(json.loads(sys.stdin.readline(262144)))
    gateway = broker = None
    try:
        gateway = sp.Popen(CLI + ["run", "-q"], cwd=USER, stdin=sp.DEVNULL, stdout=sp.DEVNULL, stderr=sp.DEVNULL)
        broker, port = connect(gateway, sp.DEVNULL)
        emit(f"READY {port}")
        for seq, line in enumerate(sys.stdin, 1):
            purpose = line.strip()
            if purpose == "EXIT":
                break
            if purpose not in ("native-http", "interactive") or gateway.poll() is not None:
                raise ValueError("grant")
            token = ticket(broker, seq, purpose)
            emit("GRANT " + token if token else "UNAVAILABLE")
    finally:
        stop(broker, True)
        stop(gateway, False)
        lock.close()


if __name__ == "__main__":
    main()
