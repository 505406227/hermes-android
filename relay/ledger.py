"""One SQLite ledger per independent Hermes notification relay.

All state transitions run under one SQLite write transaction. The server
doesn't receive Dashboard credentials, preview keys, Bot names or user IDs.
"""

import base64
import hashlib
import re
import secrets
import sqlite3
import time
from contextlib import contextmanager
from pathlib import Path

VERSION = 1
LEASE = 30 * 86400
RESULT_LIFETIME = 86400
PROMPT_LIFETIME = 1800
PAGE = 48
ID = re.compile(r"[a-f0-9]{64}")
DEVICE = re.compile(r"[a-f0-9]{32}")
FID = re.compile(r"[A-Za-z0-9_-]{22}")
APP_KEY = re.compile(r"[A-Za-z0-9_-]{32,256}")
SESSION = re.compile(r"[A-Za-z0-9_-][A-Za-z0-9_.:-]{0,255}")
RESULTS = {"reply", "delivery", "turn_error"}
REQUESTS = {"approval", "clarify", "input"}

SCHEMA = """
CREATE TABLE IF NOT EXISTS owners(
    install TEXT PRIMARY KEY, scope TEXT UNIQUE NOT NULL);
CREATE TABLE IF NOT EXISTS invites(
    code TEXT PRIMARY KEY, install TEXT NOT NULL, expires INTEGER NOT NULL,
    used_by TEXT);
CREATE TABLE IF NOT EXISTS devices(
    device TEXT PRIMARY KEY, install TEXT NOT NULL, proof TEXT NOT NULL,
    expires INTEGER NOT NULL, revision INTEGER NOT NULL,
    results_after INTEGER, requests_after INTEGER, fid TEXT,
    wake INTEGER NOT NULL DEFAULT 0, failures INTEGER NOT NULL DEFAULT 0,
    next_try INTEGER NOT NULL DEFAULT 0, revoked INTEGER NOT NULL DEFAULT 0);
CREATE TABLE IF NOT EXISTS events(
    seq INTEGER PRIMARY KEY AUTOINCREMENT, install TEXT NOT NULL,
    event TEXT NOT NULL, logical TEXT NOT NULL, session TEXT NOT NULL, kind TEXT NOT NULL,
    created INTEGER NOT NULL, expires INTEGER NOT NULL,
    winner TEXT, attempt TEXT, posted INTEGER NOT NULL DEFAULT 0,
    consumed INTEGER NOT NULL DEFAULT 0, UNIQUE(install,event));
CREATE INDEX IF NOT EXISTS recent ON events(install,seq);
CREATE INDEX IF NOT EXISTS targets ON devices(install);
CREATE TABLE IF NOT EXISTS seen(
    install TEXT NOT NULL, fingerprint TEXT NOT NULL,
    PRIMARY KEY(install,fingerprint));
CREATE TABLE IF NOT EXISTS local_claims(
    install TEXT NOT NULL, event TEXT NOT NULL,
    PRIMARY KEY(install,event));
CREATE TABLE IF NOT EXISTS bindings(
    install TEXT NOT NULL, event TEXT NOT NULL, stamp TEXT NOT NULL,
    PRIMARY KEY(install,event));
CREATE INDEX IF NOT EXISTS physical_subjects ON bindings(install,stamp);
CREATE TABLE IF NOT EXISTS wake_floor(
    device TEXT PRIMARY KEY, through INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS local_results(
    install TEXT NOT NULL, event TEXT NOT NULL,
    winner TEXT, attempt TEXT, posted INTEGER NOT NULL DEFAULT 0,
    consumed INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(install,event));
"""


class Rejected(Exception):
    """All public errors are fixed tokens. Never echo an invalid request."""

    def __init__(self, status=400, reason="invalid"):
        super().__init__(reason)
        self.status, self.reason = status, reason


def require(condition, status=400, reason="invalid"):
    if not condition:
        raise Rejected(status, reason)


def digest(text):
    return hashlib.sha256(text.encode()).hexdigest()


def subject(row, stamp):
    """Only scoped digests cross this boundary, never a row id, request or text."""
    kind = "result" if row["kind"] in RESULTS else row["kind"]
    return digest("subject:" + kind + "\0" + row["session"] + "\0" + stamp)


def matches(pattern, text):
    return isinstance(text, str) and pattern.fullmatch(text) is not None


def valid_number(value):
    return type(value) is int and 0 <= value < 2**53


def load_event(payload):
    """Accept only the public part of a 2.0.3/2.0.4 connector notification."""
    kind = payload.get("kind")
    if type(kind) is not str or kind not in RESULTS | REQUESTS:
        return None
    meta = payload.get("hermes")
    require(type(meta) is dict)
    session, fingerprint = meta.get("session_id"), meta.get("event_id")
    # No routing by chat key, arbitrary URL, subtitle, message text or title.
    if not matches(SESSION, session) or not matches(ID, fingerprint):
        return None
    sealed = meta.get("sealed")
    if type(sealed) is not dict or sealed.get("v") != 1 or meta.get("private_preview_unavailable"):
        return None
    data = sealed.get("data")
    require(type(data) is str and len(data) <= 4096)
    try:
        raw = base64.b64decode(data, validate=True)
    except (ValueError, TypeError):
        raise Rejected() from None
    require(28 <= len(raw) <= 2048)
    # The connector's event_id omits issued_at and even the turn id for
    # replies. Two successive equal answers can have the same fingerprint.
    # Retry of the same encrypted POST retains its original random envelope.
    delivery = hashlib.sha256(raw).hexdigest()
    logical = digest(f"{kind}\0{session}\0{fingerprint}")
    return kind, session, logical, digest(logical + delivery)


class Ledger:
    def __init__(self, database, clock=time.time):
        self.path = Path(database)
        self.clock = clock
        with self.transaction() as db:
            db.executescript(SCHEMA)

    @contextmanager
    def transaction(self):
        db = sqlite3.connect(self.path, isolation_level=None, timeout=5)
        db.row_factory = sqlite3.Row
        try:
            # FULL persists the grant before it can reach a notification UI.
            db.execute("PRAGMA synchronous=FULL")
            db.execute("PRAGMA secure_delete=ON")
            db.execute("BEGIN IMMEDIATE")
            yield db
            db.commit()
        finally:
            db.close()

    def invite(self, install, scope):
        require(matches(ID, install) and matches(ID, scope))
        code = secrets.token_urlsafe(32)
        now = int(self.clock())
        with self.transaction() as db:
            self.clean(db, now)
            db.execute("INSERT OR IGNORE INTO owners VALUES(?,?)", (install, scope))
            require(
                db.execute("SELECT 1 FROM owners WHERE install=? AND scope=?", (install, scope)).fetchone(),
                409, "owner_conflict",
            )
            db.execute("INSERT INTO invites VALUES(?,?,?,NULL)", (digest(code), install, now + 600))
        return code

    @staticmethod
    def clean(db, now):
        db.execute("DELETE FROM invites WHERE expires<=?", (now,))
        db.execute("DELETE FROM events WHERE expires<=?", (now,))
        db.execute("""DELETE FROM bindings WHERE NOT EXISTS (
                      SELECT 1 FROM events e WHERE e.install=bindings.install AND e.event=bindings.event)""")
        db.execute(
            "UPDATE devices SET fid=NULL,wake=0,revoked=1 WHERE expires<=? AND revoked=0",
            (now,),
        )

    def notify(self, key, body):
        install = digest(key)
        now = int(self.clock())
        with self.transaction() as db:
            require(db.execute("SELECT 1 FROM owners WHERE install=?", (install,)).fetchone(), 401, "unknown")
            self.clean(db, now)
            parsed = load_event(body)
            if not parsed:
                return {"status": "filtered"}
            kind, session, logical, fingerprint = parsed
            inserted = db.execute("INSERT OR IGNORE INTO seen VALUES(?,?)", (install, fingerprint))
            if not inserted.rowcount:
                return {"status": "skipped"}
            ttl = RESULT_LIFETIME if kind in RESULTS else PROMPT_LIFETIME
            seq = db.execute(
                "INSERT INTO events(install,event,logical,session,kind,created,expires) VALUES(?,?,?,?,?,?,?)",
                (install, secrets.token_hex(32), logical, session, kind, now, now + ttl),
            ).lastrowid
            column = "results_after" if kind in RESULTS else "requests_after"
            db.execute(
                f"UPDATE devices SET wake=?,failures=0,next_try=? "
                f"WHERE install=? AND revoked=0 AND {column} IS NOT NULL AND fid IS NOT NULL",
                (seq, now, install),
            )
            return {"status": "queued"}

    @staticmethod
    def retire(db, device):
        db.execute("UPDATE devices SET fid=NULL,wake=0,revoked=1 WHERE device=?", (device,))

    def revoke(self, device):
        require(matches(DEVICE, device))
        with self.transaction() as db:
            self.retire(db, device)

    def summary(self):
        """Operator-only counters for diagnostics, with no identifiers or bodies."""
        now = int(self.clock())
        with self.transaction() as db:
            devices = db.execute(
                "SELECT count(*) AS active,count(fid) AS wake_enabled FROM devices WHERE revoked=0 AND expires>?",
                (now,),
            ).fetchone()
            events = db.execute(
                """SELECT count(*) AS events,count(winner) AS granted,
                          COALESCE(sum(posted),0) AS posted,COALESCE(sum(consumed=1),0) AS acknowledged
                   FROM events WHERE expires>?""",
                (now,),
            ).fetchone()
            return {**dict(devices), **dict(events)}

    @staticmethod
    def threshold(db):
        return db.execute("SELECT COALESCE(MAX(seq),0) FROM events").fetchone()[0]

    @staticmethod
    def enabled(device, event):
        column = "results_after" if event["kind"] in RESULTS else "requests_after"
        after = device[column]
        return after is not None and event["seq"] > after

    def enroll(self, db, now, auth, p):
        code = digest(auth)
        invite = db.execute("SELECT * FROM invites WHERE code=?", (code,)).fetchone()
        device, install, proof = p["device"], p["install"], p["proof"]
        require(matches(ID, proof) and p["revision"] == 1)
        require(invite and invite["install"] == install, 401, "unknown")
        if invite["used_by"]:
            require(invite["used_by"] == device, 409, "used")
            existing = db.execute("SELECT * FROM devices WHERE device=?", (device,)).fetchone()
            require(
                existing and not existing["revoked"] and existing["proof"] == proof
                and existing["revision"] == 1, 409, "used",
            )
            return
        require(not db.execute("SELECT 1 FROM devices WHERE device=?", (device,)).fetchone(), 409, "used")
        require(p["results"] or p["requests"])
        after = self.threshold(db)
        db.execute(
            """INSERT INTO devices(device,install,proof,expires,revision,results_after,requests_after)
               VALUES(?,?,?,?,1,?,?)""",
            (device, install, proof, now + LEASE,
             after if p["results"] else None, after if p["requests"] else None),
        )
        db.execute("UPDATE invites SET used_by=? WHERE code=?", (device, code))

    def sync(self, db, now, device, p):
        fid = p["fid"]
        require(fid is None or matches(FID, fid))
        require(valid_number(p["after"]))
        updates = []
        for flag in ("results", "requests"):
            old = device[flag + "_after"]
            if not p[flag]:
                updates.append(None)
            else:
                updates.append(self.threshold(db) if old is None else old)
        if p["revision"] == device["revision"]:
            require(fid is None or device["fid"] is not None, 409, "invalid_fid")
            require(
                updates == [device["results_after"], device["requests_after"]] and fid == device["fid"],
                409, "stale",
            )
        db.execute(
            """UPDATE devices SET expires=?,revision=?,results_after=?,requests_after=?,fid=?,
               wake=CASE WHEN ? IS NULL THEN 0 ELSE wake END WHERE device=?""",
            (now + LEASE, p["revision"], *updates, fid, fid, device["device"]),
        )
        device = db.execute("SELECT * FROM devices WHERE device=?", (device["device"],)).fetchone()
        rows = db.execute(
            """SELECT e.*, b.stamp AS binding FROM events e
                LEFT JOIN bindings b ON b.install=e.install AND b.event=e.event
                WHERE e.install=? AND e.seq>? ORDER BY e.seq LIMIT ?""",
            (device["install"], p["after"], PAGE + 1),
        ).fetchall()
        events = []
        for event in rows[:PAGE]:
            if not self.enabled(device, event):
                continue
            if event["consumed"]:
                state = "read"
            elif not event["winner"]:
                state = "ready"
            else:
                state = "mine" if event["winner"] == device["device"] else "other"
            events.append({
                "event": event["event"], "seq": event["seq"], "session": event["session"],
                "kind": event["kind"], "expires": event["expires"], "at": event["created"],
                "state": state,
            })
            if p.get("associations") and event["kind"] in ("reply", "delivery"):
                # An opt-in, installation-scoped equality label. No connector
                # fingerprint, preview, plaintext hash or message id on wire.
                events[-1].update(
                    alias=digest("alias:" + event["install"] + ":" + event["logical"]),
                    binding=event["binding"],
                )
        return {"events": events, "after": rows[PAGE - 1]["seq"] if len(rows) > PAGE else 0, "expires": now + LEASE}

    @staticmethod
    def bind(db, row, old, candidates):
        """One connector hint identifies at most one verified current subject.

        Phones resolve each hint newest first. A second device always gets
        the original subject or a refusal. The connector omits turn ids and
        seals request ids. Its ciphertext and preview key are never retained.
        """
        require(type(candidates) is list and len(candidates) <= 48)
        require(all(matches(ID, stamp) for stamp in candidates))
        require(len(candidates) == len(set(candidates)))
        install, event = row["install"], row["event"]
        reply = {"event": event, "stamp": None}
        if row["consumed"]:
            return {**reply, "status": "retired"}
        if old:
            for stamp in candidates:
                if old["stamp"] == subject(row, stamp):
                    return {"event": event, "stamp": stamp, "status": "bound"}
            # A missing history row is not proof of a read or deletion.
            if row["kind"] in RESULTS:
                return {**reply, "status": "deferred"}
            # A complete authoritative current request set excluded this
            # original request. Do not substitute the next request.
        elif row["winner"]:
            # A v1 grant without identity must never be rebound.
            return {**reply, "status": "deferred"}
        elif not candidates and row["kind"] in RESULTS:
            return {**reply, "status": "deferred"}
        else:
            legacy = digest("remote:" + row["logical"])
            if not db.execute(
                "SELECT 1 FROM local_claims WHERE install=? AND event=?", (install, legacy)
            ).fetchone():
                duplicate = False
                for stamp in candidates:
                    key = subject(row, stamp)
                    owner = db.execute(
                        """SELECT e.seq,e.logical FROM bindings b JOIN events e
                           ON b.install=e.install AND b.event=e.event
                           WHERE b.install=? AND b.stamp=?""", (install, key),
                    ).fetchone()
                    claimed = db.execute(
                        "SELECT 1 FROM local_claims WHERE install=? AND event=?", (install, key),
                    ).fetchone()
                    if owner or claimed:
                        if row["kind"] in RESULTS:
                            # A newer envelope cannot walk backwards over
                            # an earlier turn. A single collision with a
                            # different hint does not prove consumption.
                            if not owner:
                                return {**reply, "status": "deferred"}
                            if owner["seq"] < row["seq"]:
                                duplicate = owner["logical"] == row["logical"]
                                break
                        continue
                    db.execute("INSERT INTO bindings VALUES(?,?,?)", (install, event, key))
                    if row["kind"] in REQUESTS:
                        # A repeated hook for the old id must not claim a
                        # different newly pending request.
                        db.execute("INSERT OR IGNORE INTO local_claims VALUES(?,?)", (install, legacy))
                    return {"event": event, "stamp": stamp, "status": "bound"}
                if row["kind"] in RESULTS and not duplicate:
                    return {**reply, "status": "deferred"}
        db.execute("UPDATE events SET consumed=2 WHERE seq=?", (row["seq"],))
        return {**reply, "status": "retired"}

    @staticmethod
    def result(db, device, p):
        """Coordinate an authenticated local group event or failed admission.
        The opaque key, device and receipt are the entire shared record."""
        install = device["install"]
        action, event, attempt = p["action"], p["event"], p["attempt"]
        require(device["results_after"] is not None, 409, "disabled")
        require(matches(ID, event) and matches(DEVICE, attempt))
        require(type(action) is str and action in {"claim", "posted", "read", "status"})
        response = {"event": event, "attempt": attempt, "action": action}
        if action in {"read", "claim"}:
            # Preserve an old one-shot v1 grant. New clients persist an
            # attempt and cannot turn a lost answer into a second winner.
            inserted = db.execute("INSERT OR IGNORE INTO local_claims VALUES(?,?)", (install, event))
            if action == "read":
                db.execute(
                    """INSERT INTO local_results(install,event,consumed) VALUES(?,?,1)
                       ON CONFLICT(install,event) DO UPDATE SET consumed=1""", (install, event)
                )
            elif inserted.rowcount:
                db.execute(
                    "INSERT INTO local_results(install,event,winner,attempt) VALUES(?,?,?,?)",
                    (install, event, device["device"], attempt),
                )
        row = db.execute(
            "SELECT * FROM local_results WHERE install=? AND event=?", (install, event)
        ).fetchone()
        if row and row["consumed"]:
            return {**response, "state": "read"}
        mine = row and row["winner"] == device["device"] and row["attempt"] == attempt
        if action == "posted":
            require(mine, 409, "mismatch")
            db.execute("UPDATE local_results SET posted=1 WHERE install=? AND event=?", (install, event))
            return {**response, "state": "posted"}
        if mine:
            return {**response, "state": "posted" if row["posted"] else "mine"}
        return {**response, "state": "other"}

    def event_op(self, db, op, device, p):
        event = p["event"]
        require(matches(ID, event))
        if op == "result":
            return self.result(db, device, p)
        if op == "local":
            # Group results only exist in the local signed-in inbox. Coordinate
            # their stable key, never forward the discussion or its room id.
            require(device["results_after"] is not None, 409, "disabled")
            granted = db.execute(
                "INSERT OR IGNORE INTO local_claims VALUES(?,?)", (device["install"], event)
            ).rowcount == 1
            return {"event": event, "granted": granted}
        row = db.execute(
            "SELECT * FROM events WHERE install=? AND event=?", (device["install"], event)
        ).fetchone()
        require(row and self.enabled(device, row), 410, "expired")
        bound = db.execute(
            "SELECT stamp FROM bindings WHERE install=? AND event=?", (device["install"], event)
        ).fetchone()
        if op == "bind":
            if "through" in p:
                require(row["kind"] in ("reply", "delivery") and valid_number(p["through"]))
                require(p["through"] >= row["seq"])
                if not bound:
                    # Same write transaction as creation of the binding. A
                    # new signal after the page read invalidates this choice
                    # but cannot revoke an existing, immutable row identity.
                    latest = db.execute(
                        "SELECT max(seq) FROM events WHERE install=? AND session=? AND kind=?",
                        (device["install"], row["session"], row["kind"]),
                    ).fetchone()[0]
                    require(latest == p["through"], 409, "result_changed")
            return self.bind(db, row, bound, p["candidates"])
        if op == "read":
            db.execute("UPDATE events SET consumed=1 WHERE seq=? AND consumed=0", (row["seq"],))
            # Legacy reads before a binding have no row evidence. Keep the
            # exact connector fingerprint suppressed rather than re-arm it.
            key = bound["stamp"] if bound else digest("remote:" + row["logical"])
            db.execute("INSERT OR IGNORE INTO local_claims VALUES(?,?)", (device["install"], key))
            return {"event": event, "status": "read"}
        attempt = p["attempt"]
        require(matches(DEVICE, attempt))
        result = {"event": event, "attempt": attempt}
        if op == "claim":
            # Never infer identity from a new nonce or mutable session
            # counters. A digest refers to a verified row or open request.
            stamp = p["stamp"]
            require(matches(ID, stamp) or (row["kind"] in REQUESTS and stamp is None))
            legacy = digest("remote:" + row["logical"])
            key = subject(row, stamp) if stamp else legacy
            if row["winner"] or row["consumed"]:
                resume = (
                    not row["consumed"] and not row["posted"]
                    and row["winner"] == device["device"] and row["attempt"] == attempt
                    and bound is not None and bound["stamp"] == key
                )
                return {**result, "granted": resume}
            if bound and bound["stamp"] != key:
                return {**result, "granted": False}
            if not bound and stamp and db.execute(
                "SELECT 1 FROM local_claims WHERE install=? AND event=?", (device["install"], legacy)
            ).fetchone():
                db.execute("UPDATE events SET consumed=2 WHERE seq=?", (row["seq"],))
                return {**result, "granted": False}
            fresh = db.execute(
                "INSERT OR IGNORE INTO local_claims VALUES(?,?)", (device["install"], key)
            ).rowcount == 1
            if not fresh:
                db.execute("UPDATE events SET consumed=2 WHERE seq=?", (row["seq"],))
                return {**result, "granted": False}
            if not bound:
                db.execute("INSERT INTO bindings VALUES(?,?,?)", (device["install"], event, key))
            granted = db.execute(
                "UPDATE events SET winner=?,attempt=? WHERE seq=? AND winner IS NULL AND consumed=0",
                (device["device"], attempt, row["seq"]),
            ).rowcount == 1
            return {**result, "granted": granted}
        require(row["winner"] == device["device"] and row["attempt"] == attempt, 409, "mismatch")
        db.execute("UPDATE events SET posted=1 WHERE seq=?", (row["seq"],))
        return {**result, "status": "posted"}

    def apply(self, op, auth, p, firebase=None):
        require(type(p) is dict and matches(APP_KEY, auth))
        if op == "notify":
            return self.notify(auth, p)
        fields = {
            "enroll": {"proof", "results", "requests"},
            "sync": {"results", "requests", "fid", "after"},
            "bind": {"event", "candidates"},
            "claim": {"event", "attempt", "stamp"},
            "posted": {"event", "attempt"},
            "read": {"event"},
            "local": {"event"},
            "result": {"event", "attempt", "action"},
            "retire": set(),
            "firebase": {"package"},
        }
        require(op in fields, 404, "missing")
        if op == "sync" and "associations" in p:
            require(p["associations"] is True)
            fields[op].add("associations")
        if op == "bind" and "through" in p:
            fields[op].add("through")
        base = {"v", "install", "scope", "device", "revision"}
        require(set(p) == base | fields[op])
        require(type(p["v"]) is int and p["v"] == VERSION)
        install, scope, device = p["install"], p["scope"], p["device"]
        require(matches(ID, install) and matches(ID, scope) and matches(DEVICE, device))
        require(valid_number(p["revision"]) and p["revision"] > 0)
        if op in {"enroll", "sync"}:
            require(type(p["results"]) is bool and type(p["requests"]) is bool)
        now = int(self.clock())
        reply = {k: p[k] for k in base}
        reply.update(op=op, now=now)
        with self.transaction() as db:
            self.clean(db, now)
            require(db.execute("SELECT 1 FROM owners WHERE install=? AND scope=?", (install, scope)).fetchone(), 401, "unknown")
            if op == "enroll":
                self.enroll(db, now, auth, p)
                return {**reply, "status": "registered"}
            row = db.execute("SELECT * FROM devices WHERE device=? AND install=?", (device, install)).fetchone()
            require(row and secrets.compare_digest(row["proof"], digest(auth)), 401, "unknown")
            if op == "retire":
                self.retire(db, device)
                return {**reply, "status": "retired"}
            require(not row["revoked"], 403, "revoked")
            require(
                p["revision"] == row["revision"] or (op == "sync" and p["revision"] > row["revision"]),
                409, "stale",
            )
            if op == "sync":
                require(p["fid"] is None or firebase is not None, 409, "firebase_unavailable")
                result = self.sync(db, now, row, p)
            elif op == "firebase":
                require(firebase and p["package"] == firebase["package"], 404, "unconfigured")
                result = {"firebase": firebase}
            else:
                result = self.event_op(db, op, row, p)
            return {**reply, **result}

    def next_wake(self):
        now = int(self.clock())
        with self.transaction() as db:
            self.clean(db, now)
            row = db.execute(
                """SELECT d.* FROM devices d LEFT JOIN wake_floor f ON f.device=d.device
                   WHERE d.revoked=0 AND d.fid IS NOT NULL AND d.next_try<=?
                   AND d.wake>0 AND EXISTS (
                       SELECT 1 FROM events e WHERE e.install=d.install AND e.seq<=d.wake
                       AND e.seq>COALESCE(f.through,0)
                       AND (CASE WHEN e.kind IN ('reply','delivery','turn_error')
                                 THEN d.results_after ELSE d.requests_after END) < e.seq
                       AND e.consumed=0 AND e.winner IS NULL
                   ) ORDER BY d.next_try LIMIT 1""",
                (now,),
            ).fetchone()
            if row:
                db.execute("UPDATE devices SET next_try=? WHERE device=?", (now + 60, row["device"]))
            return row

    def wake_result(self, row, outcome):
        with self.transaction() as db:
            # A late unregistered response must not delete a replacement FID.
            match = "WHERE device=? AND fid=? AND wake=? AND revision=? AND revoked=0"
            args = (row["device"], row["fid"], row["wake"], row["revision"])
            if outcome == "invalid":
                db.execute("UPDATE devices SET wake=0,fid=NULL " + match, args)
            elif outcome == "sent" or row["failures"] >= 4:
                cleared = db.execute("UPDATE devices SET wake=0 " + match, args)
                if cleared.rowcount and outcome == "sent":
                    db.execute("INSERT OR REPLACE INTO wake_floor VALUES(?,?)", (row["device"], row["wake"]))
            else:
                retry = int(self.clock()) + 5 * (2 ** row["failures"])
                db.execute("UPDATE devices SET failures=failures+1,next_try=? " + match, (retry, *args))
