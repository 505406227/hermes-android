"""Bridge Android's private pipes to the two documented Hermes 1.0.4 gateway commands."""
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
sys.path.insert(0, "/deps")


def emit(line):
    print(line, flush=True)


def configure(data):
    # The provider key never enters this process. The local relay grant expires with this boot.
    port, grant, name = data["port"], data["grant"], data["model"]
    if not isinstance(port, int) or not 0 < port < 65536 or not re.fullmatch("[a-f0-9]{64}", grant):
        raise ValueError("relay")
    if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_./:+@~-]{0,191}", name):
        raise ValueError("model")
    zone = str(data.get("zone", "UTC"))
    os.environ["TZ"] = zone if re.fullmatch("[a-zA-Z0-9+_/-]+", zone) and not zone.startswith("/") else "UTC"
    time.tzset()
    path = HOME / "config.yaml"
    if path.exists():
        from ruamel.yaml import YAML
        cfg = YAML(typ="safe").load(path.read_text(encoding="utf-8"))
        if not isinstance(cfg, dict):
            raise ValueError("config")
    else:
        cfg = dict(
            agent=dict(max_turns=12),
            auxiliary=dict(title_generation=dict(model_upgrade_enabled=False)),
            platform_toolsets=dict(cli=["todo", "memory", "session_search"]),
            tools=dict(tool_search=dict(enabled="off")),
            terminal=dict(cwd=str(USER)),
        )
    cfg.update(
        model=dict(default=name, provider="custom", base_url=f"http://127.0.0.1:{port}/v1",
                   api_key=grant, api_mode="chat_completions"),
        gateway=dict(managed_workers=False, multiplex_profiles=True),
        webapp=dict(enabled=False),
    )
    tmp = path.with_suffix(".partial")
    tmp.write_text(json.dumps(cfg, ensure_ascii=False), encoding="utf-8")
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
    for delay in (0, 1, 2, 4):
        time.sleep(delay)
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
            if hello.get("error", {}).get("code") not in ("absent", "starting"):
                raise RuntimeError("broker")
        except BaseException:
            stop(broker, True)
            raise
        stop(broker, True)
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
    configure(json.loads(sys.stdin.readline(8192)))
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
            broker.stdin.write(json.dumps(dict(id=seq, purpose=purpose)).encode() + b"\n")
            broker.stdin.flush()
            response = json.loads(broker.stdout.readline(32768))
            if (response.get("ok") is not True or response.get("id") != seq or
                    not re.fullmatch(r"[a-zA-Z0-9_-]{1,4096}", response["ticket"])):
                raise ValueError("no grant")
            emit("GRANT " + response["ticket"])
    finally:
        stop(broker, True)
        stop(gateway, False)
        lock.close()


if __name__ == "__main__":
    main()
