"""Bridge Android's private pipes to the two documented Hermes gateway commands."""
import fcntl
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
    path = HOME / "config.yaml"
    if path.exists():
        cfg = profile_yaml().load(path.read_text(encoding="utf-8"))
        if not isinstance(cfg, dict):
            raise ValueError("config")
    else:
        # Leave tools.tool_search and auxiliary.title_generation at Hermes's native defaults.
        cfg = dict(
            platform_toolsets=dict(cli=["todo", "memory", "session_search"]),
            terminal=dict(cwd=str(USER)),
        )
    plugins = cfg.setdefault("plugins", {}).setdefault("enabled", [])
    if "phone_documents" not in plugins:
        plugins.append("phone_documents")
    toolsets = cfg.setdefault("platform_toolsets", {}).setdefault("cli", [])
    for item in ("phone_documents", "skills", "computer_use"):
        if item not in toolsets:
            toolsets.append(item)
    roots = cfg.setdefault("skills", {}).setdefault("external_dirs", [])
    if "/app/skills" not in roots:
        roots.append("/app/skills")
    login = data.get("login")
    if login is not None:
        from phone_accounts import PROVIDERS
        if login not in PROVIDERS:
            raise ValueError("provider")
        # Hermes selects the native provider adapter and owns token refresh. No relay credential
        # or previous custom endpoint may override the provider's actual transport.
        model = dict(default=name, provider=login)
    else:
        api_mode = resolve_api_mode(data.get("api_mode"))
        model = dict(default=name, provider="custom", base_url=f"http://127.0.0.1:{port}/v1",
                     api_key=grant, api_mode=api_mode)
    cfg.update(
        custom_providers=service_profiles(data),
        model=model,
        gateway=dict(managed_workers=False, multiplex_profiles=True),
        webapp=dict(enabled=False),
    )
    tmp = path.with_suffix(".partial")
    with tmp.open("w", encoding="utf-8") as output:
        profile_yaml().dump(cfg, output)
    tmp.replace(path)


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
