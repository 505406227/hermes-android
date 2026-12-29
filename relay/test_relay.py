"""Synthetic test cases. No credentials or calls to FCM or a real Dashboard."""

import base64
import concurrent.futures
import functools
import json
import secrets
import socket
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from pathlib import Path
from types import SimpleNamespace
from wsgiref.simple_server import make_server

from ledger import LEASE, PAGE, Ledger, Rejected, digest
from server import App, BoundedThreadingWSGIServer, Firebase, Quiet, deliver, device_wake_body, wake_body


def activity_snapshot(
    source="550e8400-e29b-41d4-a716-446655440000",
    profile_key="0123456789abcdef",
    seq=1,
    ttl_seconds=300,
    agents=None,
):
    return {
        "v": 1,
        "source": source,
        "profile_key": profile_key,
        "seq": seq,
        "ttl_seconds": ttl_seconds,
        "agents": agents
        if agents is not None
        else [
            {
                "session_key": "sess-1",
                "profile_key": profile_key,
                "started_at": 1_800_000_000,
                "tool_calls": 3,
                "attention": False,
                "status": "thinking",
            }
        ],
    }


def envelope(kind="reply", ref="reply-one", session="session-A"):
    return {
        "title": "never-persist-this-title",
        "body": "never-persist-this-body",
        "kind": kind,
        "hermes": {
            "event_id": digest(ref),
            "session_id": session,
            "source": "desktop",
            "desktop_active": True,
            "sealed": {"v": 1, "data": base64.b64encode(secrets.token_bytes(100)).decode()},
        },
    }


class RelayTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name) / "test.sqlite"
        self.now = 1_800_000_000
        self.ledger = Ledger(self.path, lambda: self.now)
        self.install_key = secrets.token_urlsafe(32)
        self.install = digest(self.install_key)
        self.scope = digest("synthetic-A")
        self.firebase = {"package": "app.hermes.android.debug"}
        self.a = self.enroll()
        self.b = self.enroll()

    def enroll(self, *, key=None, scope=None, results=True, requests=True):
        install = digest(key or self.install_key)
        owner = scope or self.scope
        code = self.ledger.invite(install, owner)
        token = secrets.token_urlsafe(32)
        device = {
            "v": 1, "install": install, "scope": owner,
            "device": secrets.token_hex(16), "revision": 1,
        }
        enrollment = dict(device, proof=digest(token), results=results, requests=requests)
        self.assertEqual(self.ledger.apply("enroll", code, enrollment)["status"], "registered")
        return SimpleNamespace(
            identity=device, code=code, token=token, enrollment=enrollment,
            results=results, requests=requests, fid=None,
        )

    def send(self, phone, op, **fields):
        return self.ledger.apply(op, phone.token, dict(phone.identity, **fields), self.firebase)

    def sync(self, phone, after=0):
        return self.send(phone, "sync", results=phone.results, requests=phone.requests, fid=phone.fid, after=after)

    def revise(self, phone, **fields):
        phone.identity["revision"] += 1
        for key, value in fields.items():
            setattr(phone, key, value)
        return self.sync(phone)

    def notify(self, payload=None, key=None):
        return self.ledger.apply("notify", key or self.install_key, payload or envelope())["status"]

    def claim(self, phone, event, attempt=None, stamp=None):
        return self.send(
            phone, "claim", event=event["event"], attempt=attempt or secrets.token_hex(16), stamp=stamp,
        )["granted"]

    def bind(self, phone, event, *candidates):
        return self.send(phone, "bind", event=event["event"], candidates=list(candidates))

    def test_overlapping_approvals_are_bound_to_exact_outstanding_ids_only(self):
        a, b = digest("approval:1"), digest("approval:2")
        self.notify(envelope("approval", "id:1"))
        old, = self.sync(self.a)["events"]
        self.assertEqual(self.bind(self.a, old, a)["stamp"], a)
        self.assertTrue(self.claim(self.a, old, stamp=a))
        self.notify(envelope("approval", "id:2"))
        current = self.sync(self.b)["events"][-1]
        self.assertEqual(self.bind(self.b, current, b)["stamp"], b)
        self.assertEqual(self.bind(self.b, old, b)["status"], "retired")
        self.assertEqual(self.sync(self.a)["events"][0]["state"], "read")
        self.assertFalse(self.claim(self.a, current, stamp=a))
        self.assertTrue(self.claim(self.b, current, stamp=b))
        self.assertFalse(self.claim(self.a, current, stamp=b))
        self.notify(envelope("approval", "id:1"))
        duplicate = self.sync(self.a)["events"][-1]
        self.assertEqual(self.bind(self.a, duplicate, digest("approval:3"))["status"], "retired")

    def test_two_prompts_seen_for_the_first_time_offline_have_one_actual_pending_id(self):
        self.notify(envelope("approval", "resolved"))
        self.notify(envelope("approval", "pending"))
        old, current = self.sync(self.a)["events"]
        stamp = digest("pending")
        self.assertEqual(self.bind(self.a, current, stamp)["stamp"], stamp)
        self.assertEqual(self.bind(self.b, old, stamp)["status"], "retired")
        self.assertEqual(self.bind(self.a, current)["status"], "retired")
        self.assertFalse(self.claim(self.a, current, stamp=stamp))

    def test_offline_equal_replies_and_seen_before_claim_use_physical_rows(self):
        first, second = digest("sessionA/row:101"), digest("sessionA/row:104")
        self.notify(envelope())
        self.notify(envelope())
        old, newer = self.sync(self.b)["events"]
        self.assertEqual(self.bind(self.a, newer, second, first)["stamp"], second)
        self.assertEqual(self.bind(self.b, old, second, first)["stamp"], first)
        self.assertEqual(self.bind(self.a, old, second)["status"], "deferred")
        self.assertFalse(self.claim(self.a, old, stamp=second))
        self.send(self.b, "read", event=old["event"])
        self.assertFalse(self.claim(self.a, old, stamp=first))
        self.assertTrue(self.claim(self.a, newer, stamp=second))
        for report in (first, second):
            self.notify(envelope())
            extra = self.sync(self.b)["events"][-1]
            self.assertEqual(self.bind(self.b, extra, report)["status"], "retired")
            self.assertFalse(self.claim(self.b, extra, stamp=report))
        self.notify(envelope())
        third = self.sync(self.b)["events"][-1]
        self.assertEqual(self.bind(self.a, third, digest("sessionA/row:106"))["status"], "bound")
        self.assertTrue(self.claim(self.b, third, stamp=digest("sessionA/row:106")))

    def test_binding_refuses_unscoped_or_malformed_data_and_keeps_sessions_separate(self):
        self.notify(envelope())
        self.notify(envelope(session="session-B"))
        a, b = self.sync(self.a)["events"]
        stamp = digest("1")
        for invalid in ([stamp, stamp], ["clear text"], [3], [None], [digest(str(i)) for i in range(49)]):
            with self.assertRaises(Rejected):
                self.bind(self.b, a, *invalid)
        for e in a, b:
            self.assertEqual(self.bind(self.a, e)["status"], "deferred")
            self.assertEqual(self.bind(self.a, e, stamp)["status"], "bound")
            self.assertTrue(self.claim(self.a, e, stamp=stamp))

    def ordered(self, phone, after=0):
        return self.send(
            phone, "sync", results=phone.results, requests=phone.requests,
            fid=phone.fid, after=after, associations=True,
        )["events"]

    def test_queue_delay_cannot_turn_a_different_result_into_a_read(self):
        self.notify(envelope("reply", "first"))
        self.notify(envelope("reply", "second"))
        first, second = self.ordered(self.a)
        self.assertEqual(first["at"], second["at"])
        self.assertNotEqual(first["alias"], second["alias"])
        self.assertIsNone(first["binding"])
        earlier, latest = digest("row:31"), digest("row:32")
        self.assertEqual(self.bind(self.a, second, latest)["stamp"], latest)
        self.assertTrue(self.claim(self.a, second, stamp=latest))
        self.assertEqual(self.bind(self.b, first, latest)["status"], "deferred")
        retry, assigned = self.ordered(self.b)
        self.assertEqual(retry["state"], "ready")
        self.assertEqual(assigned["state"], "other")
        self.assertEqual(assigned["binding"], digest("subject:result\0session-A\0" + latest))
        self.assertEqual(self.bind(self.b, first, earlier)["stamp"], earlier)
        self.assertTrue(self.claim(self.b, first, stamp=earlier))
        self.assertEqual(self.ledger.summary()["granted"], 2)
        self.assertEqual(self.ledger.summary()["acknowledged"], 0)
        self.assertNotIn("alias", self.sync(self.a)["events"][0])

    def test_a_new_post_during_dashboard_review_rejects_a_stale_binding_not_the_next_session(self):
        self.notify(envelope())
        old, = self.ordered(self.a)
        seen = old["seq"]
        self.now += 2
        self.notify(envelope("reply", "second"))
        first, second = self.ordered(self.b)
        offered = digest("row:132")
        with self.assertRaises(Rejected) as rejection:
            self.send(self.a, "bind", event=first["event"], candidates=[offered], through=seen)
        self.assertEqual((rejection.exception.status, rejection.exception.reason), (409, "result_changed"))
        self.assertTrue(all(not row["binding"] and row["state"] == "ready" for row in self.ordered(self.a)))
        self.notify(envelope("reply", "other", "session-B"))
        self.notify(envelope("approval", "unrelated"))
        through = second["seq"]
        for invalid in (0, True, "1", -1, None):
            with self.assertRaises(Rejected):
                self.send(self.a, "bind", event=second["event"], candidates=[offered], through=invalid)
        for row, key in ((second, offered), (first, digest("row:131"))):
            request = dict(event=row["event"], candidates=[key], through=through)
            self.assertEqual(self.send(self.b, "bind", **request)["stamp"], key)
        self.notify(envelope("reply", "third"))
        existing = self.send(self.a, "bind", event=second["event"], candidates=[offered], through=through)
        self.assertEqual(existing["stamp"], offered)
        self.assertEqual(self.ledger.summary()["acknowledged"], 0)

    def test_reencryption_does_not_walk_back_to_a_different_older_answer(self):
        self.notify(envelope())
        first, = self.ordered(self.a)
        self.assertNotEqual(first["alias"], digest("reply-one"))
        stamp = digest("row:32")
        self.assertEqual(self.bind(self.a, first, stamp)["stamp"], stamp)
        self.send(self.b, "read", event=first["event"])
        self.now += 8
        self.notify(envelope())
        self.notify(envelope("reply", "another"))
        _, duplicate, next_turn = self.ordered(self.a)
        self.assertEqual(first["alias"], duplicate["alias"])
        self.assertEqual(self.bind(self.a, duplicate, stamp, digest("row:31"))["status"], "retired")
        self.assertEqual(self.bind(self.a, next_turn, stamp, digest("row:31"))["status"], "deferred")
        self.assertEqual(self.ordered(self.b)[-1]["state"], "ready")
        self.assertEqual(self.bind(self.b, next_turn, digest("row:33"))["status"], "bound")

    def test_association_labels_are_opt_in_scoped_and_withdrawn_with_access(self):
        self.notify(envelope())
        self.notify(envelope("approval"))
        a, prompt = self.ordered(self.a)
        self.assertNotIn("alias", prompt)
        self.assertNotIn("binding", prompt)
        other_key = secrets.token_urlsafe(32)
        other = self.enroll(key=other_key, scope=digest("other"))
        self.notify(envelope(), key=other_key)
        self.assertNotEqual(self.ordered(other)[0]["alias"], a["alias"])
        self.revise(self.a, results=False)
        self.assertEqual(self.ordered(self.a), [prompt])
        self.revise(self.a, results=True)
        self.assertEqual(self.ordered(self.a), [prompt])
        for value in (0, 1, False, None, "true"):
            with self.assertRaises(Rejected):
                self.send(self.b, "sync", results=True, requests=True, fid=None, after=0, associations=value)

    def test_two_real_connections_race_and_lost_grant_or_receipt_never_rearms_a_notice(self):
        payload = envelope()
        self.assertEqual(self.notify(payload), "queued")
        self.assertEqual(self.notify(payload), "skipped")
        event, = self.sync(self.a)["events"]
        self.assertEqual(self.sync(self.b)["events"], [event])
        gate = threading.Barrier(2)
        attempt = secrets.token_hex(16)

        def compete(phone):
            gate.wait(timeout=5)
            return self.claim(phone, event, attempt, digest("revision 1"))

        with concurrent.futures.ThreadPoolExecutor(2) as pool:
            won = list(pool.map(compete, (self.a, self.b)))
        self.assertEqual(sum(won), 1)
        winner, loser = (self.a, self.b) if won[0] else (self.b, self.a)
        self.ledger = Ledger(self.path, lambda: self.now)
        self.now += 900
        self.assertTrue(self.claim(winner, event, attempt, digest("revision 1")))
        self.assertFalse(self.claim(winner, event, secrets.token_hex(16), digest("revision 1")))
        self.assertFalse(self.claim(winner, event, attempt, digest("different subject")))
        self.assertFalse(self.claim(loser, event, attempt, digest("revision 1")))
        with self.assertRaises(Rejected):
            self.send(loser, "posted", event=event["event"], attempt=attempt)
        with self.assertRaises(Rejected):
            self.send(winner, "posted", event=event["event"], attempt=secrets.token_hex(16))
        for _ in range(2):
            reply = self.send(winner, "posted", event=event["event"], attempt=attempt)
            self.assertEqual(reply["status"], "posted")
        self.assertEqual(self.sync(winner)["events"][0]["state"], "mine")
        self.assertFalse(self.claim(winner, event, attempt, digest("revision 1")))
        self.assertEqual(self.sync(loser)["events"][0]["state"], "other")
        self.assertEqual(
            self.ledger.summary(),
            {"active": 2, "wake_enabled": 0, "events": 1, "granted": 1, "posted": 1, "acknowledged": 0},
        )

    def test_read_is_an_exact_snapshot_and_an_unseen_later_result_can_still_win(self):
        self.notify(envelope())
        old, = self.sync(self.b)["events"]
        self.notify(envelope("approval", "prompt"))
        for _ in range(2):
            self.send(self.b, "read", event=old["event"])
        archived, newer = self.sync(self.a)["events"]
        self.assertEqual(archived["state"], "read")
        self.assertFalse(self.claim(self.a, archived, stamp=digest("revision")))
        self.assertTrue(self.claim(self.a, newer))
        self.assertEqual(self.sync(self.b)["events"][1]["state"], "other")

    def test_reencrypted_replay_is_suppressed_but_a_real_later_matching_reply_is_not(self):
        for _ in range(3):
            self.notify(envelope("reply", "same output"))
        for _ in range(2):
            self.notify(envelope("clarify", "same request"))
        events = self.sync(self.b)["events"]
        self.assertTrue(self.claim(self.a, events[0], stamp=digest("2:1000")))
        self.assertFalse(self.claim(self.b, events[1], stamp=digest("2:1000")))
        self.assertTrue(self.claim(self.b, events[2], stamp=digest("4:1010")))
        self.assertTrue(self.claim(self.a, events[3]))
        self.assertFalse(self.claim(self.b, events[4]))
        self.assertEqual(self.ledger.summary()["acknowledged"], 0)

    def test_acknowledged_request_cannot_be_rearmed_by_fresh_encryption(self):
        self.notify(envelope("approval", "first request"))
        first, = self.sync(self.b)["events"]
        self.send(self.b, "read", event=first["event"])
        self.notify(envelope("approval", "first request"))
        self.notify(envelope("approval", "new request"))
        _, duplicate, later = self.sync(self.a)["events"]
        self.assertFalse(self.claim(self.a, duplicate))
        self.assertTrue(self.claim(self.a, later))
        self.assertEqual(self.ledger.summary()["acknowledged"], 1)

    def test_read_before_a_grant_does_not_rearm_the_same_unbound_reply(self):
        self.notify(envelope())
        first, = self.sync(self.a)["events"]
        self.send(self.a, "read", event=first["event"])
        self.notify(envelope())
        self.assertFalse(self.claim(self.b, self.sync(self.b)["events"][-1], stamp=digest("row:7")))

    def test_a_later_claimed_approval_does_not_hide_an_earlier_wake_for_a_reply(self):
        self.revise(self.a, fid="A" * 22)
        self.revise(self.b, results=False)
        self.notify(envelope())
        self.notify(envelope("approval", "prompt A"))
        prompt, = self.sync(self.b)["events"]
        self.assertTrue(self.claim(self.b, prompt))
        self.now += 180
        old = self.ledger.next_wake()
        self.assertEqual(old["fid"], self.a.fid)
        self.ledger.wake_result(old, "sent")
        self.notify(envelope("approval", "prompt B"))
        self.assertTrue(self.claim(self.b, self.sync(self.b)["events"][-1]))
        self.assertIsNone(self.ledger.next_wake())

    def test_unregistered_installation_can_return_to_pull_without_reenrollment(self):
        self.revise(self.a, fid="A" * 22)
        self.notify()
        old = self.ledger.next_wake()
        self.ledger.wake_result(old, "invalid")
        with self.assertRaisesRegex(Rejected, "invalid_fid"):
            self.sync(self.a)
        event, = self.revise(self.a, fid=None)["events"]
        self.assertTrue(self.claim(self.a, event, stamp=digest("version")))
        self.assertEqual(self.ledger.summary()["wake_enabled"], 0)

    def test_disabled_or_offline_phone_does_not_steal_first_delivery(self):
        self.revise(self.a, results=False, requests=False)
        self.notify()
        self.notify(envelope("clarify", "question"))
        self.assertEqual(self.sync(self.a)["events"], [])
        self.now += 150
        completed, prompt = self.sync(self.b)["events"]
        self.assertTrue(self.claim(self.b, completed, stamp=digest("result")))
        self.assertTrue(self.claim(self.b, prompt))
        self.assertEqual(self.revise(self.a, results=True, requests=True)["events"], [])
        third = self.enroll()
        self.assertEqual(self.sync(third)["events"], [])
        self.notify(envelope("input", "new"))
        self.assertEqual([e["kind"] for e in self.sync(self.a)["events"]], ["input"])

    def test_invites_expire_and_are_scoped_and_cannot_replace_an_existing_device(self):
        self.assertEqual(self.ledger.apply("enroll", self.a.code, self.a.enrollment)["status"], "registered")
        for fields in [
            {"device": secrets.token_hex(16)}, {"proof": digest("replacement")},
            {"scope": digest("other")}, {"install": digest("replacement")},
        ]:
            with self.assertRaises(Rejected):
                self.ledger.apply("enroll", self.a.code, {**self.a.enrollment, **fields})
        with self.assertRaises(Rejected):
            self.ledger.invite(self.install, digest("wrong owner"))
        with self.assertRaises(Rejected):
            self.ledger.invite(digest("unknown"), self.scope)
        self.now += 601
        with self.assertRaises(Rejected):
            self.ledger.apply("enroll", self.a.code, self.a.enrollment)
        self.now += LEASE
        with self.assertRaises(Rejected):
            self.sync(self.a)

    def test_bot_isolation_revocation_and_stale_update(self):
        key = secrets.token_urlsafe(32)
        other = self.enroll(key=key, scope=digest("Bot-B"))
        self.notify(envelope())
        event, = self.sync(self.a)["events"]
        self.assertEqual([], self.sync(other)["events"])
        with self.assertRaises(Rejected):
            self.claim(other, event, stamp=digest("not mine"))
        with self.assertRaises(Rejected):
            self.send(self.a, "read", event=event["event"], scope=digest("Bot-B"))
        self.revise(self.a, fid="A" * 22)
        with self.assertRaises(Rejected):
            self.send(self.a, "sync", results=True, requests=False, fid=None, after=0, revision=1)
        for _ in range(2):
            self.assertEqual(self.send(self.a, "retire", revision=1)["status"], "retired")
        with self.assertRaises(Rejected):
            self.revise(self.a, fid="B" * 22)
        with self.assertRaises(Rejected):
            self.claim(self.a, event, stamp=digest("late"))
        self.assertTrue(self.claim(self.b, event, stamp=digest("original")))
        self.ledger.revoke(self.b.identity["device"])
        with self.assertRaises(Rejected):
            self.sync(self.b)

    def test_local_group_conversation_uses_a_stable_per_owner_key_only(self):
        event = digest("local-test")
        self.assertTrue(self.send(self.b, "local", event=event)["granted"])
        self.assertFalse(self.send(self.a, "local", event=event)["granted"])
        third = self.enroll(key=secrets.token_urlsafe(32), scope=digest("Bot-B"))
        self.assertTrue(self.send(third, "local", event=event)["granted"])

    def test_group_and_failed_admission_resume_before_post_and_ack_on_another_device(self):
        for kind in ("group", "failed"):
            event, token, other = digest(kind), secrets.token_hex(16), secrets.token_hex(16)

            def act(phone, attempt, action):
                reply = self.send(phone, "result", event=event, attempt=attempt, action=action)
                self.assertEqual((reply["attempt"], reply["event"], reply["action"]), (attempt, event, action))
                return reply["state"]

            self.assertEqual(act(self.a, token, "claim"), "mine")
            self.ledger = Ledger(self.path, lambda: self.now)
            self.assertEqual(act(self.a, token, "claim"), "mine")
            self.assertEqual(act(self.a, other, "claim"), "other")
            self.assertEqual(act(self.b, token, "claim"), "other")
            with self.assertRaises(Rejected):
                act(self.b, other, "posted")
            self.assertEqual(act(self.a, token, "posted"), "posted")
            self.assertEqual(act(self.a, token, "claim"), "posted")
            self.assertEqual(act(self.b, other, "read"), "read")
            self.assertEqual(act(self.a, token, "status"), "read")
            self.assertEqual(act(self.a, token, "posted"), "read")
            self.assertFalse(self.send(self.a, "local", event=event)["granted"])

    def test_local_result_read_before_claim_and_flag_restrictions(self):
        args = {"event": digest("local turn"), "attempt": secrets.token_hex(16)}
        self.assertEqual(self.send(self.a, "result", **args, action="read")["state"], "read")
        self.assertEqual(self.send(self.b, "result", **args, action="claim")["state"], "read")
        self.revise(self.b, results=False)
        with self.assertRaises(Rejected):
            self.send(self.b, "result", **args, action="status")

    def test_no_unprotected_or_unroutable_message_and_no_preview_key_or_credential_on_disk(self):
        payload = envelope()
        self.notify(payload)
        for kind in ("secret", "sudo", "system", "garbage"):
            self.assertEqual(self.notify(envelope(kind)), "filtered")
        for session in ("", "../escape", "bot/user", "line\nfeed"):
            self.assertEqual(self.notify(envelope(session=session)), "filtered")
        for field in ("event_id", "sealed", "session_id"):
            missing = envelope()
            del missing["hermes"][field]
            self.assertEqual(self.notify(missing), "filtered")
        self.assertEqual(len(self.sync(self.a)["events"]), 1)
        contents = self.path.read_bytes()
        for private in [
            self.install_key, self.a.token, self.b.code, payload["body"], payload["title"],
            payload["hermes"]["sealed"]["data"], payload["hermes"]["event_id"],
        ]:
            self.assertNotIn(private.encode(), contents)
        self.now += 86401
        self.assertEqual(self.sync(self.a)["events"], [])
        self.assertEqual(self.notify(payload), "skipped")

    def test_pagination_is_stable_with_new_arrivals_and_rejects_expired_requests(self):
        for i in range(PAGE + 1):
            self.notify(envelope("approval", str(i)))
        first = self.sync(self.a)
        self.notify(envelope("reply", "late"))
        second = self.sync(self.a, first["after"])
        self.assertEqual(len(first["events"]), PAGE)
        self.assertEqual(len(second["events"]), 2)
        self.assertEqual(second["after"], 0)
        self.now += 1801
        with self.assertRaises(Rejected):
            self.claim(self.a, first["events"][0])
        self.assertEqual(self.sync(self.b)["events"][0]["kind"], "reply")

    def test_fid_rotation_and_late_or_failed_wakes_never_retire_the_replacement(self):
        self.revise(self.a, fid="A" * 22)
        self.notify(envelope("approval", "before rotation"))
        old = self.ledger.next_wake()
        self.revise(self.a, fid="B" * 22)
        self.notify(envelope("approval", "after rotation"))
        self.ledger.wake_result(old, "invalid")
        attempts = []

        def fake(fid):
            attempts.append(fid)
            return "retry" if len(attempts) == 1 else "sent"

        sender = SimpleNamespace(send=fake)
        self.assertTrue(deliver(self.ledger, sender))
        self.assertFalse(deliver(self.ledger, sender))
        self.now += 6
        self.assertTrue(deliver(self.ledger, sender))
        self.assertFalse(deliver(self.ledger, sender))
        self.assertEqual(attempts, ["B" * 22] * 2)
        self.notify()
        self.send(self.a, "retire")
        self.assertFalse(deliver(self.ledger, sender))
        self.assertEqual(self.sync(self.b)["events"][2]["state"], "ready")

    def test_data_only_wake_and_explicit_fcm_error_handling_without_external_network(self):
        sender = Firebase.__new__(Firebase)
        sender.url = "https://test.invalid"
        fid = "x" * 22
        for status, body, expected in [
            (200, {"name": "accepted"}, "sent"),
            (200, {"error": {}}, "retry"),
            (404, {"error": {}}, "retry"),
            (404, {"error": {"details": [{"@type": "type.googleapis.com/google.firebase.fcm.v1.FcmError",
                                          "errorCode": "UNREGISTERED"}]}}, "invalid"),
        ]:
            def post(url, json, allow_redirects, timeout):
                self.assertFalse(allow_redirects)
                self.assertEqual(url, sender.url)
                self.assertEqual(json, wake_body(fid))
                self.assertEqual(set(json["message"]), {"fid", "data", "android"})
                self.assertEqual(json["message"]["data"], {"hermes_sync": "1"})
                return SimpleNamespace(status_code=status, json=lambda: body)

            sender.http = SimpleNamespace(post=post)
            self.assertEqual(sender.send(fid), expected)

    def test_real_loopback_http_accepts_connector_wire_format_and_rejects_ambiguous_fields(self):
        server = make_server("127.0.0.1", 0, App(self.ledger), handler_class=Quiet)
        thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
        thread.start()
        try:
            base = f"http://127.0.0.1:{server.server_port}"
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

            def post(path, data, token):
                # A server that rejects the headers before reading a body
                # may reset TCP with unread bytes on Windows. Exercise that
                # exact early refusal without sending the prohibited body.
                headers = {"Content-Type": "application/json", "Authorization": "Bearer " + token}
                if len(data) > 16384 or path == "/v1/other":
                    headers["Content-Length"] = str(len(data))
                    data = b""
                request = urllib.request.Request(
                    base + path, data=data,
                    headers=headers,
                )
                with opener.open(request, timeout=2) as response:
                    self.assertEqual(response.headers["Cache-Control"], "no-store")
                    return json.loads(response.read())

            self.assertEqual(post("/notify", json.dumps(envelope()).encode(), self.install_key)["status"], "queued")
            body = json.dumps(dict(self.a.identity, results=True, requests=True, after=0, fid=None)).encode()
            item, = post("/v1/sync", body, self.a.token)["events"]
            self.assertEqual(item["session"], "session-A")
            for path, data, key, code in [
                ("/notify", b'{"kind":"approval","kind":"reply"}', self.install_key, 400),
                ("/notify", b"x" * 16385, self.install_key, 413),
                ("/notify", b"{}", self.a.token, 401),
                ("/v1/sync", body, self.install_key, 401),
                ("/v1/sync", body, self.b.token, 401),
                ("/v1/other", body, self.a.token, 404),
            ]:
                with self.assertRaises(urllib.error.HTTPError) as error:
                    post(path, data, key)
                with error.exception as response:
                    self.assertEqual(response.code, code)
                    self.assertNotIn(key.encode(), response.read())
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)

    def test_live_activity_post_get_ttl_ordering_and_cross_install_isolation(self):
        # Accept snapshot from connector and serve to enrolled devices via GET /v1/activity
        accepted = self.ledger.record_activity(self.install_key, activity_snapshot(seq=5, ttl_seconds=120))
        self.assertEqual(accepted["status"], "accepted")
        self.assertEqual(accepted["seq"], 5)
        self.assertEqual(accepted["expires"], self.now + 120)

        # Out-of-order stale snapshot from same source returns 200 stale without overwriting newer state
        stale = self.ledger.record_activity(
            self.install_key,
            activity_snapshot(seq=4, ttl_seconds=120, agents=[]),
        )
        self.assertEqual(stale["status"], "stale")
        self.assertEqual(stale["seq"], 5)

        # New source (connector restart) resets sequence cleanly
        restarted = self.ledger.record_activity(
            self.install_key,
            activity_snapshot(source="660e8400-e29b-41d4-a716-446655440001", seq=1, ttl_seconds=120),
        )
        self.assertEqual(restarted["status"], "accepted")
        self.assertEqual(restarted["seq"], 1)

        # Second profile stored independently under same install
        self.ledger.record_activity(
            self.install_key,
            activity_snapshot(profile_key="fedcba9876543210", seq=2, ttl_seconds=60, agents=[]),
        )

        # Enrolled device reads both profiles; optional profile_key filters cleanly
        read_all = self.ledger.get_activity_by_device_token(
            self.a.token,
            device=self.a.identity["device"],
            install=self.install,
            scope=self.scope,
        )
        self.assertEqual(read_all["v"], 1)
        self.assertEqual({item["profile_key"] for item in read_all["activities"]}, {"0123456789abcdef", "fedcba9876543210"})

        filtered = self.ledger.get_activity_by_device_token(self.a.token, profile_key="0123456789abcdef")
        self.assertEqual(len(filtered["activities"]), 1)
        self.assertEqual(filtered["activities"][0]["agents"][0]["status"], "thinking")

        # POST /v1/activity envelope also works
        post_read = self.send(self.a, "activity", profile_key="0123456789abcdef")
        self.assertEqual(len(post_read["activities"]), 1)

        # Cross-install isolation: another install's device cannot see our activity snapshots
        other_key = secrets.token_urlsafe(32)
        other = self.enroll(key=other_key, scope=digest("other-install"))
        self.assertEqual(self.ledger.get_activity_by_device_token(other.token)["activities"], [])

        # TTL expiry prunes expired profile while keeping active profile
        self.now += 61
        remaining = self.ledger.get_activity_by_device_token(self.a.token)["activities"]
        self.assertEqual([item["profile_key"] for item in remaining], ["0123456789abcdef"])
        self.now += 60
        self.assertEqual(self.ledger.get_activity_by_device_token(self.a.token)["activities"], [])

        # Revoked device cannot read /v1/activity
        self.send(self.a, "retire")
        with self.assertRaises(Rejected) as revoked:
            self.ledger.get_activity_by_device_token(self.a.token)
        self.assertEqual(revoked.exception.status, 403)

    def test_live_activity_validation_rejects_bad_payloads_and_strips_extra_fields(self):
        with_extra = activity_snapshot()
        with_extra["agents"][0]["secret_prompt"] = "must-not-be-stored"
        self.assertEqual(self.ledger.record_activity(self.install_key, with_extra)["status"], "accepted")
        stored = self.ledger.get_activity_by_device_token(self.a.token)["activities"][0]["agents"][0]
        self.assertNotIn("secret_prompt", stored)
        self.assertNotIn(b"must-not-be-stored", self.path.read_bytes())

        for bad in [
            {"v": 2, "source": "s", "profile_key": "p", "seq": 1, "ttl_seconds": 60, "agents": []},
            {"v": 1, "source": "s", "profile_key": "p", "seq": -1, "ttl_seconds": 60, "agents": []},
            {"v": 1, "source": "s", "profile_key": "p", "seq": 1, "ttl_seconds": 0, "agents": []},
            {"v": 1, "source": "s", "profile_key": "p", "seq": 1, "ttl_seconds": 60, "agents": [{}] * 33},
            activity_snapshot(agents=[{"session_key": "s", "started_at": 1, "tool_calls": 0, "attention": None, "status": "bogus"}]),
        ]:
            with self.assertRaises(Rejected):
                self.ledger.record_activity(self.install_key, bad)

    def test_device_wake_forwards_silent_fcm_data_with_exact_targeting_isolation_and_retries(self):
        self.revise(self.a, fid="A" * 22)
        self.revise(self.b, fid="B" * 22)
        other_key = secrets.token_urlsafe(32)
        other = self.enroll(key=other_key, scope=digest("other-wake"))
        self.revise(other, fid="C" * 22)

        # Exact enrolled device match wakes ONLY that device
        res = self.ledger.request_device_wake(self.install_key, self.a.identity["device"], {})
        self.assertEqual(res, {"status": "queued", "device_id": self.a.identity["device"], "woken": 1})

        sent_wakes = []

        def fake_device_wake(fid, device_id):
            sent_wakes.append((fid, device_id))
            return "retry" if len(sent_wakes) == 1 else "sent"

        sender = SimpleNamespace(send=lambda fid: self.fail("unexpected sync wake"), send_device_wake=fake_device_wake)
        self.assertTrue(deliver(self.ledger, sender))
        self.assertFalse(deliver(self.ledger, sender))
        self.now += 6
        self.assertTrue(deliver(self.ledger, sender))
        self.assertFalse(deliver(self.ledger, sender))
        self.assertEqual(sent_wakes, [("A" * 22, self.a.identity["device"])] * 2)

        # Connector-assigned device_id wakes active wake-enabled devices in SAME install only (never other install)
        res_all = self.ledger.request_device_wake(self.install_key, "connector-pixel-9", {})
        self.assertEqual(res_all["status"], "queued")
        self.assertEqual(res_all["woken"], 2)
        delivered = []
        sender_ok = SimpleNamespace(
            send=lambda fid: self.fail("unexpected sync wake"),
            send_device_wake=lambda fid, did: (delivered.append((fid, did)), "sent")[1],
        )
        while deliver(self.ledger, sender_ok):
            pass
        self.assertEqual(
            set(delivered),
            {("A" * 22, "connector-pixel-9"), ("B" * 22, "connector-pixel-9")},
        )
        # Other install never woken
        self.assertIsNone(self.ledger.next_device_wake())

        # Retired exact device never wakes and never spills over to sibling devices
        self.send(self.a, "retire")
        skipped = self.ledger.request_device_wake(self.install_key, self.a.identity["device"], {})
        self.assertEqual(skipped, {"status": "skipped", "device_id": self.a.identity["device"], "woken": 0})
        self.assertIsNone(self.ledger.next_device_wake())

        # Firebase.send_device_wake sends exact {"hermes_wake":"1","device_id":...} data-only FCM payload
        fcm = Firebase.__new__(Firebase)
        fcm.url = "https://test.invalid"
        fid = "y" * 22

        def post_wake(url, json, allow_redirects, timeout):
            self.assertFalse(allow_redirects)
            self.assertEqual(url, fcm.url)
            self.assertEqual(json, device_wake_body(fid, "dev-42"))
            self.assertEqual(json["message"]["data"], {"hermes_wake": "1", "device_id": "dev-42"})
            return SimpleNamespace(status_code=200, json=lambda: {"name": "projects/p/messages/1"})

        fcm.http = SimpleNamespace(post=post_wake)
        self.assertEqual(fcm.send_device_wake(fid, "dev-42"), "sent")

    def test_loopback_http_activity_and_device_wake_routes(self):
        self.revise(self.a, fid="A" * 22)
        server = make_server("127.0.0.1", 0, App(self.ledger, self.firebase), handler_class=Quiet)
        thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
        thread.start()
        try:
            base = f"http://127.0.0.1:{server.server_port}"
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

            def request(method, path, token, data=None):
                headers = {"Authorization": "Bearer " + token}
                if data is not None:
                    headers["Content-Type"] = "application/json"
                    if path == "/devices/../evil/wake":
                        headers["Content-Length"] = str(len(data))
                        data = b""
                req = urllib.request.Request(base + path, data=data, headers=headers, method=method)
                with opener.open(req, timeout=2) as response:
                    self.assertEqual(response.headers["Cache-Control"], "no-store")
                    return json.loads(response.read())

            # POST /activity
            posted = request("POST", "/activity", self.install_key, json.dumps(activity_snapshot(seq=7)).encode())
            self.assertEqual(posted["status"], "accepted")

            # GET /v1/activity
            got = request("GET", "/v1/activity?profile_key=0123456789abcdef", self.a.token)
            self.assertEqual(len(got["activities"]), 1)
            self.assertEqual(got["activities"][0]["seq"], 7)

            # POST /devices/{device_id}/wake
            woken = request("POST", f"/devices/{self.a.identity['device']}/wake", self.install_key, b"{}")
            self.assertEqual(woken, {"status": "queued", "device_id": self.a.identity["device"], "woken": 1})

            # Reject bad auth, bad path traversal, bad query params, wrong HTTP verb
            for method, path, tok, payload, code in [
                ("POST", "/activity", self.a.token, json.dumps(activity_snapshot()).encode(), 401),
                ("GET", "/v1/activity", self.install_key, None, 401),
                ("GET", "/v1/activity?unknown=1", self.a.token, None, 400),
                ("GET", "/activity", self.install_key, None, 405),
                ("POST", "/devices/../evil/wake", self.install_key, b"{}", 404),
                ("POST", f"/devices/{self.a.identity['device']}/wake", self.a.token, b"{}", 401),
            ]:
                with self.assertRaises(urllib.error.HTTPError) as err:
                    request(method, path, tok, payload)
                with err.exception as resp:
                    self.assertEqual(resp.code, code)
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)

    def test_threaded_server_not_blocked_by_stalled_client_and_enforces_timeout_and_limit(self):
        cond = threading.Condition()
        active_threads = 0

        class ObservingServer(BoundedThreadingWSGIServer):
            def process_request_thread(self, request, client_address):
                nonlocal active_threads
                with cond:
                    active_threads += 1
                    cond.notify_all()
                try:
                    super().process_request_thread(request, client_address)
                finally:
                    with cond:
                        active_threads -= 1
                        cond.notify_all()

        server_cls = functools.partial(ObservingServer, max_concurrent=2, request_timeout=1.5)
        server = make_server("127.0.0.1", 0, App(self.ledger, self.firebase), server_class=server_cls, handler_class=Quiet)
        thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
        thread.start()
        sockets = []
        try:
            base = f"http://127.0.0.1:{server.server_port}"
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

            def open_stalled():
                sock = socket.create_connection(("127.0.0.1", server.server_port), timeout=2.0)
                sock.sendall(b"POST /notify HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 100\r\n")
                sockets.append(sock)
                return sock

            def post(path, data, token):
                headers = {"Content-Type": "application/json", "Authorization": "Bearer " + token}
                req = urllib.request.Request(base + path, data=data, headers=headers, method="POST")
                with opener.open(req, timeout=0.8) as response:
                    return json.loads(response.read())

            stalled1 = open_stalled()
            with cond:
                self.assertTrue(cond.wait_for(lambda: active_threads == 1, timeout=2.0))
            t0 = time.monotonic()
            self.assertEqual(post("/notify", json.dumps(envelope()).encode(), self.install_key)["status"], "queued")
            with cond:
                self.assertTrue(cond.wait_for(lambda: active_threads == 1, timeout=2.0))
            sync_body = json.dumps(dict(self.a.identity, results=True, requests=True, after=0, fid=None)).encode()
            self.assertEqual(post("/v1/sync", sync_body, self.a.token)["events"][0]["session"], "session-A")
            self.assertLess(time.monotonic() - t0, 0.9)

            with cond:
                self.assertTrue(cond.wait_for(lambda: active_threads == 1, timeout=2.0))
            stalled2 = open_stalled()
            with cond:
                self.assertTrue(cond.wait_for(lambda: active_threads == 2, timeout=2.0))
            probe = socket.create_connection(("127.0.0.1", server.server_port), timeout=1.0)
            sockets.append(probe)
            try:
                probe.sendall(b"GET /health HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
            except OSError:
                pass
            raw_503 = b""
            while True:
                chunk = probe.recv(4096)
                if not chunk:
                    break
                raw_503 += chunk
                head, sep, body = raw_503.partition(b"\r\n\r\n")
                if sep:
                    content_length = next(
                        (
                            int(val)
                            for line in head.split(b"\r\n")[1:]
                            if line.lower().startswith(b"content-length:")
                            for val in (line.split(b":", 1)[1].strip(),)
                            if val.isdigit()
                        ),
                        None,
                    )
                    if content_length is not None and len(body) >= content_length:
                        break
            self.assertTrue(raw_503.startswith(b"HTTP/1.1 503 "))
            head, sep, body = raw_503.partition(b"\r\n\r\n")
            self.assertTrue(sep)
            self.assertEqual(body, b'{"error":"unavailable"}')

            for sock in (stalled1, stalled2):
                sock.settimeout(3.0)
                try:
                    self.assertEqual(sock.recv(1), b"")
                except ConnectionError:
                    pass
            with cond:
                self.assertTrue(cond.wait_for(lambda: active_threads == 0, timeout=2.5))
            self.assertEqual(post("/notify", json.dumps(envelope(ref="after")).encode(), self.install_key)["status"], "queued")
        finally:
            for sock in sockets:
                sock.close()
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)


if __name__ == "__main__":
    unittest.main()
