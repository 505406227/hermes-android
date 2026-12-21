"""Connect the phone UI to the same device-code workers and credential store as Hermes Desktop."""

import asyncio
import contextlib
import json
import os
import re
import select
import sys
import time

PROVIDERS = frozenset(("nous", "openai-codex", "minimax-oauth", "xai-oauth"))
MODEL_ID = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9_./:+@~-]{0,191}")


def inventory(provider, selected=None):
    from hermes_cli.models import curated_models_for_provider, pick_silent_default_model, static_catalog

    try:
        values = [entry[0] for entry in curated_models_for_provider(provider)]
    except Exception:
        values = list(static_catalog(provider))
    ids = list(dict.fromkeys(m for m in values if isinstance(m, str) and MODEL_ID.fullmatch(m)))[:600]
    model = selected if selected in ids else pick_silent_default_model(ids, provider)
    return dict(model=model, models=ids)


def device_login(provider, publish, cancelled):
    from hermes_cli.web_routers import oauth

    # The worker owns the PKCE verifier, device secret, exchange, refresh and native save.
    # Only the short human-readable code and the browser link cross the private pipe.
    start = asyncio.run(oauth._start_device_code_flow(provider))
    sid = start["session_id"]
    lifetime = max(1, min(1800, int(start["expires_in"])))
    deadline = time.monotonic() + lifetime
    publish(dict(status="code", code=start["user_code"], link=start["verification_url"], expires=lifetime))
    try:
        while True:
            with oauth._oauth_sessions_lock:
                session = oauth._oauth_sessions.get(sid)
                if not session or session["provider"] != provider or session.get("profile") is not None:
                    return dict(status="cancelled")
                status = session["status"]
                if status != "pending":
                    if status != "approved":
                        # Hermes 1.0.8 reports an expired Nous device code as error + timeout.
                        if provider == "nous" and status == "error" and session.get("reason") == "timeout":
                            return dict(status="expired")
                        return dict(status=status if status in ("expired", "denied", "cancelled") else "error")
                    selected = session.get("model")
                    break
                if cancelled() or time.monotonic() >= deadline:
                    session["cancelled"] = True
                    return dict(status="expired" if time.monotonic() >= deadline else "cancelled")
            time.sleep(0.25)
        return dict(status="approved", **inventory(provider, selected))
    finally:
        oauth._drop_oauth_session(sid)


def execute(request, publish, cancelled):
    provider = request["provider"]
    if provider not in PROVIDERS:
        raise ValueError("provider")
    action = request["action"]
    if action == "login":
        return device_login(provider, publish, cancelled)
    if action == "models":
        return dict(status="models", **inventory(provider))
    if action == "forget":
        from hermes_cli.auth import clear_provider_auth
        clear_provider_auth(provider)
        return dict(status="removed")
    raise ValueError("action")


def main():
    os.umask(0o077)
    for name in ("LD_PRELOAD", "LD_LIBRARY_PATH", "PROOT_LOADER", "PROOT_TMP_DIR"):
        os.environ.pop(name, None)
    os.environ.update(HOME="/home/phone", HERMES_HOME="/home/phone/.hermes", TMPDIR="/tmp",
                      HERMES_NONINTERACTIVE="1", HERMES_SKIP_UPDATE_CHECK="1", HF_HUB_OFFLINE="1")
    os.makedirs(os.environ["HERMES_HOME"], mode=0o700, exist_ok=True)
    sys.path[:0] = ["/app", "/deps"]
    channel = sys.stdout

    def publish(data):
        print(json.dumps(data, separators=(",", ":")), file=channel, flush=True)

    with contextlib.redirect_stdout(sys.stderr):
        try:
            command = json.loads(sys.stdin.readline(1024))
            result = execute(command, publish, lambda: bool(select.select([sys.stdin], [], [], 0)[0]))
        except Exception:
            result = dict(status="error")
        publish(result)


if __name__ == "__main__":
    main()
