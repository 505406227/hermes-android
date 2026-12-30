"""Offline checks for APK identity and instrumentation result accounting."""
import datetime
import http.client
import io
import json
import os
from pathlib import Path
import shutil
import ssl
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import MagicMock, Mock, patch
import zipfile

import apk_stream
import device
import lab


class StopTests(unittest.TestCase):
    def setUp(self):
        args = SimpleNamespace(host="lab.invalid", identity=None, session="a012bcde", port=5582, adb=5072)
        self.client = lab.Lab(args)
        self.generation = "a" * 32
        self.unit = dict(AnchorPID="212", ActiveState="active", MainPID="345", InvocationID=self.generation,
                         Id=self.client.avd, User=self.client.name, Transient="yes", DynamicUser="yes",
                         ControlGroup="/system.slice/" + self.client.avd, BindsTo=self.client.anchor,
                         NetworkNamespacePath="/proc/212/ns/net", KillMode="control-group", Restart="no")
        self.client.call = Mock(side_effect=lambda script: self.report())
        self.client.worker = Mock(side_effect=lambda action, data=None: (
            device.destination(action, data) if action == "stop" else {"stopped": True}))
        self.proc, self.entry = MagicMock(), MagicMock()
        self.proc.stat.return_value.st_uid = 61000
        self.proc.__truediv__.return_value.samefile.return_value = True
        self.proc.__truediv__.return_value.read_text.return_value = "0::" + self.unit["ControlGroup"] + "\n"
        self.proc.__truediv__.return_value.read_bytes.return_value = f"INVOCATION_ID={self.generation}\0".encode()
        self.entry.is_file.return_value = True
        self.entry.is_symlink.return_value = False
        self.entry.stat.return_value.st_nlink = 1
        self.entry.stat.return_value.st_uid = 61000
        self.entry.read_text.return_value = f"{self.generation} 345\n"
        self.system = Mock()
        self.system.getuid.return_value = 61000
        self.system.getpid.return_value = 345
        self.system.environ = {"INVOCATION_ID": self.generation}
        self.system.pidfd_open.return_value = 42
        self.signals = Mock()
        self.properties = Mock(side_effect=AssertionError("no command during stop"))
        paths = MagicMock()
        paths.return_value.__truediv__.return_value = self.proc
        patcher = patch.multiple(device, create=True, INSTANCE=self.entry, GROUP=Path(self.client.avd),
                                 os=self.system, signal=self.signals, command=self.properties, Path=paths,
                                 adb=Mock(side_effect=AssertionError("no ADB during stop")))
        patcher.start()
        self.addCleanup(patcher.stop)

    def report(self):
        return "\n".join(f"{k}={v}" for k, v in self.unit.items())

    def test_invocation_is_recorded_before_any_boot_dependency(self):
        self.properties.side_effect = RuntimeError("boot unavailable")
        with patch.object(device.tempfile, "NamedTemporaryFile") as temp, self.assertRaises(RuntimeError):
            device.supervise(5582, 5072, "swiftshader")
        receipt = temp.return_value.__enter__.return_value
        receipt.write.assert_called_once_with(f"{self.generation} 345\n".encode())
        self.system.replace.assert_called_once_with(receipt.name, self.entry)

    def test_stop_pins_only_this_supervisor_before_android_is_ready(self):
        self.client.stop()
        self.system.pidfd_open.assert_called_once_with(345)
        self.signals.pidfd_send_signal.assert_called_once_with(42, self.signals.SIGTERM)
        self.system.close.assert_called_once_with(42)
        scripts = [call.args[0] for call in self.client.call.call_args_list]
        for check in ("PrivateNetwork", "DynamicUser", "v1 hav-a012bcde 5582 5072", "cmp -s"):
            self.assertIn(check, scripts[0])
        self.assertTrue(all("systemctl stop" not in s and "systemd-run" not in s for s in scripts))

    def test_absent_unit_or_failed_ownership_never_starts_a_stop_worker(self):
        self.client.call.side_effect = ["absent", RuntimeError("wrong marker")]
        self.assertTrue(self.client.stop()["stopped"])
        with self.assertRaises(RuntimeError):
            self.client.stop()
        self.client.worker.assert_not_called()

    def test_same_name_with_missing_or_foreign_credentials_is_refused(self):
        for key in list(self.unit):
            with self.subTest(missing=key), patch.dict(self.unit):
                del self.unit[key]
                with self.assertRaises(ValueError):
                    self.client.stop()
        for key, value in (("BindsTo", "another.service"), ("NetworkNamespacePath", "/proc/1/ns/net"),
                           ("User", "somebody"), ("ControlGroup", "/system.slice/another.service"),
                           ("Transient", "no"), ("DynamicUser", "no"), ("MainPID", "212")):
            with self.subTest(foreign=key), patch.dict(self.unit, {key: value}):
                with self.assertRaises(ValueError):
                    self.client.stop()
        self.client.call.side_effect = [self.report() + "\nMainPID=345"]
        with self.assertRaises(ValueError):
            self.client.stop()
        self.client.worker.assert_not_called()

    def test_stale_or_ambiguous_supervisor_is_never_signalled(self):
        checks = ((self.proc.stat(), "st_uid", 61001),
                  (self.proc.__truediv__.return_value.samefile, "return_value", False),
                  (self.proc.__truediv__.return_value.read_text, "return_value", "0::/other\n"),
                  (self.entry.is_file, "return_value", False),
                  (self.entry.is_symlink, "return_value", True),
                  (self.entry.stat(), "st_nlink", 2),
                  (self.entry.stat(), "st_uid", 61001),
                  (self.entry.read_text, "return_value", "old instance"),
                  (self.proc.__truediv__.return_value.read_bytes, "return_value",
                   f"INVOCATION_ID={'b' * 32}\0".encode()),
                  (self.proc.__truediv__.return_value.read_bytes, "return_value",
                   b"PATH=/usr/bin\0"))
        for obj, key, value in checks:
            old = getattr(obj, key)
            try:
                setattr(obj, key, value)
                with self.subTest(value=value), self.assertRaises(RuntimeError):
                    self.client.stop()
            finally:
                setattr(obj, key, old)
        self.assertEqual(len(checks), self.system.close.call_count)
        self.signals.pidfd_send_signal.assert_not_called()


class LabTests(unittest.TestCase):
    def test_resume_only_rejoins_an_existing_inactive_lab(self):
        args = SimpleNamespace(host="lab.invalid", identity=None, session="a012bcde", port=5582, adb=5072)
        client = lab.Lab(args)
        client.capacity = Mock()
        client.call = Mock()
        client.worker = Mock(return_value={"kvm": True})
        self.assertEqual({"kvm": True}, client.resume())
        script = client.call.call_args.args[0]
        for check in ("-p LoadState", "not-found", "getent passwd", "realpath -e",
                      "private_meta=$(stat -c %u:%g:%a /var/cache/private/hav-a012bcde)",
                      'IFS=: read -r old_uid old_gid old_mode <<<"$private_meta"',
                      'test "$old_mode" = 700', 'test "$old_uid" -eq "$old_gid"',
                      'test "$old_uid" -ne 65534',
                      'test "$old_uid" -ge 61184 -a "$old_uid" -le 65519',
                      'getent passwd "$old_uid" >/dev/null || r_pw=$?', 'test "$r_pw" = 2',
                      'getent group "$old_gid" >/dev/null || r_gr=$?', 'test "$r_gr" = 2',
                      'test "$marker_meta" = "$old_uid:$old_gid:1"', 'test ! -L "$marker"',
                      "v1 hav-a012bcde 5582 5072", "cmp -s", "ss -ltnH", "sport = :5583"):
            self.assertLess(script.index(check), script.index("systemd-run"))
        client.worker.assert_called_once_with("status")
        client.worker.reset_mock()
        client.call.side_effect = RuntimeError("not this lab")
        with self.assertRaises(RuntimeError):
            client.resume()
        client.worker.assert_not_called()

    def test_renderer_is_an_explicit_choice(self):
        args = SimpleNamespace(host="lab.invalid", identity=None, session="a012bcde", port=5582, adb=5072)
        client = lab.Lab(args)
        client.capacity = Mock(return_value={})
        client.call = Mock()
        client.worker = Mock(return_value={})
        with self.assertRaises(ValueError):
            client.start(200, "host")
        client.call.assert_not_called()
        with self.assertRaises(RuntimeError):
            device.supervise(5582, 5072, "host")
        with patch.object(lab, "source", return_value=""):
            client.start(200)
            self.assertIn('"gpu": "swiftshader"', client.call.call_args.args[0])
            client.start(200, "swangle")
            self.assertIn('"gpu": "swangle"', client.call.call_args.args[0])
        self.assertEqual(2, client.call.call_count)

    def test_device_pressure_accounts_for_queueing_and_host_headroom(self):
        base = dict(idle=62, wait=11, disk_busy=9, available_mib=24000, swap_in_mib=0, swap_out_mib=0)
        self.assertFalse(device.busy(base))
        for field, value in (("disk_busy", None), ("disk_busy", 51), ("wait", 21),
                             ("idle", 10), ("available_mib", 10000), ("swap_out_mib", 20)):
            with self.subTest(field=field):
                self.assertTrue(device.busy({**base, field: value}))

    def test_psi_parsing_interval_delta_and_thresholds(self):
        sample = {
            "cpu": device.parse_psi("some avg10=1.20 avg60=0.80 avg300=0.50 total=1000000\n"),
            "memory": device.parse_psi(
                "some avg10=0.10 avg60=0.05 avg300=0.01 total=20000\n"
                "full avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"
            ),
            "io": device.parse_psi(
                "some avg10=0.40 avg60=0.20 avg300=0.10 total=50000\n"
                "full avg10=0.10 avg60=0.05 avg300=0.02 total=10000\n"
            ),
        }
        self.assertTrue(device.host_psi_admitted(sample))
        with self.assertRaises(RuntimeError):
            device.parse_psi("full avg10=0.00 avg60=0.00 avg300=0.00 total=0\n")

        before = {
            "disks": {}, "time": 100.0, "idle": 1000, "wait": 0, "total": 2000,
            "available_mib": 32000, "swap_in": 0.0, "swap_out": 0.0, "ram_mib": 512,
            "project_swap": 0, "usage_usec": 0, "nr_throttled": 0, "nr_periods": 10, "throttled_usec": 0,
            "psi_host": sample, "psi_cgroup": sample,
        }
        after = {
            **before,
            "time": 105.0, "idle": 1800, "total": 3000, "usage_usec": 4_000_000,
            "psi_host": {
                "cpu": device.parse_psi("some avg10=2.00 avg60=1.00 avg300=0.50 total=1250000\n"),
                "memory": device.parse_psi(
                    "some avg10=0.20 avg60=0.10 avg300=0.05 total=25000\n"
                    "full avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"
                ),
                "io": device.parse_psi(
                    "some avg10=1.00 avg60=0.40 avg300=0.20 total=100000\n"
                    "full avg10=0.20 avg60=0.10 avg300=0.05 total=20000\n"
                ),
            },
            "psi_cgroup": {
                # High cgroup CPU PSI from our own CPUQuota must be recorded without falsely tripping busy().
                "cpu": device.parse_psi("some avg10=80.00 avg60=60.00 avg300=30.00 total=5000000\n"),
                "memory": sample["memory"],
                "io": sample["io"],
            },
        }
        row = device.interval(before, after)
        self.assertEqual(5.0, row["psi"]["host"]["cpu_some_pct"])
        self.assertEqual(1.0, row["psi"]["host"]["io_some_pct"])
        self.assertEqual(80.0, row["psi"]["cgroup"]["cpu_some_avg10"])
        self.assertEqual([], device.psi_triggers(row))
        self.assertFalse(device.busy(row))
        self.assertFalse(device.psi_severe(row))

        # Trigger host CPU, host memory, host I/O, cgroup memory, and cgroup I/O PSI guardrails individually.
        cases = [
            ("host", "cpu_some_avg10", 50.0, "host_cpu_psi", False),
            ("host", "mem_some_avg10", 12.0, "host_mem_psi", False),
            ("host", "mem_full_avg10", 4.0, "host_mem_psi", False),
            ("host", "mem_full_pct", 25.0, "host_mem_psi", True),
            ("host", "io_some_avg10", 30.0, "host_io_psi", False),
            ("host", "io_full_avg10", 35.0, "host_io_psi", True),
            ("cgroup", "mem_full_avg10", 7.0, "cgroup_mem_psi", False),
            ("cgroup", "mem_full_pct", 30.0, "cgroup_mem_psi", True),
            ("cgroup", "io_full_pct", 35.0, "cgroup_io_psi", False),
        ]
        for scope, metric, val, expected_tag, expected_severe in cases:
            with self.subTest(scope=scope, metric=metric):
                mutated = {
                    **row,
                    "psi": {
                        "host": dict(row["psi"]["host"]),
                        "cgroup": dict(row["psi"]["cgroup"]),
                    },
                }
                mutated["psi"][scope][metric] = val
                self.assertIn(expected_tag, device.psi_triggers(mutated))
                self.assertTrue(device.busy(mutated))
                self.assertEqual(expected_severe, device.psi_severe(mutated))

    def test_lab_capacity_enforces_and_records_host_psi(self):
        args = SimpleNamespace(host="lab.invalid", identity=None, session="a012bcde", port=5582, adb=5072)
        client = lab.Lab(args)
        ok_report = (
            "METRICS 85 0 0 0 50000000 500000000\n"
            "PSI cpu\nsome avg10=1.50 avg60=0.80 avg300=0.40 total=1000\n"
            "PSI memory\nsome avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"
            "full avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"
            "PSI io\nsome avg10=0.50 avg60=0.20 avg300=0.10 total=200\n"
            "full avg10=0.10 avg60=0.05 avg300=0.01 total=50\n"
        )
        client.call = Mock(return_value=ok_report)
        cap = client.capacity()
        self.assertEqual(85, cap["idle"])
        self.assertEqual(1.5, cap["psi"]["cpu"]["some"]["avg10"])
        self.assertIn("/proc/pressure/$p", client.call.call_args.args[0])

        # Busy host PSI must refuse admission even when vmstat idle and free RAM look healthy.
        for bad_line in (
            "some avg10=30.00 avg60=0.80 avg300=0.40 total=1000",
            "full avg10=2.50 avg60=0.00 avg300=0.00 total=100",
            "full avg10=8.00 avg60=0.05 avg300=0.01 total=500",
        ):
            with self.subTest(bad_line=bad_line):
                target = (
                    "some avg10=1.50 avg60=0.80 avg300=0.40 total=1000"
                    if "30.00" in bad_line
                    else "full avg10=0.00 avg60=0.00 avg300=0.00 total=0"
                    if "2.50" in bad_line
                    else "full avg10=0.10 avg60=0.05 avg300=0.01 total=50"
                )
                client.call = Mock(return_value=ok_report.replace(target, bad_line, 1))
                with self.assertRaisesRegex(ValueError, "host PSI busy"):
                    client.capacity()

        # Missing PSI section must fail closed.
        client.call = Mock(return_value="METRICS 85 0 0 0 50000000 500000000\n")
        with self.assertRaisesRegex(ValueError, "incomplete host capacity"):
            client.capacity()

    def test_supervise_immediately_stops_on_severe_psi_and_records_triggers(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            calm = {
                "disks": {}, "time": 10.0, "idle": 1000, "wait": 0, "total": 2000,
                "available_mib": 32000, "swap_in": 0.0, "swap_out": 0.0, "ram_mib": 512,
                "project_swap": 0, "usage_usec": 0, "nr_throttled": 0, "nr_periods": 10, "throttled_usec": 0,
                "psi_host": {
                    "cpu": device.parse_psi("some avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"),
                    "memory": device.parse_psi("some avg10=0.00 avg60=0.00 avg300=0.00 total=0\nfull avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"),
                    "io": device.parse_psi("some avg10=0.00 avg60=0.00 avg300=0.00 total=0\nfull avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"),
                },
                "psi_cgroup": {
                    "cpu": device.parse_psi("some avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"),
                    "memory": device.parse_psi("some avg10=0.00 avg60=0.00 avg300=0.00 total=0\nfull avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"),
                    "io": device.parse_psi("some avg10=0.00 avg60=0.00 avg300=0.00 total=0\nfull avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"),
                },
            }
            severe = {
                **calm, "time": 15.0, "idle": 1800, "total": 3000,
                "psi_host": {
                    **calm["psi_host"],
                    "memory": device.parse_psi(
                        "some avg10=15.00 avg60=5.00 avg300=1.00 total=1500000\n"
                        "full avg10=12.00 avg60=4.00 avg300=1.00 total=1200000\n"
                    ),
                },
            }
            fake_proc = Mock()
            fake_proc.poll.return_value = None
            adb_mock = Mock()
            cmd_mock = Mock(side_effect=["Hermes_a012bcde", "", ""])
            with patch.multiple(
                device, create=True, ROOT=root, INSTANCE=root / ".hermes-avd-instance",
                NAME="Hermes_a012bcde", command=cmd_mock, adb=adb_mock,
                probe=Mock(side_effect=[calm, severe]),
            ), patch.dict(device.os.environ, {"INVOCATION_ID": "a" * 32}), \
                 patch.object(device.subprocess, "Popen", return_value=fake_proc), \
                 patch.object(device.time, "sleep"):
                device.supervise(5582, 5072, "swiftshader")
            adb_mock.assert_called_once_with("emu", "kill", timeout=8, check=False)
            fake_proc.send_signal.assert_not_called()
            stop_data = device.json.loads((root / "pressure-stop.json").read_text())
            self.assertIn("host_mem_psi", stop_data["psi_triggers"])
            self.assertEqual(24.0, stop_data["psi"]["host"]["mem_full_pct"])

    def test_moved_members_are_reused_and_corruption_preserves_previous_file(self):
        with tempfile.TemporaryDirectory() as directory:
            old = Path(directory) / apk_stream.NAMES[0]
            new = Path(directory) / "new.apk"
            shared = bytes(range(251)) * 800
            for path, prefix in ((old, b"first"), (new, b"changed prefix")):
                with zipfile.ZipFile(path, "w") as archive:
                    archive.writestr("a", prefix)
                    archive.writestr("same", shared)
            before = apk_stream.digest(old)
            self.assertEqual({}, apk_stream.known_blocks(old, apk_stream.digest(new)))
            output = io.BytesIO()
            _, reused = apk_stream.send(new, output, apk_stream.known_blocks(old, before))
            self.assertGreaterEqual(reused, len(shared))
            output.seek(0)
            with self.assertRaisesRegex(ValueError, "hash mismatch"):
                apk_stream.receive(old, output, "0" * 64, before)
            self.assertEqual(before, apk_stream.digest(old))
            self.assertEqual({old, new}, set(Path(directory).iterdir()))
            output.seek(0)
            apk_stream.receive(old, output, apk_stream.digest(new), before)
            self.assertEqual(old.read_bytes(), new.read_bytes())

    def test_short_stream_or_unavailable_base_cannot_install(self):
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory) / apk_stream.NAMES[1]
            for kind in (b"D", b"C"):
                stream = io.BytesIO(apk_stream.RECORD.pack(kind, 99, 99))
                with self.assertRaises(ValueError):
                    apk_stream.receive(target, stream, "a" * 64, None)
                self.assertFalse(target.exists())

    def test_incomplete_tests_and_assumptions_do_not_pass(self):
        info = ("INSTRUMENTATION_STATUS: class=Example\nINSTRUMENTATION_STATUS: test=case\n"
                "INSTRUMENTATION_STATUS: numtests=1\nINSTRUMENTATION_STATUS_CODE: ")
        start, end = info + "1\n", "INSTRUMENTATION_CODE: -1\n"
        self.assertFalse(device.parse(start + end)["complete"])
        self.assertFalse(device.parse(info + "0\n" + end)["complete"])
        for code, expected in [(0, "pass"), (-1, "error"), (-2, "fail"),
                               (-3, "skip"), (-4, "assumption")]:
            result = device.parse(start + info + str(code) + "\n" + end)
            self.assertEqual({expected: 1}, result["counts"])
            self.assertTrue(result["complete"])

    def test_duplicate_identity_and_unexpected_methods_fail_an_otherwise_green_run(self):
        info = ("INSTRUMENTATION_STATUS: class=app.hermes.android.OneTest\n"
                "INSTRUMENTATION_STATUS: test=chosen\n"
                "INSTRUMENTATION_STATUS: numtests=2\nINSTRUMENTATION_STATUS_CODE: ")
        success = info + "1\n" + info + "0\n"
        end = "INSTRUMENTATION_CODE: -1\n"
        repeated = device.parse(success * 2 + end)
        self.assertFalse(repeated["complete"])
        self.assertEqual(["app.hermes.android.OneTest#chosen"], repeated["duplicates"])
        result = device.parse(success + success.replace("chosen", "unexpected") + end)
        device.check_selection(result, ["OneTest#chosen", "TwoTest"])
        self.assertFalse(result["complete"])
        self.assertEqual(["app.hermes.android.TwoTest"], result["missing"])
        self.assertEqual(["app.hermes.android.OneTest#unexpected"], result["unexpected"])
        result = device.parse(success + success.replace("chosen", "second") + end)
        device.check_selection(result, ["OneTest"])
        self.assertTrue(result["complete"])

    def test_assertion_content_does_not_leak_into_receipts(self):
        info = ("INSTRUMENTATION_STATUS: class=OneTest\nINSTRUMENTATION_STATUS: test=unit\n"
                "INSTRUMENTATION_STATUS: numtests=1\n")
        sample = (info + "INSTRUMENTATION_STATUS_CODE: 1\n" + info
                  + "INSTRUMENTATION_STATUS: stack=do not copy this assertion message\n"
                  + "INSTRUMENTATION_STATUS_CODE: -2\nINSTRUMENTATION_CODE: -1\n")
        self.assertEqual("unknown", device.parse(sample)["cases"][0]["reason"])


class ProjectStorageAndSudoTests(unittest.TestCase):
    def make_client(self, storage="cache", sudo=False):
        args = SimpleNamespace(
            host="lab.invalid", identity=None, session="a012bcde",
            port=5582, adb=5072, storage=storage, sudo=sudo,
        )
        return lab.Lab(args)

    def ok_capacity_report(self):
        return (
            "METRICS 85 0 0 0 50000000 500000000\n"
            "PSI cpu\nsome avg10=1.50 avg60=0.80 avg300=0.40 total=1000\n"
            "PSI memory\nsome avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"
            "full avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"
            "PSI io\nsome avg10=0.50 avg60=0.20 avg300=0.10 total=200\n"
            "full avg10=0.10 avg60=0.05 avg300=0.01 total=50\n"
        )

    def assert_project_parent_checks(self, script):
        for check in (
            "mountpoint -q /srv/hermes-android",
            "test ! -L /srv/hermes-android",
            "test -d /srv/hermes-android",
            "test ! -L /srv/hermes-android/lab",
            "test -d /srv/hermes-android/lab",
            'mount_real=$(realpath -e /srv/hermes-android)',
            'test "$mount_real" = "/srv/hermes-android"',
            'lab_real=$(realpath -e /srv/hermes-android/lab)',
            'test "$lab_real" = "/srv/hermes-android/lab"',
            'lab_target=$(findmnt -n -o TARGET --target /srv/hermes-android/lab)',
            'test "$lab_target" = "/srv/hermes-android"',
            'mount_uid=$(stat -c %u /srv/hermes-android)',
            'test "$mount_uid" = 0',
            'mount_mode=$(stat -c %a /srv/hermes-android)',
            'test "$mount_mode" = 755 -o "$mount_mode" = 711',
            'test "$lab_uid" = 0 -o "$lab_uid" = "$invoker_uid"',
            'test "$lab_mode" = 755 -o "$lab_mode" = 711',
        ):
            self.assertIn(check, script)

    def assert_sudo_scoping(self, script):
        import re
        self.assertNotIn("sudo -n bash", script)
        self.assertNotIn("! sudo -n", script)
        self.assertNotIn('test -z "$(', script)
        self.assertNotIn('test -n "$(', script)
        self.assertNotIn('test "$(', script)
        self.assertNotIn("! mountpoint", script)
        self.assertIsNone(re.search(r"\bsudo\b(?! -n )", script), f"bare sudo found in:\n{script}")
        allowed = (
            "systemd-run", "systemctl stop", "readlink", "realpath",
            "test", "stat", "cmp", "find", "mkdir", "chown", "rmdir", "unlink",
        )
        matches = re.findall(r"sudo -n ([a-z-]+(?: [a-z-]+)?)", script)
        for match in matches:
            self.assertTrue(
                any(match == item or match.startswith(item + " ") for item in allowed),
                f"unexpected sudo target: {match!r}",
            )

    def test_cli_storage_rejects_arbitrary_host_paths(self):
        base_argv = [
            "lab.py", "--host", "lab.invalid", "--session", "a012bcde",
            "--port", "5582", "--adb", "5072",
        ]
        for bad in ("/tmp/other", "/srv/hermes-android/lab", "custom"):
            with self.subTest(storage=bad), \
                 patch.object(lab.sys, "argv", [*base_argv, "--storage", bad, "status"]), \
                 patch.object(lab.sys, "stderr", io.StringIO()), \
                 self.assertRaises(SystemExit) as ctx:
                lab.main()
            self.assertEqual(2, ctx.exception.code)

    def test_default_cache_mode_without_sudo_is_unchanged(self):
        client = self.make_client()
        self.assertEqual("cache", client.storage)
        self.assertFalse(client.sudo)
        self.assertEqual("/var/cache/hav-a012bcde", client.base)
        self.assertEqual("/var/cache/private/hav-a012bcde", client.private)
        self.assertEqual("v1 hav-a012bcde 5582 5072\n", client.marker_text)
        self.assertEqual(
            ["hav-a012bcde", "5582", "5072", "status", "{}"],
            client.device_args("status"),
        )
        for role in ("anchor", "worker", "avd"):
            unit = client.unit(role, 200)
            self.assertNotIn("sudo", unit)
            self.assertIn("CacheDirectory=hav-a012bcde", unit)
            self.assertIn("CacheDirectoryMode=0700", unit)
            self.assertNotIn("ReadWritePaths=", unit)
            self.assertIn("WorkingDirectory=/var/cache/hav-a012bcde", unit)
        self.assertNotIn("sudo", client.ownership())
        self.assertNotIn("sudo", client.receiver(0, "a" * 64, "b" * 64, "index"))
        self.assertIn("'v1 hav-a012bcde 5582 5072\\n'", client.receiver(0, "a" * 64, "b" * 64, "index"))

        client.call = Mock(return_value=self.ok_capacity_report())
        client.capacity()
        cap_script = client.call.call_args.args[0]
        self.assertIn("df -Pk /var/cache", cap_script)
        self.assertNotIn("sudo", cap_script)
        client.capacity = Mock(return_value={})
        client.call = Mock(return_value="absent")
        client.worker = Mock(return_value={"empty": True})
        client.init()
        self.assertNotIn("sudo", client.call.call_args.args[0])
        client.resume()
        self.assertNotIn("sudo", client.call.call_args.args[0])
        client.stop()
        self.assertNotIn("sudo", client.call.call_args.args[0])
        client.call = Mock(return_value="")
        client.clean()
        for call in client.call.call_args_list:
            self.assertNotIn("sudo", call.args[0])
        fresh = self.make_client()
        fresh.call = Mock(return_value="{}")
        with patch.object(lab, "source", return_value=""):
            fresh.worker("status")
            worker_script = fresh.call.call_args.args[0]
            self.assertNotIn("sudo", worker_script)
            self.assertTrue(worker_script.endswith("hav-a012bcde 5582 5072 status '{}'"))
            self.assertNotIn("project", worker_script)
            fresh.capacity = Mock(return_value={})
            fresh.worker = Mock(return_value={"ready": True})
            fresh.start(200)
            start_script = fresh.call.call_args.args[0]
            self.assertNotIn("sudo", start_script)
            self.assertTrue(start_script.rstrip().endswith("""emulator '{"gpu": "swiftshader"}'"""))

    def test_project_capacity_targets_project_lab_root_without_sudo(self):
        client = self.make_client(storage="project", sudo=True)
        client.call = Mock(return_value=self.ok_capacity_report())
        cap = client.capacity()
        self.assertEqual(85, cap["idle"])
        script = client.call.call_args.args[0]
        self.assert_project_parent_checks(script)
        self.assertIn("df -Pk /srv/hermes-android/lab", script)
        self.assertNotIn("sudo", script)

    def test_project_unit_isolation_for_anchor_worker_and_avd(self):
        client = self.make_client(storage="project", sudo=True)
        private = "/srv/hermes-android/lab/hav-a012bcde"
        anchor = client.unit("anchor", 10)
        self.assertTrue(anchor.startswith("sudo -n systemd-run "))
        self.assertIn("WorkingDirectory=/ ", anchor)
        self.assertNotIn("CacheDirectory=", anchor)
        self.assertNotIn("CacheDirectoryMode=", anchor)
        self.assertNotIn("ReadWritePaths=", anchor)
        for prop in ("DynamicUser=yes", "PrivateNetwork=yes", "ProtectSystem=strict",
                     "ProtectHome=yes", "NoNewPrivileges=yes", "UMask=0077"):
            self.assertIn(prop, anchor)
        for role in ("worker", "avd"):
            unit = client.unit(role, 200)
            self.assertTrue(unit.startswith("sudo -n systemd-run "))
            self.assertNotIn("CacheDirectory=", unit)
            self.assertNotIn("CacheDirectoryMode=", unit)
            self.assertIn(f"ReadWritePaths={private}", unit)
            self.assertIn(f"WorkingDirectory={private}", unit)
            for prop in ("DynamicUser=yes", "BindsTo=hav-a012bcde-anchor.service",
                         "After=hav-a012bcde-anchor.service",
                         'NetworkNamespacePath="/proc/$pid/ns/net"',
                         "ProtectSystem=strict", "ProtectHome=yes", "PrivateTmp=yes",
                         "NoNewPrivileges=yes", "ReadOnlyPaths=/opt/android-sdk",
                         "SupplementaryGroups=kvm", "UMask=0077",
                         "KillMode=control-group", "CPUQuota=200%", "IOWeight=10",
                         "Nice=10", "CPUWeight=10", "CPUQuotaPeriodSec=10ms",
                         "MemorySwapMax=0", "TimeoutStopSec=25", "IOSchedulingClass=idle"):
                self.assertIn(prop, unit)
        self.assertIn("TasksMax=192", client.unit("worker", 200))
        self.assertIn("TasksMax=512", client.unit("avd", 200))

    def test_project_init_uses_atomic_mkdir_chown_and_passes_storage_mode(self):
        client = self.make_client(storage="project", sudo=True)
        client.capacity = Mock()
        client.call = Mock()
        client.worker = Mock(return_value={"kvm": True})
        self.assertEqual({"kvm": True}, client.init())
        script = client.call.call_args.args[0]
        self.assert_project_parent_checks(script)
        self.assert_sudo_scoping(script)
        self.assertNotIn("install -d", script)
        private = "/srv/hermes-android/lab/hav-a012bcde"
        for check in (
            f"test ! -e {private}",
            f"test ! -L {private}",
            "anchor_state=$(systemctl show hav-a012bcde-anchor.service -p LoadState --value)",
            'test "$anchor_state" = not-found',
            "avd_state=$(systemctl show hav-a012bcde-avd.service -p LoadState --value)",
            'test "$avd_state" = not-found',
            "if getent passwd hav-a012bcde >/dev/null; then exit 3; fi",
            "trap cleanup_anchor EXIT",
            "sudo -n systemctl stop hav-a012bcde-anchor.service >/dev/null 2>&1 || true",
            'test "$uid" -ge 61184 -a "$uid" -le 65519 -a "$uid" -eq "$gid"',
            f"sudo -n mkdir -m 0700 -- {private}",
            f'sudo -n chown -h -- "$uid:$gid" {private}',
            "setup_ok=1",
            "trap - EXIT",
        ):
            self.assertIn(check, script)
        self.assertNotIn("65534", script)
        self.assertLess(script.index("systemd-run"), script.index("trap cleanup_anchor EXIT"))
        self.assertLess(script.index("trap cleanup_anchor EXIT"), script.index("sudo -n mkdir -m 0700 --"))
        self.assertLess(script.index("sudo -n mkdir -m 0700 --"), script.index("sudo -n chown -h --"))
        self.assertLess(script.index("sudo -n chown -h --"), script.index("setup_ok=1"))
        self.assertEqual(
            [unittest.mock.call("init"), unittest.mock.call("status")],
            client.worker.call_args_list,
        )

    def test_project_resume_validates_uid_range_marker_and_ownership(self):
        client = self.make_client(storage="project", sudo=True)
        client.capacity = Mock()
        client.call = Mock()
        client.worker = Mock(return_value={"kvm": True})
        self.assertEqual({"kvm": True}, client.resume())
        script = client.call.call_args.args[0]
        self.assert_project_parent_checks(script)
        self.assert_sudo_scoping(script)
        private = "/srv/hermes-android/lab/hav-a012bcde"
        for check in (
            f"test ! -L {private}",
            f"test -d {private}",
            f'dir_real=$(realpath -e {private})',
            f'test "$dir_real" = "{private}"',
            f'dir_target=$(findmnt -n -o TARGET --target {private})',
            'test "$dir_target" = "/srv/hermes-android"',
            "mounts=$(awk -v p=",
            'test -z "$mounts"',
            "/proc/self/mountinfo",
            f"mountpoint -q {private} || mp=$?",
            'test "$mp" = 32',
            'test "$old_mode" = 700',
            'test "$old_uid" -ge 61184 -a "$old_uid" -le 65519 -a "$old_uid" -eq "$old_gid"',
            'getent passwd "$old_uid" >/dev/null || r_pw=$?',
            'test "$r_pw" = 2',
            'getent group "$old_gid" >/dev/null || r_gr=$?',
            'test "$r_gr" = 2',
            f"marker={private}/.hermes-android-verification-v1",
            'sudo -n test -f "$marker"',
            'sudo -n test ! -L "$marker"',
            'marker_meta=$(sudo -n stat -c %u:%g:%h "$marker")',
            'test "$marker_meta" = "$old_uid:$old_gid:1"',
            "printf '%s\\n' 'v1 hav-a012bcde 5582 5072 project' | sudo -n cmp -s - \"$marker\"",
            f'bad_owner=$(sudo -n find {private} -xdev \\( ! -uid "$old_uid" -o ! -gid "$old_gid" \\) -print -quit)',
            'test -z "$bad_owner"',
            'test "$uid" -ge 61184 -a "$uid" -le 65519 -a "$uid" -eq "$gid"',
            f'sudo -n chown -hR --from="$old_uid:$old_gid" -- "$uid:$gid" {private}',
        ):
            self.assertIn(check, script)
        self.assertNotIn("65534", script)
        self.assertLess(script.index("bad_owner=$(sudo -n find "), script.index("systemd-run"))
        self.assertLess(script.index("systemd-run"), script.index("sudo -n chown -hR --from="))
        client.worker.assert_called_once_with("status")

    def test_project_stop_clean_receiver_and_worker_call(self):
        client = self.make_client(storage="project", sudo=True)
        private = "/srv/hermes-android/lab/hav-a012bcde"

        # stop() verifies project marker and skips cache symlink check.
        client.call = Mock(return_value="absent")
        self.assertEqual({"lab": "hav-a012bcde", "stopped": True}, client.stop())
        stop_script = client.call.call_args.args[0]
        self.assert_project_parent_checks(stop_script)
        self.assert_sudo_scoping(stop_script)
        self.assertIn("'v1 hav-a012bcde 5582 5072 project'", stop_script)
        self.assertIn("sudo -n cmp -s - \"$marker\"", stop_script)
        self.assertNotIn(f"test -L {private}\nmarker=", stop_script)

        # clean() runs unprivileged worker clean and non-recursive rmdir.
        client.call = Mock(return_value="")
        client.worker = Mock(return_value={"empty": True})
        self.assertEqual({"removed": "hav-a012bcde"}, client.clean())
        pre_clean = client.call.call_args_list[0].args[0]
        post_clean = client.call.call_args_list[1].args[0]
        self.assert_sudo_scoping(pre_clean)
        self.assert_sudo_scoping(post_clean)
        self.assert_project_parent_checks(post_clean)
        client.worker.assert_called_once_with("clean")
        self.assertIn("sudo -n systemctl stop hav-a012bcde-anchor.service", post_clean)
        self.assertIn("leftover=$(sudo -n find ", post_clean)
        self.assertIn('test -z "$leftover"', post_clean)
        self.assertIn(f"sudo -n rmdir -- {private}", post_clean)
        self.assertNotIn("rm -r", post_clean)
        self.assertNotIn("unlink", post_clean)

        # stop() on a running AVD in project mode checks exact unit properties and calls worker("stop", ...).
        generation = "a" * 32
        unit_props = {
            "AnchorPID": "212", "ActiveState": "active", "MainPID": "345", "InvocationID": generation,
            "Id": client.avd, "Transient": "yes", "DynamicUser": "yes", "User": client.name,
            "ControlGroup": "/system.slice/" + client.avd, "BindsTo": client.anchor,
            "NetworkNamespacePath": "/proc/212/ns/net", "KillMode": "control-group",
            "Restart": "no",
        }
        running_client = self.make_client(storage="project", sudo=True)
        running_client.call = Mock(side_effect=[
            "\n".join(f"{k}={v}" for k, v in unit_props.items()),
            "",
        ])
        running_client.worker = Mock(side_effect=[{"stop": True}, {"stopped": True}])
        self.assertEqual({"stopped": True}, running_client.stop())
        self.assertEqual(
            [
                unittest.mock.call("stop", {"pid": 345, "generation": generation}),
                unittest.mock.call("status"),
            ],
            running_client.worker.call_args_list,
        )
        self.assert_sudo_scoping(running_client.call.call_args_list[0].args[0])
        self.assert_sudo_scoping(running_client.call.call_args_list[1].args[0])
        with patch.dict(unit_props, {"BindsTo": "foreign.service"}):
            bad_client = self.make_client(storage="project", sudo=True)
            bad_client.call = Mock(return_value="\n".join(f"{k}={v}" for k, v in unit_props.items()))
            bad_client.worker = Mock()
            with self.assertRaisesRegex(ValueError, "unverified emulator unit"):
                bad_client.stop()
            bad_client.worker.assert_not_called()

        # receiver() verifies project marker and exact project root.
        recv = client.receiver(0, "a" * 64, "b" * 64, "index")
        self.assert_project_parent_checks(recv)
        self.assert_sudo_scoping(recv)
        self.assertIn(repr(private), recv)
        self.assertIn("'v1 hav-a012bcde 5582 5072 project\\n'", recv)

        # worker() and start() pass explicit 6th storage argument to device.py.
        fresh = self.make_client(storage="project", sudo=True)
        fresh.call = Mock(return_value="{}")
        with patch.object(lab, "source", return_value=""):
            fresh.worker("status")
            worker_script = fresh.call.call_args.args[0]
            self.assert_sudo_scoping(worker_script)
            self.assertTrue(worker_script.endswith("hav-a012bcde 5582 5072 status '{}' project"))
            fresh.capacity = Mock(return_value={})
            fresh.worker = Mock(return_value={"ready": True})
            fresh.start(200)
            start_script = fresh.call.call_args.args[0]
            self.assert_sudo_scoping(start_script)
            self.assertIn("hav-a012bcde 5582 5072 emulator", start_script)
            self.assertTrue(start_script.rstrip().endswith("project"))

        # SSH wrapper never invokes sudo -n bash.
        raw_client = self.make_client(storage="project", sudo=True)
        with patch.object(lab.subprocess, "run", return_value=SimpleNamespace(returncode=0, stdout=b"ok")) as mock_run:
            self.assertEqual("ok", raw_client.call("true"))
            ssh_cmd = mock_run.call_args.args[0]
        self.assertEqual("bash -es", ssh_cmd[-1])
        self.assertNotIn("sudo", ssh_cmd)

    def test_cache_mode_with_sudo_scopes_private_paths_only(self):
        client = self.make_client(storage="cache", sudo=True)
        for script in (client.ownership(), client.receiver(0, "a" * 64, "b" * 64, "index")):
            self.assert_sudo_scoping(script)
        self.assertIn("ns_pid=$(sudo -n readlink /proc/$pid/ns/net)", client.ownership())
        self.assertIn("ns_init=$(sudo -n readlink /proc/1/ns/net)", client.ownership())
        self.assertIn('test -n "$ns_pid" && test -n "$ns_init" && test "$ns_pid" != "$ns_init"', client.ownership())
        self.assertIn("base_real=$(sudo -n realpath -e /var/cache/hav-a012bcde)", client.ownership())
        client.capacity = Mock(return_value={})
        client.call = Mock(return_value="absent")
        client.worker = Mock(return_value={"empty": True})
        client.init()
        self.assert_sudo_scoping(client.call.call_args.args[0])
        client.resume()
        self.assert_sudo_scoping(client.call.call_args.args[0])
        client.stop()
        stop_script = client.call.call_args.args[0]
        self.assert_sudo_scoping(stop_script)
        for token in ("sudo -n test -f", "sudo -n test ! -L", "sudo -n stat -c %h", "sudo -n cmp -s"):
            self.assertIn(token, stop_script)
        client.call = Mock(return_value="")
        client.clean()
        for call in client.call.call_args_list:
            self.assert_sudo_scoping(call.args[0])
        post_clean = client.call.call_args_list[-1].args[0]
        for token in ("sudo -n find", "sudo -n systemctl stop", "sudo -n realpath -e",
                      "sudo -n unlink --", "sudo -n rmdir --", "sudo -n test ! -e"):
            self.assertIn(token, post_clean)

    def _run_configure_project(
        self,
        *,
        root_str="/srv/hermes-android/lab/hav-a012bcde",
        home_str=None,
        symlinks=(),
        mountinfo="100 1 8:1 / /srv/hermes-android rw - ext4 /dev/sda1 rw\n",
        mount_dev=10,
        lab_dev=10,
        root_dev=10,
        uid=62000,
        gid=62000,
        mode=0o700,
        root_ftype=0o40000,
        proc_uid=62000,
        proc_gid=62000,
        storage="project",
    ):
        real_path = Path
        home_resolved = real_path(home_str or root_str)
        symlink_set = set(symlinks)

        class FakePath:
            def __init__(self, value):
                self._s = str(value).replace("\\", "/")

            def __truediv__(self, other):
                return FakePath(self._s.rstrip("/") + "/" + str(other).lstrip("/"))

            def __eq__(self, other):
                return isinstance(other, FakePath) and self._s == other._s

            def __str__(self):
                return self._s

            @property
            def name(self):
                return self._s.rsplit("/", 1)[-1]

            def resolve(self):
                return FakePath(str(home_resolved).replace("\\", "/"))

            def is_symlink(self):
                return self._s in symlink_set

            def is_file(self):
                return False

            def is_dir(self):
                return False

            def lstat(self):
                if self._s in symlink_set:
                    return SimpleNamespace(st_dev=mount_dev, st_uid=0, st_gid=0, st_mode=0o120777)
                if self._s == "/srv/hermes-android":
                    return SimpleNamespace(st_dev=mount_dev, st_uid=0, st_gid=0, st_mode=0o40755)
                if self._s == "/srv/hermes-android/lab":
                    return SimpleNamespace(st_dev=lab_dev, st_uid=0, st_gid=0, st_mode=0o40755)
                return SimpleNamespace(st_dev=root_dev, st_uid=uid, st_gid=gid, st_mode=root_ftype | mode)

            def stat(self):
                return self.lstat()

            def read_text(self):
                if self._s == "/proc/self/mountinfo":
                    return mountinfo
                raise FileNotFoundError(self._s)

            @classmethod
            def home(cls):
                return FakePath(home_str or root_str)

        fake_root = FakePath(root_str)
        fake_os = Mock()
        fake_os.getuid.return_value = proc_uid
        fake_os.getgid.return_value = proc_gid
        fake_os.environ = {"ANDROID_HOME": "/opt/android-sdk"}

        def fake_cmd(*args, **kwargs):
            if args == ("id", "-un"):
                return "hav-a012bcde"
            if args == ("ip", "-o", "link"):
                return "1: lo: <LOOPBACK,UP>"
            raise AssertionError(f"unexpected command: {args}")

        with patch.multiple(device, Path=FakePath, ROOT=fake_root, MARKER=fake_root / ".hermes-android-verification-v1",
                            os=fake_os, command=fake_cmd):
            return device.configure("hav-a012bcde", 5582, 5072, storage)

    def test_device_configure_project_accepts_valid_and_fails_closed(self):
        self.assertEqual(
            "v1 hav-a012bcde 5582 5072 project\n",
            self._run_configure_project(),
        )
        # Self-bind-mount of ROOT passes both configure() and destination("clean"), while ROOT/sub fails clean().
        self_bind = (
            "100 1 8:1 / /srv/hermes-android rw - ext4 /dev/sda1 rw\n"
            "101 100 8:1 /bind /srv/hermes-android/lab/hav-a012bcde rw - ext4 /dev/sda1 rw\n"
        )
        self.assertEqual(
            "v1 hav-a012bcde 5582 5072 project\n",
            self._run_configure_project(mountinfo=self_bind),
        )
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / "hav-a012bcde"
            root.mkdir(mode=0o700)
            mrk = root / ".hermes-android-verification-v1"
            mrk.write_text("v1 hav-a012bcde 5582 5072 project\n")
            missing = Path(directory) / "absent"
            root_str = str(root)

            class CleanPath:
                def __init__(self, value):
                    self._p = Path(value)

                def read_text(self):
                    if str(self._p).replace("\\", "/") == "/proc/self/mountinfo":
                        return (
                            f"100 1 8:1 / /srv/hermes-android rw - ext4 /dev/sda1 rw\n"
                            f"101 100 8:1 /bind {root_str} rw - ext4 /dev/sda1 rw\n"
                        )
                    return self._p.read_text()

            fake_shutil = Mock()
            fake_shutil.rmtree.avoids_symlink_attacks = True
            with patch.multiple(device, ROOT=root, MARKER=mrk, GROUP=missing, Path=CleanPath, shutil=fake_shutil):
                self.assertEqual({"empty": True}, device.destination("clean", {}))

            mrk.write_text("v1 hav-a012bcde 5582 5072 project\n")

            class SubmountPath:
                def __init__(self, value):
                    self._p = Path(value)

                def read_text(self):
                    if str(self._p).replace("\\", "/") == "/proc/self/mountinfo":
                        return (
                            "short line\n"
                            f"100 1 8:1 / /srv/hermes-android rw - ext4 /dev/sda1 rw\n"
                            f"101 100 8:1 /sub {root_str}/sub rw - ext4 /dev/sda1 rw\n"
                        )
                    return self._p.read_text()

            with patch.multiple(device, ROOT=root, MARKER=mrk, GROUP=missing, Path=SubmountPath, shutil=fake_shutil), \
                 self.assertRaisesRegex(RuntimeError, "mounted directory in project"):
                device.destination("clean", {})

        failures = (
            ("invalid_storage", {"storage": "/tmp/bad"}, "invalid storage mode"),
            ("wrong_root", {"root_str": "/var/cache/private/hav-a012bcde"}, "unexpected home"),
            ("home_mismatch", {"home_str": "/srv/hermes-android/lab/hav-deadbeef"}, "unexpected home"),
            ("symlink_mount", {"symlinks": ("/srv/hermes-android",)}, "symlinked project storage path"),
            ("symlink_lab_root", {"symlinks": ("/srv/hermes-android/lab",)}, "symlinked project storage path"),
            ("symlink_session", {"symlinks": ("/srv/hermes-android/lab/hav-a012bcde",)}, "symlinked project storage path"),
            ("not_a_dir", {"root_ftype": 0o100000}, "project storage path is not a directory"),
            ("missing_mountinfo", {"mountinfo": "100 1 8:1 / /var/cache rw - ext4 /dev/sda1 rw\n"},
             "project storage mount missing"),
            ("mountinfo_prefix_collision", {"mountinfo": "100 1 8:1 / /srv/hermes-android2 rw - ext4 /dev/sda1 rw\n"},
             "project storage mount missing"),
            ("mountinfo_trailing_slash", {"mountinfo": "100 1 8:1 / /srv/hermes-android/ rw - ext4 /dev/sda1 rw\n"},
             "project storage mount missing"),
            ("lab_cross_device", {"lab_dev": 11}, "project storage crosses mount boundary"),
            ("root_cross_device", {"root_dev": 11}, "project storage crosses mount boundary"),
            ("wrong_uid", {"uid": 62001}, "unexpected project storage ownership or mode"),
            ("wrong_gid", {"gid": 62001}, "unexpected project storage ownership or mode"),
            ("proc_uid_mismatch", {"proc_uid": 62001}, "unexpected project storage ownership or mode"),
            ("proc_gid_mismatch", {"proc_gid": 62001}, "unexpected project storage ownership or mode"),
            ("wrong_mode", {"mode": 0o755}, "unexpected project storage ownership or mode"),
            ("setgid_mode", {"mode": 0o2700}, "unexpected project storage ownership or mode"),
            ("setuid_mode", {"mode": 0o4700}, "unexpected project storage ownership or mode"),
            ("sticky_mode", {"mode": 0o1700}, "unexpected project storage ownership or mode"),
        )
        for label, kwargs, message in failures:
            with self.subTest(case=label), self.assertRaisesRegex(RuntimeError, message):
                self._run_configure_project(**kwargs)

    def test_device_main_supports_5_and_6_args(self):
        with patch.object(device, "configure", return_value="marker\n") as cfg, \
             patch.object(device, "marker") as mrk, \
             patch.object(device, "destination", return_value={"ok": True}), \
             patch.object(device.sys, "argv", ["device.py", "hav-a012bcde", "5582", "5072", "status", "{}"]), \
             patch("builtins.print"):
            device.main()
            cfg.assert_called_once_with("hav-a012bcde", 5582, 5072, "cache")
            mrk.assert_called_once_with("marker\n")

        with patch.object(device, "configure", return_value="marker-p\n") as cfg, \
             patch.object(device, "marker") as mrk, \
             patch.object(device, "destination", return_value={"ok": True}), \
             patch.object(device.sys, "argv", ["device.py", "hav-a012bcde", "5582", "5072", "status", "{}", "project"]), \
             patch("builtins.print"):
            device.main()
            cfg.assert_called_once_with("hav-a012bcde", 5582, 5072, "project")
            mrk.assert_called_once_with("marker-p\n")

        with patch.object(device.sys, "argv", ["device.py", "hav-a012bcde", "5582", "5072", "status"]), \
             self.assertRaisesRegex(RuntimeError, "unexpected arguments"):
            device.main()
        with patch.object(device.sys, "argv", ["device.py", "hav-a012bcde", "5582", "5072", "status", "{}", "project", "extra"]), \
             self.assertRaisesRegex(RuntimeError, "unexpected arguments"):
            device.main()


class DedicatedProfileTests(unittest.TestCase):
    def make_client(self, profile="dedicated", storage="cache", sudo=False):
        args = SimpleNamespace(
            host="lab.invalid", identity=None, session="a012bcde",
            port=5582, adb=5072, storage=storage, sudo=sudo, profile=profile,
        )
        return lab.Lab(args)

    def psi_sample(self, cpu_avg10=1.0, cpu_avg60=0.5, mem_some10=0.0, mem_full10=0.0,
                   io_some10=0.2, io_full10=0.1, total=0):
        return {
            "cpu": device.parse_psi(
                f"some avg10={cpu_avg10:.2f} avg60={cpu_avg60:.2f} avg300=0.10 total={total}\n"
            ),
            "memory": device.parse_psi(
                f"some avg10={mem_some10:.2f} avg60=0.00 avg300=0.00 total=0\n"
                f"full avg10={mem_full10:.2f} avg60=0.00 avg300=0.00 total=0\n"
            ),
            "io": device.parse_psi(
                f"some avg10={io_some10:.2f} avg60=0.00 avg300=0.00 total=0\n"
                f"full avg10={io_full10:.2f} avg60=0.00 avg300=0.00 total=0\n"
            ),
        }

    def capacity_text(self, idle=85, wait=0, si=0, so=0, mem=50000000, free=500000000,
                      cpu10=1.5, cpu60=0.8, mem_full10=0.0, io_full10=0.1):
        return (
            f"METRICS {idle} {wait} {si} {so} {mem} {free}\n"
            f"PSI cpu\nsome avg10={cpu10:.2f} avg60={cpu60:.2f} avg300=0.40 total=1000\n"
            "PSI memory\nsome avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"
            f"full avg10={mem_full10:.2f} avg60=0.00 avg300=0.00 total=0\n"
            "PSI io\nsome avg10=0.50 avg60=0.20 avg300=0.10 total=200\n"
            f"full avg10={io_full10:.2f} avg60=0.05 avg300=0.01 total=50\n"
        )

    def assert_sudo_scoping(self, script):
        import re
        self.assertNotIn("sudo -n bash", script)
        self.assertNotIn("! sudo -n", script)
        self.assertNotIn('test -z "$(', script)
        self.assertNotIn('test -n "$(', script)
        self.assertNotIn('test "$(', script)
        self.assertNotIn("! mountpoint", script)
        self.assertIsNone(re.search(r"\bsudo\b(?! -n )", script), f"bare sudo found in:\n{script}")

    def test_parse_cpu_helper(self):
        self.assertEqual("unlimited", lab.parse_cpu("unlimited"))
        for quota in sorted(lab.LIMITS):
            self.assertEqual(quota, lab.parse_cpu(str(quota)))
        for bad in ("500 ", "-150", "999", "max", "True", True):
            with self.subTest(bad=bad), self.assertRaises(lab.argparse.ArgumentTypeError):
                lab.parse_cpu(bad)

    def test_cli_and_start_profile_validation(self):
        base_argv = [
            "lab.py", "--host", "lab.invalid", "--session", "a012bcde",
            "--port", "5582", "--adb", "5072",
        ]
        # Invalid --profile value is rejected by argparse.
        with patch.object(lab.sys, "argv", [*base_argv, "--profile", "turbo", "status"]), \
             patch.object(lab.sys, "stderr", io.StringIO()), \
             self.assertRaises(SystemExit) as ctx:
            lab.main()
        self.assertEqual(2, ctx.exception.code)

        # Lab.__init__ validates profile directly.
        bad_args = SimpleNamespace(
            host="lab.invalid", identity=None, session="a012bcde",
            port=5582, adb=5072, profile="turbo",
        )
        with self.assertRaisesRegex(ValueError, "invalid resource profile"):
            lab.Lab(bad_args)

        # Shared mode (default and explicit) rejects unlimited CPU, custom cores, and custom memory.
        shared_client = self.make_client(profile="shared")
        shared_client.capacity = Mock(return_value={})
        shared_client.call = Mock()
        shared_client.worker = Mock(return_value={})
        for extra, start_kwargs, pattern in (
            (["--cpu", "unlimited"], {"cpu": "unlimited"}, "dedicated"),
            (["--cpu", "200", "--cores", "4"], {"cpu": 200, "cores": 4}, "dedicated"),
            (["--cpu", "200", "--memory-mb", "2048"], {"cpu": 200, "memory_mb": 2048}, "dedicated"),
        ):
            with self.subTest(shared_reject=extra):
                with self.assertRaisesRegex(ValueError, pattern):
                    shared_client.start(**start_kwargs)
                with patch.object(lab.sys, "argv", [*base_argv, "start", *extra]), \
                     self.assertRaisesRegex(ValueError, pattern):
                    lab.main()
                with patch.object(lab.sys, "argv", [*base_argv, "--profile", "shared", "start", *extra]), \
                     self.assertRaisesRegex(ValueError, pattern):
                    lab.main()
        shared_client.call.assert_not_called()

        # Dedicated mode accepts unlimited CPU, custom cores, and custom memory via both main() and start().
        with patch.object(lab.Lab, "start", return_value={"ready": True}) as mock_start, \
             patch.object(lab.sys, "argv", [
                 *base_argv, "--profile", "dedicated", "start",
                 "--cpu", "unlimited", "--cores", "4", "--memory-mb", "2048",
             ]), \
             patch("builtins.print"):
            self.assertEqual(0, lab.main())
            mock_start.assert_called_once_with("unlimited", "swiftshader", 4, 2048)

        # Dedicated mode rejects out-of-range cores, memory-mb, and unsupported CPU values.
        ded_client = self.make_client(profile="dedicated")
        ded_client.capacity = Mock(return_value={})
        ded_client.call = Mock()
        for bad_kwargs, pattern in (
            ({"cpu": "unlimited", "cores": 1}, "cores must be between 2 and 8"),
            ({"cpu": "unlimited", "cores": 9}, "cores must be between 2 and 8"),
            ({"cpu": "unlimited", "cores": True}, "cores must be between 2 and 8"),
            ({"cpu": "unlimited", "memory_mb": 1024}, "memory-mb must be between 1536 and 4096"),
            ({"cpu": "unlimited", "memory_mb": 8192}, "memory-mb must be between 1536 and 4096"),
            ({"cpu": "unlimited", "memory_mb": True}, "memory-mb must be between 1536 and 4096"),
            ({"cpu": 999}, "unsupported CPU quota"),
            ({"cpu": True}, "unsupported CPU quota"),
        ):
            with self.subTest(dedicated_reject=bad_kwargs), \
                 self.assertRaisesRegex(ValueError, pattern):
                ded_client.start(**bad_kwargs)
        for bad_cli in (
            ["--cpu", "unlimited", "--cores", "1"],
            ["--cpu", "unlimited", "--cores", "9"],
            ["--cpu", "unlimited", "--memory-mb", "1024"],
            ["--cpu", "unlimited", "--memory-mb", "8192"],
        ):
            with self.subTest(dedicated_cli_reject=bad_cli), \
                 patch.object(lab.sys, "argv", [*base_argv, "--profile", "dedicated", "start", *bad_cli]), \
                 self.assertRaises(ValueError):
                lab.main()
        ded_client.call.assert_not_called()

    def test_dedicated_unit_properties_and_security_invariants(self):
        security_props = (
            "User=hav-a012bcde", "DynamicUser=yes", "UMask=0077",
            "SupplementaryGroups=kvm", "PrivateTmp=yes", "NoNewPrivileges=yes",
            "ProtectHome=yes", "ProtectSystem=strict", "ProtectKernelModules=yes",
            "ProtectKernelTunables=yes", "ProtectKernelLogs=yes",
            "ProtectControlGroups=yes", "RestrictSUIDSGID=yes",
            "ReadOnlyPaths=/opt/android-sdk", "MemorySwapMax=0",
            "KillMode=control-group", "TimeoutStopSec=25",
        )
        throttles = ("Nice=", "CPUWeight=", "IOWeight=", "IOSchedulingClass=")

        for storage, sudo in (("cache", False), ("project", True)):
            client = self.make_client(profile="dedicated", storage=storage, sudo=sudo)
            anchor = client.unit("anchor", 10)
            worker = client.unit("worker", 60)
            avd_unlim = client.unit("avd", "unlimited")
            avd_cap = client.unit("avd", 200)

            for role, unit in (("anchor", anchor), ("worker", worker),
                               ("avd_unlim", avd_unlim), ("avd_cap", avd_cap)):
                with self.subTest(storage=storage, role=role):
                    for prop in security_props:
                        self.assertIn(prop, unit)
                    for omitted in throttles:
                        self.assertNotIn(omitted, unit)
                    if role == "anchor":
                        self.assertIn("PrivateNetwork=yes", unit)
                    else:
                        self.assertIn('NetworkNamespacePath="/proc/$pid/ns/net"', unit)
                        if storage == "project":
                            self.assertIn(f"ReadWritePaths={client.private}", unit)
                        else:
                            self.assertIn(f"CacheDirectory={client.name}", unit)

            # Anchor omits CPU quota and keeps small memory cap and 6h runtime.
            self.assertNotIn("CPUQuota=", anchor)
            self.assertNotIn("CPUQuotaPeriodSec=", anchor)
            self.assertIn("MemoryMax=128M", anchor)
            self.assertIn("RuntimeMaxSec=6h", anchor)

            # Worker omits CPU/memory caps, enables cgroup accounting, and raises TasksMax.
            self.assertNotIn("CPUQuota=", worker)
            self.assertNotIn("CPUQuotaPeriodSec=", worker)
            self.assertNotIn("MemoryMax=", worker)
            self.assertNotIn("MemoryHigh=", worker)
            for acct in ("CPUAccounting=yes", "IOAccounting=yes", "MemoryAccounting=yes"):
                self.assertIn(acct, worker)
            self.assertIn("TasksMax=1024", worker)
            self.assertIn("RuntimeMaxSec=1200", worker)

            # AVD with unlimited CPU omits CPU and memory caps, enables cgroup accounting, and raises TasksMax.
            self.assertNotIn("CPUQuota=", avd_unlim)
            self.assertNotIn("CPUQuotaPeriodSec=", avd_unlim)
            self.assertNotIn("MemoryHigh=", avd_unlim)
            self.assertNotIn("MemoryMax=", avd_unlim)
            for acct in ("CPUAccounting=yes", "IOAccounting=yes", "MemoryAccounting=yes"):
                self.assertIn(acct, avd_unlim)
            self.assertIn("TasksMax=1024", avd_unlim)
            self.assertIn("RuntimeMaxSec=2h", avd_unlim)

            # AVD with explicit integer CPU still honors CPUQuota and LIMITS memory cap.
            self.assertIn("CPUQuota=200%", avd_cap)
            self.assertIn("CPUQuotaPeriodSec=10ms", avd_cap)
            self.assertIn("MemoryHigh=9G", avd_cap)
            self.assertIn("MemoryMax=12G", avd_cap)
            for acct in ("CPUAccounting=yes", "IOAccounting=yes", "MemoryAccounting=yes"):
                self.assertIn(acct, avd_cap)
            self.assertIn("TasksMax=1024", avd_cap)
            self.assertIn("RuntimeMaxSec=2h", avd_cap)

            # Explicit cpu=500 in dedicated mode stays capped at 500% / 24G (never unlimited).
            avd_500 = client.unit("avd", 500)
            self.assertIn("CPUQuota=500%", avd_500)
            self.assertIn("CPUQuotaPeriodSec=10ms", avd_500)
            self.assertIn("MemoryHigh=19G", avd_500)
            self.assertIn("MemoryMax=24G", avd_500)
            for acct in ("CPUAccounting=yes", "IOAccounting=yes", "MemoryAccounting=yes"):
                self.assertIn(acct, avd_500)
            self.assertIn("TasksMax=1024", avd_500)

        # Shared mode unit() refuses unlimited CPU as well.
        with self.assertRaisesRegex(ValueError, "dedicated"):
            self.make_client(profile="shared").unit("avd", "unlimited")

        # Dedicated project init/resume/start scripts stay shell-safe and sudo-scoped.
        proj = self.make_client(profile="dedicated", storage="project", sudo=True)
        proj.capacity = Mock(return_value={})
        proj.call = Mock()
        proj.worker = Mock(return_value={"ready": True})
        proj.init()
        self.assert_sudo_scoping(proj.call.call_args.args[0])
        proj.resume()
        self.assert_sudo_scoping(proj.call.call_args.args[0])
        with patch.object(lab, "source", return_value=""):
            proj.start("unlimited", "swangle", 4, 2048)
        start_script = proj.call.call_args.args[0]
        self.assert_sudo_scoping(start_script)
        self.assertNotIn("CPUQuota=", start_script)

    def test_dedicated_start_passes_resource_payloads(self):
        client = self.make_client(profile="dedicated")
        client.capacity = Mock(return_value={"profile": "dedicated"})
        client.call = Mock()
        client.worker = Mock(side_effect=[{"kvm": True}, {"ready": True, "profile": "dedicated"}])
        with patch.object(lab, "source", return_value=""):
            result = client.start("unlimited", "swangle", 4, 2048)
        self.assertEqual("dedicated", result["profile"])
        start_script = client.call.call_args.args[0]
        self.assertIn('"gpu": "swangle"', start_script)
        self.assertIn('"profile": "dedicated"', start_script)
        self.assertIn('"cores": 4', start_script)
        self.assertIn('"memory_mb": 2048', start_script)
        self.assertEqual(
            unittest.mock.call("wait", {"profile": "dedicated", "cores": 4, "memory_mb": 2048}, timeout=360),
            client.worker.call_args_list[1],
        )

    def test_dedicated_capacity_allows_cpu_load_and_blocks_exhaustion(self):
        client = self.make_client(profile="dedicated", storage="project", sudo=True)
        # Low idle, high io_wait, and saturated CPU PSI are admitted on dedicated hosts.
        client.call = Mock(return_value=self.capacity_text(
            idle=5, wait=40, si=10, so=100, mem=10000000, free=30000000,
            cpu10=95.0, cpu60=90.0, mem_full10=4.5, io_full10=14.0,
        ))
        cap = client.capacity()
        self.assertEqual("dedicated", cap["profile"])
        self.assertEqual(5, cap["idle"])
        script = client.call.call_args.args[0]
        self.assert_sudo_scoping(script)
        self.assertNotIn("sudo", script)
        self.assertIn("df -Pk /srv/hermes-android/lab", script)
        self.assertIn('test "$mem" -gt 8388608 && test "$free" -gt 20971520', script)
        self.assertNotIn('"$idle"', script)
        self.assertNotIn('"$wait"', script)

        # Exhaustion guardrails reject low RAM, low disk, swap thrash, or high mem/io full PSI.
        for kwargs, pattern in (
            ({"mem": 8388608}, "host busy"),
            ({"free": 20971520}, "host busy"),
            ({"si": 256}, "host busy"),
            ({"so": 2048}, "host busy"),
            ({"mem_full10": 5.1}, "host PSI busy"),
            ({"io_full10": 15.1}, "host PSI busy"),
        ):
            with self.subTest(exhaustion=kwargs):
                client.call = Mock(return_value=self.capacity_text(**kwargs))
                with self.assertRaisesRegex(ValueError, pattern):
                    client.capacity()

        # Shared capacity() also records profile="shared".
        shared = self.make_client(profile="shared")
        shared.call = Mock(return_value=self.capacity_text())
        self.assertEqual("shared", shared.capacity()["profile"])

    def test_update_avd_resources_preserves_other_keys_and_validates(self):
        with tempfile.TemporaryDirectory() as directory:
            avd_dir = Path(directory)
            cfg = avd_dir / "config.ini"
            cfg.write_text(
                "AvdId=Hermes_a012bcde\nhw.cpu.ncore=2\nhw.device.name=pixel_5\nhw.ramSize=1536\nshowDeviceFrame=no\n",
                encoding="utf-8",
            )
            device.update_avd_resources(avd_dir, 4, 2048)
            raw = cfg.read_bytes()
            self.assertNotIn(b"\r", raw)
            self.assertEqual(
                "AvdId=Hermes_a012bcde\nhw.cpu.ncore=4\nhw.device.name=pixel_5\nhw.ramSize=2048\nshowDeviceFrame=no\n",
                raw.decode("utf-8"),
            )
            # Missing keys are appended cleanly.
            cfg.write_text("AvdId=Hermes_a012bcde\n", encoding="utf-8")
            device.update_avd_resources(avd_dir, 6, 3072)
            self.assertEqual(
                "AvdId=Hermes_a012bcde\nhw.cpu.ncore=6\nhw.ramSize=3072\n",
                cfg.read_text(encoding="utf-8"),
            )
            for bad_cores, bad_mem in ((1, 2048), (9, 2048), (4, 1024), (4, 8192)):
                with self.subTest(bad=(bad_cores, bad_mem)), self.assertRaises(RuntimeError):
                    device.update_avd_resources(avd_dir, bad_cores, bad_mem)

    def test_busy_dedicated_and_psi_triggers_dedicated(self):
        cpu_heavy_row = {
            "idle": 5, "wait": 50, "disk_busy": 85, "available_mib": 8000,
            "swap_in_mib": 6, "swap_out_mib": 20, "project_swap": 0,
            "psi": {
                "host": {
                    "cpu_some_avg10": 95.0, "cpu_some_pct": 99.0,
                    "mem_some_avg10": 0.0, "mem_full_avg10": 0.0, "mem_full_pct": 0.0,
                    "io_some_avg10": 0.0, "io_full_avg10": 0.0, "io_full_pct": 0.0,
                },
                "cgroup": {
                    "cpu_some_avg10": 95.0,
                    "mem_full_avg10": 0.0, "mem_full_pct": 0.0,
                    "io_full_avg10": 0.0, "io_full_pct": 0.0,
                },
            },
        }
        self.assertEqual([], device.psi_triggers_dedicated(cpu_heavy_row))
        self.assertFalse(device.busy_dedicated(cpu_heavy_row))
        self.assertIn("host_cpu_psi", device.psi_triggers(cpu_heavy_row))
        self.assertTrue(device.busy(cpu_heavy_row))

        for field, value in (("available_mib", 6143), ("disk_busy", 91),
                             ("swap_in_mib", 9), ("swap_out_mib", 33)):
            with self.subTest(field=field):
                self.assertTrue(device.busy_dedicated({**cpu_heavy_row, field: value}))

        for scope, metric, val, tag in (
            ("host", "mem_full_avg10", 4.0, "host_mem_psi"),
            ("host", "io_full_avg10", 11.0, "host_io_psi"),
            ("cgroup", "mem_full_avg10", 6.0, "cgroup_mem_psi"),
            ("cgroup", "io_full_pct", 31.0, "cgroup_io_psi"),
        ):
            with self.subTest(scope=scope, metric=metric):
                mutated = {
                    **cpu_heavy_row,
                    "psi": {
                        "host": dict(cpu_heavy_row["psi"]["host"]),
                        "cgroup": dict(cpu_heavy_row["psi"]["cgroup"]),
                    },
                }
                mutated["psi"][scope][metric] = val
                self.assertIn(tag, device.psi_triggers_dedicated(mutated))
                self.assertTrue(device.busy_dedicated(mutated))

    def test_supervise_dedicated_updates_config_writes_metadata_and_guards_exhaustion(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            avd_dir = root / "avd" / "Hermes_a012bcde.avd"
            avd_dir.mkdir(parents=True)
            cfg = avd_dir / "config.ini"
            cfg.write_text("AvdId=Hermes_a012bcde\nhw.cpu.ncore=2\nhw.ramSize=1536\n", encoding="utf-8")

            base_probe = {
                "disks": {}, "time": 10.0, "idle": 1000, "wait": 0, "total": 2000,
                "available_mib": 12000, "swap_in": 0.0, "swap_out": 0.0, "ram_mib": 512,
                "project_swap": 0, "usage_usec": 0, "nr_throttled": 0, "nr_periods": 10, "throttled_usec": 0,
                "psi_host": self.psi_sample(),
                "psi_cgroup": self.psi_sample(),
            }
            cpu_only = {
                **base_probe, "time": 15.0, "idle": 1050, "total": 3000,
                "psi_host": self.psi_sample(cpu_avg10=95.0, cpu_avg60=90.0, total=4_500_000),
            }

            # Validation rejects custom resources in shared mode.
            with self.assertRaisesRegex(RuntimeError, "dedicated"):
                device.supervise(5582, 5072, "swiftshader", "shared", 4, 2048)

            # Survives high CPU-only load, updates config.ini, passes -cores/-memory, writes metadata.
            fake_proc = Mock()
            fake_proc.poll.side_effect = [None, 0]
            fake_proc.returncode = 0
            adb_mock = Mock()
            cmd_mock = Mock(side_effect=["Hermes_a012bcde", "", ""])
            with patch.multiple(
                device, create=True, ROOT=root, INSTANCE=root / ".hermes-avd-instance",
                NAME="Hermes_a012bcde", command=cmd_mock, adb=adb_mock,
                probe=Mock(side_effect=[base_probe, cpu_only]),
            ), patch.dict(device.os.environ, {"INVOCATION_ID": "a" * 32}), \
                 patch.object(device.subprocess, "Popen", return_value=fake_proc) as popen_mock, \
                 patch.object(device.time, "sleep"):
                device.supervise(5582, 5072, "swiftshader", "dedicated", 4, 2048)

            argv = popen_mock.call_args.args[0]
            self.assertEqual(["-cores", "4"], argv[argv.index("-cores"):argv.index("-cores") + 2])
            self.assertEqual(["-memory", "2048"], argv[argv.index("-memory"):argv.index("-memory") + 2])
            self.assertIn("hw.cpu.ncore=4\n", cfg.read_text(encoding="utf-8"))
            self.assertIn("hw.ramSize=2048\n", cfg.read_text(encoding="utf-8"))
            meta = device.json.loads((root / ".hermes-avd-resources.json").read_text(encoding="utf-8"))
            self.assertEqual({"profile": "dedicated", "cores": 4, "memory_mb": 2048}, meta)
            adb_mock.assert_not_called()
            self.assertFalse((root / "pressure-stop.json").exists())

            # Immediately stops on project_swap, available_mib < 4096, and severe mem PSI.
            stop_cases = (
                ("project_swap", {**cpu_only, "project_swap": 4096}, None),
                ("low_mem", {**cpu_only, "available_mib": 3500}, None),
                ("severe_mem_psi", {
                    **cpu_only,
                    "psi_host": self.psi_sample(cpu_avg10=95.0, mem_some10=15.0, mem_full10=12.0, total=4_500_000),
                }, "host_mem_psi"),
            )
            for label, bad_probe, expected_tag in stop_cases:
                with self.subTest(stop_case=label):
                    proc = Mock()
                    proc.poll.return_value = None
                    adb_kill = Mock()
                    with patch.multiple(
                        device, create=True, ROOT=root, INSTANCE=root / ".hermes-avd-instance",
                        NAME="Hermes_a012bcde",
                        command=Mock(side_effect=["Hermes_a012bcde", "", ""]),
                        adb=adb_kill,
                        probe=Mock(side_effect=[base_probe, bad_probe]),
                    ), patch.dict(device.os.environ, {"INVOCATION_ID": "a" * 32}), \
                         patch.object(device.subprocess, "Popen", return_value=proc), \
                         patch.object(device.time, "sleep"):
                        device.supervise(5582, 5072, "swiftshader", "dedicated", 4, 2048)
                    adb_kill.assert_called_once_with("emu", "kill", timeout=8, check=False)
                    proc.send_signal.assert_not_called()
                    stop_data = device.json.loads((root / "pressure-stop.json").read_text(encoding="utf-8"))
                    if expected_tag:
                        self.assertIn(expected_tag, stop_data["psi_triggers"])
                        self.assertNotIn("host_cpu_psi", stop_data["psi_triggers"])

    def test_wait_and_test_reports_include_effective_resources(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            group = root / "cgroup"
            group.mkdir()
            (group / "cpu.max").write_text("max 100000\n", encoding="utf-8")
            (group / "memory.max").write_text("max\n", encoding="utf-8")

            with patch.multiple(
                device, create=True, ROOT=root, GROUP=group, NAME="Hermes_a012bcde", SERIAL="emulator-5582",
                check_device=Mock(),
            ), patch.object(device.os, "cpu_count", return_value=16):
                waited = device.destination("wait", {"profile": "dedicated", "cores": 4, "memory_mb": 2048})
                self.assertEqual(
                    {
                        "ready": True, "name": "Hermes_a012bcde", "serial": "emulator-5582",
                        "profile": "dedicated", "guest_vcpu": 4, "guest_memory_mb": 2048,
                        "host_visible_cpus": 16, "cgroup_cpu_max": "max 100000",
                        "cgroup_memory_max": "max",
                    },
                    waited,
                )
                # Empty wait payload defaults to shared/2/1536 when no metadata file exists.
                default_waited = device.destination("wait", {})
                self.assertEqual("shared", default_waited["profile"])
                self.assertEqual(2, default_waited["guest_vcpu"])
                self.assertEqual(1536, default_waited["guest_memory_mb"])

                # Partial wait payload with custom cores fails closed under default shared profile.
                with self.assertRaisesRegex(RuntimeError, "dedicated"):
                    device.destination("wait", {"cores": 4})

                # Persist metadata and verify both wait({}) and test() report actual running resources.
                (root / ".hermes-avd-resources.json").write_text(
                    device.json.dumps({"profile": "dedicated", "cores": 6, "memory_mb": 3072}),
                    encoding="utf-8",
                )
                persisted_waited = device.destination("wait", {})
                self.assertEqual("dedicated", persisted_waited["profile"])
                self.assertEqual(6, persisted_waited["guest_vcpu"])
                self.assertEqual(3072, persisted_waited["guest_memory_mb"])

                (root / "installed.json").write_text(
                    device.json.dumps({"apks": ["a" * 64, "b" * 64]}), encoding="utf-8"
                )
                fake_proc = Mock()
                fake_proc.poll.return_value = 0
                fake_proc.returncode = 0
                with patch.multiple(
                    device, create=True,
                    installed_digest=Mock(side_effect=["a" * 64, "b" * 64]),
                    offline_display=Mock(return_value={"width": 390}),
                    probe=Mock(return_value={"time": 1.0}),
                    ADB=["adb"],
                ), patch.object(device.subprocess, "Popen", return_value=fake_proc):
                    report = device.test({
                        "classes": ["OneTest"], "width": 390, "font_scale": 1.0,
                        "night": "no", "timeout": 60,
                    })
                self.assertEqual("dedicated", report["profile"])
                self.assertEqual(6, report["guest_vcpu"])
                self.assertEqual(3072, report["guest_memory_mb"])
                self.assertEqual(16, report["host_visible_cpus"])
                self.assertEqual("max 100000", report["cgroup_cpu_max"])
                self.assertEqual("max", report["cgroup_memory_max"])
                self.assertNotIn("vcpu", report)
                self.assertNotIn("avd_memory_mb", report)
                self.assertNotIn("visible_cpus", report)
                self.assertNotIn("cpu_max", report)
                self.assertNotIn("memory_max", report)

                # Missing cgroup files report None instead of crashing.
                (group / "cpu.max").unlink()
                (group / "memory.max").unlink()
                eff = device.effective_resources("dedicated", 4, 2048)
                self.assertIsNone(eff["cgroup_cpu_max"])
                self.assertIsNone(eff["cgroup_memory_max"])

    def test_call_streams_large_scripts_via_bash_es_stdin(self):
        client = self.make_client(profile="dedicated", storage="project", sudo=True)
        large_script = "echo " + ("x" * 40000)
        with patch.object(
            lab.subprocess, "run", return_value=SimpleNamespace(returncode=0, stdout=b"ok\n")
        ) as mock_run:
            self.assertEqual("ok", client.call(large_script))
            cmd = mock_run.call_args.args[0]
            self.assertEqual("bash -es", cmd[-1])
            self.assertTrue(all(len(part) < 1000 for part in cmd))
            self.assertEqual(
                ("set -euo pipefail\n" + large_script).encode("utf-8"),
                mock_run.call_args.kwargs["input"],
            )

        with patch.object(
            lab.subprocess, "run", return_value=SimpleNamespace(returncode=0, stdout=b"ok\n")
        ) as mock_run:
            self.assertEqual("ok", client.call("echo ok", data=b"payload"))
            cmd = mock_run.call_args.args[0]
            self.assertTrue(cmd[-1].startswith("bash -ec "))
            self.assertIn("echo ok", cmd[-1])
            self.assertEqual(b"payload", mock_run.call_args.kwargs["input"])

        client.capacity = Mock(return_value={})
        client.call = Mock()
        client.worker = Mock(return_value={"ready": True})
        client.init()
        self.assertIn("</dev/null sudo -n systemd-run ", client.call.call_args.args[0])
        client.resume()
        self.assertIn("</dev/null sudo -n systemd-run ", client.call.call_args.args[0])
        with patch.object(lab, "source", return_value=""):
            client.start("unlimited", "swangle", 4, 2048)
        self.assertIn("</dev/null sudo -n systemd-run ", client.call.call_args.args[0])

    def test_probe_handles_missing_io_stat_and_throttle_counters(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            group = root / "cgroup"
            group.mkdir()
            (group / "memory.current").write_text("104857600\n", encoding="utf-8")
            (group / "memory.swap.current").write_text("0\n", encoding="utf-8")
            (group / "cpu.stat").write_text("usage_usec 1000000\n", encoding="utf-8")

            real_path = Path
            stat_line = "cpu  100 0 100 1000 50 0 0 0\n"
            mem_text = "MemAvailable: 33554432 kB\n"
            vm_text = "pswpin 0\npswpout 0\n"

            class FakeProbePath:
                def __init__(self, value):
                    self._p = real_path(value)
                    self._s = str(value).replace("\\", "/")

                def __fspath__(self):
                    return str(self._p)

                def __truediv__(self, other):
                    return FakeProbePath(self._s.rstrip("/") + "/" + str(other).lstrip("/"))

                def is_file(self):
                    return self._p.is_file()

                def read_text(self):
                    if self._s == "/proc/stat":
                        return stat_line
                    if self._s == "/proc/meminfo":
                        return mem_text
                    if self._s == "/proc/vmstat":
                        return vm_text
                    return self._p.read_text()

            psi = self.psi_sample()
            with patch.multiple(
                device, create=True, GROUP=group, Path=FakeProbePath,
                read_psi_sources=Mock(return_value=psi),
            ), patch.object(device.os, "sysconf", return_value=4096, create=True), \
                 patch.object(device.os, "getloadavg", return_value=(1.0, 1.0, 1.0), create=True):
                before = device.probe()
                after = {**before, "time": before["time"] + 5.0, "usage_usec": before["usage_usec"] + 500000}
            self.assertEqual({}, before["disks"])
            row = device.interval(before, after)
            self.assertIsNone(row["disk_busy"])
            self.assertEqual(0, row["throttled_periods"])
            self.assertEqual(0, row["periods"])
            self.assertEqual(0.0, row["throttled_thread_seconds"])

    def test_stop_handles_failed_or_inactive_avd_with_zero_main_pid(self):
        client = self.make_client(profile="dedicated", storage="project", sudo=True)
        for active_state in ("failed", "inactive"):
            with self.subTest(active_state=active_state):
                unit_rows = "\n".join([
                    "AnchorPID=212",
                    f"ActiveState={active_state}",
                    "MainPID=0",
                    "InvocationID=00000000000000000000000000000000",
                    f"Id={client.avd}",
                    "Transient=yes",
                    "DynamicUser=yes",
                    f"User={client.name}",
                    f"ControlGroup=/system.slice/{client.avd}",
                    f"BindsTo={client.anchor}",
                    "NetworkNamespacePath=/proc/212/ns/net",
                    "KillMode=control-group",
                    "Restart=no",
                ])
                client.call = Mock(side_effect=[unit_rows, ""])
                client.worker = Mock()
                self.assertEqual({"lab": client.name, "stopped": True}, client.stop())
                client.worker.assert_not_called()
                self.assertEqual(2, client.call.call_count)
                self.assertIn("ActiveState,", client.call.call_args_list[0].args[0])
                wait_script = client.call.call_args_list[1].args[0]
                self.assert_sudo_scoping(wait_script)
                self.assertIn(f"test ! -d /sys/fs/cgroup/system.slice/{client.avd}", wait_script)

        # Unknown ActiveState still fails closed.
        bad_rows = "\n".join([
            "AnchorPID=212",
            "ActiveState=reloading",
            "MainPID=0",
            "InvocationID=00000000000000000000000000000000",
            f"Id={client.avd}",
            "Transient=yes",
            "DynamicUser=yes",
            f"User={client.name}",
            f"ControlGroup=/system.slice/{client.avd}",
            f"BindsTo={client.anchor}",
            "NetworkNamespacePath=/proc/212/ns/net",
            "KillMode=control-group",
            "Restart=no",
        ])
        client.call = Mock(return_value=bad_rows)
        client.worker = Mock()
        with self.assertRaisesRegex(ValueError, "unverified emulator unit"):
            client.stop()
        client.worker.assert_not_called()

    def test_metadata_and_config_symlinks_and_temp_cleanup(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            meta = root / ".hermes-avd-resources.json"

            # Non-dict JSON fails closed.
            meta.write_text('["dedicated", 4, 2048]\n', encoding="utf-8")
            with patch.multiple(device, create=True, ROOT=root):
                with self.assertRaisesRegex(RuntimeError, "invalid AVD resource metadata"):
                    device._load_avd_resources()

            # Symlinked metadata fails closed without reading target.
            fake_meta = Mock()
            fake_meta.is_symlink.return_value = True
            fake_root = Mock()
            fake_root.__truediv__ = Mock(return_value=fake_meta)
            with patch.multiple(device, create=True, ROOT=fake_root):
                with self.assertRaisesRegex(RuntimeError, "linked AVD resource metadata"):
                    device._load_avd_resources()

            # Symlinked config.ini fails closed in both update_avd_resources() and supervise().
            avd_dir = root / "avd" / "Hermes_a012bcde.avd"
            avd_dir.mkdir(parents=True)
            cfg = avd_dir / "config.ini"
            cfg.write_text("AvdId=Hermes_a012bcde\n", encoding="utf-8")

            fake_cfg = Mock()
            fake_cfg.is_symlink.return_value = True
            fake_cfg.is_file.return_value = False
            with patch.object(device, "Path") as mock_path:
                mock_path.return_value.__truediv__.return_value = fake_cfg
                with self.assertRaisesRegex(RuntimeError, "missing or linked AVD config"):
                    device.update_avd_resources(avd_dir, 4, 2048)

            real_path = Path

            class SymlinkConfigPath:
                def __init__(self, value):
                    self._p = real_path(value)
                    self._s = str(value).replace("\\", "/")

                def __fspath__(self):
                    return str(self._p)

                def __truediv__(self, other):
                    return SymlinkConfigPath(self._s.rstrip("/") + "/" + str(other).lstrip("/"))

                def is_symlink(self):
                    return self._s.endswith("/config.ini")

                def is_file(self):
                    return False

                def unlink(self, missing_ok=False):
                    self._p.unlink(missing_ok=missing_ok)

            with patch.multiple(
                device, create=True, ROOT=SymlinkConfigPath(root),
                INSTANCE=root / ".hermes-avd-instance", NAME="Hermes_a012bcde",
                command=Mock(side_effect=["Hermes_a012bcde", ""]),
                Path=SymlinkConfigPath,
            ), patch.dict(device.os.environ, {"INVOCATION_ID": "a" * 32}):
                with self.assertRaisesRegex(RuntimeError, "missing or linked AVD config"):
                    device.supervise(5582, 5072, "swiftshader", "dedicated", 4, 2048)

            # Failed os.replace cleans up temp file in update_avd_resources().
            with patch.object(device.os, "replace", side_effect=OSError("replace failed")):
                with self.assertRaises(OSError):
                    device.update_avd_resources(avd_dir, 4, 2048)
            self.assertEqual(["config.ini"], sorted(p.name for p in avd_dir.iterdir()))

            # Failed os.replace cleans up meta temp file in supervise().
            real_replace = device.os.replace
            calls = []

            def fail_second_replace(src, dst):
                calls.append(dst)
                if len(calls) == 2:
                    raise OSError("meta replace failed")
                return real_replace(src, dst)

            meta.unlink(missing_ok=True)
            with patch.multiple(
                device, create=True, ROOT=root, INSTANCE=root / ".hermes-avd-instance",
                NAME="Hermes_a012bcde",
                command=Mock(side_effect=["Hermes_a012bcde", ""]),
            ), patch.dict(device.os.environ, {"INVOCATION_ID": "a" * 32}), \
                 patch.object(device.os, "replace", side_effect=fail_second_replace):
                with self.assertRaises(OSError):
                    device.supervise(5582, 5072, "swiftshader", "dedicated", 4, 2048)
            self.assertEqual(
                [".hermes-avd-instance", "avd"],
                sorted(p.name for p in root.iterdir()),
            )


class ColdStartTests(unittest.TestCase):
    COMPOSER_XML_TEMPLATE = (
        "UI hierchary dumped to: /data/local/tmp/cold_ui.xml\n"
        "<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>\n"
        "<hierarchy rotation='0'>\n"
        "{nodes}\n"
        "</hierarchy>\n"
    )

    def _xml(self, nodes):
        return self.COMPOSER_XML_TEMPLATE.format(nodes=nodes)

    def test_cli_cold_start_defaults_and_bounds(self):
        base_argv = [
            "lab.py", "--host", "lab.invalid", "--session", "a012bcde",
            "--port", "5582", "--adb", "5072",
        ]
        with patch.object(lab.Lab, "worker", return_value={"mode": "ok"}) as mock_worker, \
             patch.object(lab.sys, "argv", [*base_argv, "cold-start"]), \
             patch("builtins.print"):
            self.assertEqual(0, lab.main())
            mock_worker.assert_called_once_with(
                "cold-start",
                {"runs": 3, "width": 390, "font_scale": 1, "night": "no", "timeout": 120},
                timeout=690,
            )

        with patch.object(lab.Lab, "worker", return_value={"mode": "ok"}) as mock_worker, \
             patch.object(lab.sys, "argv", [
                 *base_argv, "cold-start", "--runs", "5", "--width", "412",
                 "--font-scale", "1.15", "--night", "yes", "--timeout", "90",
             ]), \
             patch("builtins.print"):
            self.assertEqual(0, lab.main())
            mock_worker.assert_called_once_with(
                "cold-start",
                {"runs": 5, "width": 412, "font_scale": 1.15, "night": "yes", "timeout": 90},
                timeout=840,
            )

        # Caps worker timeout safely under systemd-run RuntimeMaxSec=1200.
        with patch.object(lab.Lab, "worker", return_value={"mode": "ok"}) as mock_worker, \
             patch.object(lab.sys, "argv", [*base_argv, "cold-start", "--runs", "10", "--timeout", "600"]), \
             patch("builtins.print"):
            self.assertEqual(0, lab.main())
            self.assertEqual(1180, mock_worker.call_args.kwargs["timeout"])

        for bad_args, pattern in (
            (["--runs", "0"], "runs must be between 1 and 10"),
            (["--runs", "11"], "runs must be between 1 and 10"),
            (["--timeout", "9"], "timeout must be between 10 and 600"),
            (["--timeout", "601"], "timeout must be between 10 and 600"),
            (["--width", "279"], "unsupported display settings"),
            (["--font-scale", "2.5"], "unsupported display settings"),
        ):
            with self.subTest(bad_args=bad_args), \
                 patch.object(lab.sys, "argv", [*base_argv, "cold-start", *bad_args]), \
                 self.assertRaisesRegex(ValueError, pattern):
                lab.main()

        for rejected in (["--night", "auto"], ["--output", "/tmp/evil.json"], ["extra"]):
            with self.subTest(rejected=rejected), \
                 patch.object(lab.sys, "argv", [*base_argv, "cold-start", *rejected]), \
                 patch.object(lab.sys, "stderr", io.StringIO()), \
                 self.assertRaises(SystemExit) as ctx:
                lab.main()
            self.assertEqual(2, ctx.exception.code)

    def test_parse_am_start_variants_and_errors(self):
        full = (
            "Starting: Intent { cmp=app.hermes.android.debug/app.hermes.android.MainActivity }\n"
            "Status: ok\n"
            "LaunchState: COLD\n"
            "Activity: app.hermes.android.debug/app.hermes.android.MainActivity\n"
            "TotalTime: 1420\n"
            "WaitTime: 1455\n"
            "ThisTime: 1420\n"
            "Complete\n"
        )
        self.assertEqual(
            {
                "status": "ok",
                "launch_state": "COLD",
                "activity": "app.hermes.android.debug/app.hermes.android.MainActivity",
                "total_time_ms": 1420,
                "wait_time_ms": 1455,
                "this_time_ms": 1420,
            },
            device.parse_am_start(full),
        )
        without_this = full.replace("ThisTime: 1420\n", "")
        self.assertIsNone(device.parse_am_start(without_this)["this_time_ms"])
        for bad, pattern in (
            (full.replace("LaunchState: COLD\n", ""), "missing LaunchState"),
            (full.replace("TotalTime: 1420", "TotalTime: fast"), "invalid am start TotalTime"),
            (full.replace("WaitTime: 1455\n", ""), "missing WaitTime"),
            (full.replace("Status: ok\n", ""), "missing Status"),
        ):
            with self.subTest(pattern=pattern), self.assertRaisesRegex(RuntimeError, pattern):
                device.parse_am_start(bad)

    def test_composer_xml_matcher_includes_placeholders_and_excludes_local_draft(self):
        for placeholder in ("发消息", "输入下一条消息", "保存草稿", "发消息，@ 成员"):
            with self.subTest(placeholder=placeholder):
                child_xml = self._xml(
                    f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
                    f'enabled="true" focused="false" password="false" text="" bounds="[40,1400][740,1520]">'
                    f'<node class="android.widget.TextView" package="{device.PACKAGE}" '
                    f'text="{placeholder}" bounds="[40,1400][300,1520]" />'
                    f'</node>'
                )
                node = device.find_composer_node(child_xml)
                self.assertIsNotNone(node)
                self.assertEqual((40, 1400, 740, 1520), node["bounds"])
                self.assertEqual((390, 1460), node["center"])
                self.assertEqual(placeholder, node["matched_placeholder"])

                attr_xml = self._xml(
                    f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
                    f'enabled="true" focused="false" password="false" content-desc="{placeholder}" '
                    f'bounds="[20,1000][620,1100]" />'
                )
                self.assertEqual((320, 1050), device.find_composer_node(attr_xml)["center"])

        # local-cached-draft ("输入草稿") must always be excluded, alone or beside a real composer.
        draft_only = self._xml(
            f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
            f'enabled="true" focused="true" password="false" resource-id="local-cached-draft" '
            f'text="" bounds="[40,1400][740,1520]">'
            f'<node class="android.widget.TextView" package="{device.PACKAGE}" '
            f'text="输入草稿" bounds="[40,1400][220,1520]" />'
            f'</node>'
        )
        self.assertIsNone(device.find_composer_node(draft_only))
        self.assertIsNone(device.find_focused_composer_node(draft_only, target_bounds=(40, 1400, 740, 1520)))

        both_xml = self._xml(
            f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
            f'enabled="true" focused="false" password="false" text="输入草稿" bounds="[40,100][740,200]" />'
            f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
            f'enabled="true" focused="false" password="false" text="" bounds="[40,1400][740,1520]">'
            f'<node class="android.widget.TextView" package="{device.PACKAGE}" '
            f'text="发消息" bounds="[40,1400][200,1520]" />'
            f'</node>'
        )
        self.assertEqual((390, 1460), device.find_composer_node(both_xml)["center"])

        # Disabled, password, foreign-package, invalid-bounds, ambiguous, and unsafe XML are rejected.
        rejected_cases = [
            f'<node class="android.widget.EditText" package="{device.PACKAGE}" enabled="false" password="false" text="发消息" bounds="[0,0][100,100]" />',
            f'<node class="android.widget.EditText" package="{device.PACKAGE}" enabled="true" password="true" text="发消息" bounds="[0,0][100,100]" />',
            '<node class="android.widget.EditText" package="other.pkg" enabled="true" password="false" text="发消息" bounds="[0,0][100,100]" />',
            f'<node class="android.widget.EditText" package="{device.PACKAGE}" enabled="true" password="false" text="发消息" bounds="[100,100][100,200]" />',
            (
                f'<node class="android.widget.EditText" package="{device.PACKAGE}" enabled="true" password="false" text="发消息" bounds="[0,0][100,100]" />'
                f'<node class="android.widget.EditText" package="{device.PACKAGE}" enabled="true" password="false" text="发消息" bounds="[0,200][100,300]" />'
            ),
        ]
        for nodes in rejected_cases:
            with self.subTest(nodes=nodes[:60]):
                self.assertIsNone(device.find_composer_node(self._xml(nodes)))

        for unsafe_xml in (
            '<!DOCTYPE hierarchy><hierarchy></hierarchy>',
            '<!ENTITY xxe SYSTEM "file:///etc/passwd"><hierarchy></hierarchy>',
            '<hierarchy><node text="<!entity bad>"/></hierarchy>',
        ):
            with self.subTest(unsafe_xml=unsafe_xml), self.assertRaisesRegex(RuntimeError, "unsafe XML construct"):
                device.find_composer_node(unsafe_xml)

        # Focus matches after IME shrinks viewport (y shifted, x bounds preserved).
        focused_shifted = self._xml(
            f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
            f'enabled="true" focused="true" password="false" text="" bounds="[44,820][736,920]" />'
        )
        self.assertIsNotNone(
            device.find_focused_composer_node(focused_shifted, target_bounds=(40, 1400, 740, 1520))
        )
        self.assertIsNone(
            device.find_focused_composer_node(
                focused_shifted.replace('focused="true"', 'focused="false"'),
                target_bounds=(40, 1400, 740, 1520),
            )
        )

        # Text verification checks EditText's own text attribute and ignores local-cached-draft.
        verified_xml = self._xml(
            f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
            f'enabled="true" focused="true" password="false" text="perf-probe" bounds="[40,820][740,920]" />'
        )
        self.assertIsNotNone(device.find_composer_with_text(verified_xml, "perf-probe"))
        descendant_only_xml = self._xml(
            f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
            f'enabled="true" focused="true" password="false" text="" bounds="[40,820][740,920]">'
            f'<node class="android.widget.TextView" package="{device.PACKAGE}" text="perf-probe" bounds="[40,820][200,920]" />'
            f'</node>'
        )
        self.assertIsNone(device.find_composer_with_text(descendant_only_xml, "perf-probe"))
        draft_probe_xml = self._xml(
            f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
            f'enabled="true" focused="true" password="false" text="perf-probe" bounds="[40,820][740,920]">'
            f'<node class="android.widget.TextView" package="{device.PACKAGE}" text="输入草稿" bounds="[40,820][200,920]" />'
            f'</node>'
        )
        self.assertIsNone(device.find_composer_with_text(draft_probe_xml, "perf-probe"))

    def _inst_outcome(self, method, code=0):
        cls, test = method.split("#")
        full_cls = "app.hermes.android." + cls
        return (
            f"INSTRUMENTATION_STATUS: class={full_cls}\n"
            f"INSTRUMENTATION_STATUS: test={test}\n"
            "INSTRUMENTATION_STATUS: numtests=1\n"
            "INSTRUMENTATION_STATUS_CODE: 1\n"
            f"INSTRUMENTATION_STATUS: class={full_cls}\n"
            f"INSTRUMENTATION_STATUS: test={test}\n"
            "INSTRUMENTATION_STATUS: numtests=1\n"
            f"INSTRUMENTATION_STATUS_CODE: {code}\n"
            "INSTRUMENTATION_CODE: -1\n"
        )

    def _inst_pass(self, method):
        return self._inst_outcome(method, 0)

    def _am_start_out(self, launch_state="COLD", status="ok"):
        return (
            f"Status: {status}\n"
            f"LaunchState: {launch_state}\n"
            "TotalTime: 980\n"
            "WaitTime: 1010\n"
            "ThisTime: 980\n"
            "Complete\n"
        )

    def test_cold_start_orchestration_metrics_and_finally_cleanup_order(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            group = root / "cgroup"
            group.mkdir()
            (group / "cpu.max").write_text("max 100000\n", encoding="utf-8")
            (group / "memory.max").write_text("max\n", encoding="utf-8")
            (root / "installed.json").write_text(
                device.json.dumps({"apks": ["a" * 64, "b" * 64]}), encoding="utf-8"
            )
            (root / ".hermes-avd-resources.json").write_text(
                device.json.dumps({"profile": "dedicated", "cores": 4, "memory_mb": 2048}),
                encoding="utf-8",
            )

            visible_xml = self._xml(
                f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
                f'enabled="true" focused="false" password="false" text="" bounds="[40,1400][740,1520]">'
                f'<node class="android.widget.TextView" package="{device.PACKAGE}" '
                f'text="发消息" bounds="[40,1400][200,1520]" />'
                f'</node>'
            )
            focused_xml = self._xml(
                f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
                f'enabled="true" focused="true" password="false" text="" bounds="[40,840][740,960]">'
                f'<node class="android.widget.TextView" package="{device.PACKAGE}" '
                f'text="发消息" bounds="[40,840][200,960]" />'
                f'</node>'
            )
            typed_xml_1 = self._xml(
                f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
                f'enabled="true" focused="true" password="false" text="perf-probe-1" bounds="[40,840][740,960]" />'
            )
            typed_xml_2 = self._xml(
                f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
                f'enabled="true" focused="true" password="false" text="perf-probe-2" bounds="[40,840][740,960]" />'
            )

            calls = []
            pid_seq = iter(["", "1234", "", "5678"])
            dump_seq = iter([visible_xml, focused_xml, typed_xml_1, visible_xml, focused_xml, typed_xml_2])
            expected_probes = iter(["perf-probe-1", "perf-probe-2"])

            def fake_adb(*args, **kwargs):
                calls.append(("adb", args))
                if args[:4] == ("shell", "-n", "pidof", device.PACKAGE):
                    return next(pid_seq)
                raise AssertionError(f"unexpected adb call: {args}")

            def fake_shell(*args, **kwargs):
                calls.append(("shell", args))
                if args[0] == "am" and args[1] == "instrument":
                    return self._inst_pass(args[6].removeprefix("app.hermes.android."))
                if args[:2] == ("am", "force-stop"):
                    return ""
                if args[:2] == ("am", "start"):
                    return self._am_start_out("COLD")
                if "uiautomator dump" in args[0]:
                    return next(dump_seq)
                if args[:2] == ("input", "tap"):
                    self.assertEqual(("input", "tap", "390", "1460"), args)
                    return ""
                if args[:2] == ("input", "text"):
                    self.assertEqual(("input", "text", next(expected_probes)), args)
                    return ""
                if args[:2] == ("rm", "-f"):
                    self.assertEqual(device.COLD_START_UI_XML, args[2])
                    return ""
                raise AssertionError(f"unexpected shell call: {args}")

            clock = {"t": 100.0}

            def fake_monotonic():
                clock["t"] += 0.1
                return clock["t"]

            with patch.multiple(
                device, create=True, ROOT=root, GROUP=group, SERIAL="emulator-5582",
                installed_digest=Mock(side_effect=["a" * 64, "b" * 64]),
                offline_display=Mock(return_value={"width": 390, "offline": True}),
                check_device=Mock(),
                adb=fake_adb,
                shell=fake_shell,
            ), patch.object(device.os, "cpu_count", return_value=16), \
                 patch.object(device.time, "monotonic", side_effect=fake_monotonic), \
                 patch.object(device.time, "sleep"):
                result = device.destination(
                    "cold-start",
                    {"runs": 2, "width": 390, "font_scale": 1.0, "night": "no", "timeout": 60},
                )

            self.assertEqual("out_of_process_cold_start_offline_synthetic", result["mode"])
            self.assertEqual("dedicated", result["profile"])
            self.assertEqual(4, result["guest_vcpu"])
            self.assertEqual(2048, result["guest_memory_mb"])
            self.assertEqual(16, result["host_visible_cpus"])
            self.assertEqual("max 100000", result["cgroup_cpu_max"])
            self.assertEqual("max", result["cgroup_memory_max"])
            self.assertEqual(34, result["api"])
            self.assertEqual("x86_64", result["abi"])
            self.assertEqual({"width": 390, "offline": True}, result["display"])
            self.assertEqual(2, len(result["runs"]))
            for idx, run in enumerate(result["runs"], start=1):
                self.assertEqual(idx, run["run_index"])
                self.assertEqual(f"perf-probe-{idx}", run["probe_text"])
                self.assertTrue(run["process_was_dead_before_start"])
                self.assertEqual("COLD", run["am_start"]["launch_state"])
                self.assertEqual(3, run["uiautomator_dump_count"])
                self.assertGreater(run["uiautomator_overhead_ms"], 0.0)
                self.assertLessEqual(run["cold_to_composer_visible_ms"], run["cold_to_composer_focused_ms"])
                self.assertLessEqual(run["cold_to_composer_focused_ms"], run["cold_to_composer_input_verified_ms"])
                self.assertIsNone(run["gateway_ready_ms"])
                self.assertTrue(run["offline_mode"])

            # Verify per-run force-stop -> clear -> seed -> force-stop reset and finally cleanup order.
            shell_calls = [args for kind, args in calls if kind == "shell"]
            inst_calls = [args for args in shell_calls if args[:2] == ("am", "instrument")]
            inst_methods = [args[6].removeprefix("app.hermes.android.") for args in inst_calls]
            self.assertEqual(
                [
                    "ColdStartSeedHelperTest#clearOfflineAccount",
                    "ColdStartSeedHelperTest#seedOfflineAccount",
                    "ColdStartSeedHelperTest#clearOfflineAccount",
                    "ColdStartSeedHelperTest#seedOfflineAccount",
                    "ColdStartSeedHelperTest#clearOfflineAccount",
                ],
                inst_methods,
            )
            for args in inst_calls:
                self.assertEqual(("-e", "coldStartSeed", "true"), args[7:10])
                self.assertEqual(
                    device.TEST_PACKAGE + "/androidx.test.runner.AndroidJUnitRunner",
                    args[10],
                )
            self.assertEqual(("am", "force-stop", device.PACKAGE), shell_calls[0])
            self.assertIn("ColdStartSeedHelperTest#clearOfflineAccount", shell_calls[1][6])
            self.assertIn("ColdStartSeedHelperTest#seedOfflineAccount", shell_calls[2][6])
            self.assertEqual(("am", "force-stop", device.PACKAGE), shell_calls[3])
            self.assertEqual(("am", "force-stop", device.PACKAGE), shell_calls[-3])
            self.assertEqual(("rm", "-f", device.COLD_START_UI_XML), shell_calls[-2])
            self.assertIn("ColdStartSeedHelperTest#clearOfflineAccount", shell_calls[-1][6])

    def test_cold_start_retries_transient_ui_dumps_and_fails_on_unsafe_xml(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            group = root / "cgroup"
            group.mkdir()
            (root / "installed.json").write_text(
                device.json.dumps({"apks": ["a" * 64, "b" * 64]}), encoding="utf-8"
            )
            inputs = {"runs": 1, "width": 390, "font_scale": 1.0, "night": "no", "timeout": 30}
            visible_xml = self._xml(
                f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
                f'enabled="true" focused="false" password="false" text="" bounds="[40,1400][740,1520]">'
                f'<node class="android.widget.TextView" package="{device.PACKAGE}" '
                f'text="发消息" bounds="[40,1400][200,1520]" />'
                f'</node>'
            )
            focused_xml = self._xml(
                f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
                f'enabled="true" focused="true" password="false" text="" bounds="[40,840][740,960]" />'
            )
            typed_xml = self._xml(
                f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
                f'enabled="true" focused="true" password="false" text="perf-probe-1" bounds="[40,840][740,960]" />'
            )
            dump_outcomes = iter([
                RuntimeError("adb exited 1"),
                "no hierarchy here",
                "<hierarchy><node",
                visible_xml,
                focused_xml,
                typed_xml,
            ])

            def fake_shell(*args, **kwargs):
                if args[:2] == ("am", "instrument"):
                    return self._inst_pass(args[6].removeprefix("app.hermes.android."))
                if args[:2] == ("am", "start"):
                    return self._am_start_out("COLD")
                if "uiautomator dump" in args[0]:
                    item = next(dump_outcomes)
                    if isinstance(item, Exception):
                        raise item
                    return item
                return ""

            pids = iter(["", "1234"])
            clock = {"t": 10.0}

            def fake_monotonic():
                clock["t"] += 0.1
                return clock["t"]

            with patch.multiple(
                device, create=True, ROOT=root, GROUP=group, SERIAL="emulator-5582",
                installed_digest=Mock(side_effect=["a" * 64, "b" * 64]),
                offline_display=Mock(return_value={"width": 390}),
                adb=Mock(side_effect=lambda *a, **k: next(pids)),
                shell=fake_shell,
            ), patch.object(device.time, "monotonic", side_effect=fake_monotonic), \
                 patch.object(device.time, "sleep"):
                result = device.cold_start(inputs)
            self.assertEqual(6, result["runs"][0]["uiautomator_dump_count"])
            self.assertGreater(result["runs"][0]["uiautomator_overhead_ms"], 0.0)

            # Unsafe XML aborts immediately without retrying.
            unsafe_dumps = 0

            def unsafe_shell(*args, **kwargs):
                nonlocal unsafe_dumps
                if args[:2] == ("am", "instrument"):
                    return self._inst_pass(args[6].removeprefix("app.hermes.android."))
                if args[:2] == ("am", "start"):
                    return self._am_start_out("COLD")
                if "uiautomator dump" in args[0]:
                    unsafe_dumps += 1
                    return '<!ENTITY bad "boom"><hierarchy></hierarchy>'
                return ""

            pids = iter(["", "1234"])
            clock["t"] = 10.0
            with patch.multiple(
                device, create=True, ROOT=root, GROUP=group, SERIAL="emulator-5582",
                installed_digest=Mock(side_effect=["a" * 64, "b" * 64]),
                offline_display=Mock(return_value={"width": 390}),
                adb=Mock(side_effect=lambda *a, **k: next(pids)),
                shell=unsafe_shell,
            ), patch.object(device.time, "monotonic", side_effect=fake_monotonic), \
                 patch.object(device.time, "sleep"):
                with self.assertRaisesRegex(RuntimeError, "unsafe XML construct"):
                    device.cold_start(inputs)
            self.assertEqual(1, unsafe_dumps)

    def test_cold_start_guards_dead_pid_cold_state_and_cleanup_errors(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            group = root / "cgroup"
            group.mkdir()
            (root / "installed.json").write_text(
                device.json.dumps({"apks": ["a" * 64, "b" * 64]}), encoding="utf-8"
            )
            inputs = {"runs": 1, "width": 390, "font_scale": 1.0, "night": "no", "timeout": 10}

            def run_case(
                pid_responses,
                am_state="COLD",
                fail_seed=False,
                fail_clear_count=None,
                fail_final_stop=False,
                recorded_inst=None,
            ):
                trace = []
                clear_calls = 0

                def fake_adb(*args, **kwargs):
                    if args[:4] == ("shell", "-n", "pidof", device.PACKAGE):
                        return pid_responses.pop(0) if len(pid_responses) > 1 else pid_responses[0]
                    raise AssertionError(f"unexpected adb: {args}")

                def fake_shell(*args, **kwargs):
                    nonlocal clear_calls
                    trace.append(args)
                    if args[0] == "am" and args[1] == "instrument":
                        if recorded_inst is not None:
                            recorded_inst.append(args)
                        method = args[6].removeprefix("app.hermes.android.")
                        if fail_seed and method.endswith("seedOfflineAccount"):
                            raise RuntimeError("seed boom")
                        if method.endswith("clearOfflineAccount"):
                            clear_calls += 1
                            if fail_clear_count is not None and clear_calls == fail_clear_count:
                                raise RuntimeError("clear boom")
                        return self._inst_pass(method)
                    if args[:2] == ("am", "force-stop"):
                        if fail_final_stop and any(c[:2] == ("am", "start") for c in trace):
                            raise RuntimeError("force-stop exited 1")
                        return ""
                    if args[:2] == ("am", "start"):
                        return self._am_start_out(am_state)
                    if args[:2] == ("rm", "-f"):
                        return ""
                    raise AssertionError(f"unexpected shell: {args}")

                clock = {"t": 0.0}

                def fake_monotonic():
                    clock["t"] += 1.0
                    return clock["t"]

                with patch.multiple(
                    device, create=True, ROOT=root, GROUP=group, SERIAL="emulator-5582",
                    installed_digest=Mock(side_effect=["a" * 64, "b" * 64]),
                    offline_display=Mock(return_value={"width": 390}),
                    adb=fake_adb,
                    shell=fake_shell,
                ), patch.object(device.time, "monotonic", side_effect=fake_monotonic), \
                     patch.object(device.time, "sleep"):
                    return device.cold_start(inputs), trace

            # Dead-PID guard rejects stubborn live process and still runs finally cleanup.
            with self.assertRaisesRegex(RuntimeError, "process still alive before cold start"):
                run_case(["999"])

            # Non-COLD launch state fails closed and still cleans up.
            with self.assertRaisesRegex(RuntimeError, "expected LaunchState=COLD"):
                run_case(["", "1234"], am_state="WARM")

            # Missing post-start PID fails closed.
            with self.assertRaisesRegex(RuntimeError, "app process not running after am start"):
                run_case(["", ""])

            # Cleanup failure and non-zero force-stop do not mask primary error, and preserve notes.
            with self.assertRaisesRegex(RuntimeError, "expected LaunchState=COLD") as ctx:
                run_case(["", "1234"], am_state="WARM", fail_clear_count=2, fail_final_stop=True)
            notes = getattr(ctx.exception, "__notes__", [])
            self.assertTrue(any("force-stop exited 1" in note and "clear boom" in note for note in notes))

            # Seed failure still runs finally force-stop -> rm xml -> clearOfflineAccount and notes clear failure.
            inst_after_seed_fail = []
            with self.assertRaisesRegex(RuntimeError, "seed boom") as ctx:
                run_case(["", "1234"], fail_seed=True, fail_clear_count=2, recorded_inst=inst_after_seed_fail)
            self.assertTrue(any("clear boom" in note for note in getattr(ctx.exception, "__notes__", [])))
            self.assertEqual(
                [
                    "ColdStartSeedHelperTest#clearOfflineAccount",
                    "ColdStartSeedHelperTest#seedOfflineAccount",
                    "ColdStartSeedHelperTest#clearOfflineAccount",
                ],
                [args[6].removeprefix("app.hermes.android.") for args in inst_after_seed_fail],
            )
            for args in inst_after_seed_fail:
                self.assertEqual(("-e", "coldStartSeed", "true"), args[7:10])
                self.assertEqual(
                    device.TEST_PACKAGE + "/androidx.test.runner.AndroidJUnitRunner",
                    args[10],
                )

            # Cleanup failure (and non-zero force-stop) raise when the measurement itself succeeded.
            visible_xml = self._xml(
                f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
                f'enabled="true" focused="true" password="false" text="perf-probe-1" bounds="[40,840][740,960]">'
                f'<node class="android.widget.TextView" package="{device.PACKAGE}" '
                f'text="发消息" bounds="[40,840][200,960]" />'
                f'</node>'
            )
            clear_count = 0
            started = False

            def ok_shell(*args, **kwargs):
                nonlocal clear_count, started
                if args[0] == "am" and args[1] == "instrument":
                    method = args[6].removeprefix("app.hermes.android.")
                    if method.endswith("clearOfflineAccount"):
                        clear_count += 1
                        if clear_count == 2:
                            raise RuntimeError("cleanup failed hard")
                    return self._inst_pass(method)
                if args[:2] == ("am", "force-stop") and started:
                    raise RuntimeError("force-stop exited 1")
                if args[:2] == ("am", "start"):
                    started = True
                    return self._am_start_out("COLD")
                if "uiautomator dump" in args[0]:
                    return visible_xml
                return ""

            pids = iter(["", "4321"])
            with patch.multiple(
                device, create=True, ROOT=root, GROUP=group, SERIAL="emulator-5582",
                installed_digest=Mock(side_effect=["a" * 64, "b" * 64]),
                offline_display=Mock(return_value={"width": 390}),
                adb=Mock(side_effect=lambda *a, **k: next(pids)),
                shell=ok_shell,
            ), patch.object(device.time, "sleep"):
                with self.assertRaisesRegex(
                    RuntimeError,
                    "cold-start cleanup failed: force-stop: force-stop exited 1; clear seed: cleanup failed hard",
                ):
                    device.cold_start(inputs)

    def test_run_instrumentation_method_and_cold_start_fail_closed_on_assumption_failure(self):
        # _run_instrumentation_method rejects ASSUMPTION_FAILURE (-4) and other non-pass codes.
        for code, outcome in ((-4, "assumption"), (-3, "skip"), (-2, "fail"), (-1, "error")):
            with self.subTest(code=code):
                seen = []

                def fake_shell(*args, **kwargs):
                    seen.append(args)
                    return self._inst_outcome(device.COLD_START_SEED_METHOD, code)

                with patch.object(device, "shell", side_effect=fake_shell):
                    with self.assertRaisesRegex(
                        RuntimeError,
                        rf"instrumentation ColdStartSeedHelperTest#seedOfflineAccount failed "
                        rf"\(counts=\{{'{outcome}': 1\}}, status=-1\)",
                    ):
                        device._run_instrumentation_method(
                            device.COLD_START_SEED_METHOD,
                            extra_args=device.COLD_START_FIXTURE_ARGS,
                        )
                self.assertEqual(1, len(seen))
                self.assertEqual(("-e", "coldStartSeed", "true"), seen[0][7:10])

        # Also fail closed if any non-pass count or non-pass case outcome sneaks alongside pass=1.
        for label, report_override in (
            ("extra_count", {
                "complete": True, "expected": 1, "counts": {"pass": 1, "assumption": 1},
                "cases": [{"case": "app.hermes.android." + device.COLD_START_SEED_METHOD, "outcome": "pass"}],
                "runner_status": -1,
            }),
            ("case_outcome", {
                "complete": True, "expected": 1, "counts": {"pass": 1},
                "cases": [{"case": "app.hermes.android." + device.COLD_START_SEED_METHOD, "outcome": "assumption"}],
                "runner_status": -1,
            }),
            ("case_len", {
                "complete": True, "expected": 1, "counts": {"pass": 1},
                "cases": [
                    {"case": "app.hermes.android." + device.COLD_START_SEED_METHOD, "outcome": "pass"},
                    {"case": "app.hermes.android." + device.COLD_START_SEED_METHOD, "outcome": "assumption"},
                ],
                "runner_status": -1,
            }),
        ):
            with self.subTest(override=label), \
                 patch.object(device, "shell", return_value=""), \
                 patch.object(device, "parse", return_value=report_override):
                with self.assertRaisesRegex(RuntimeError, "failed"):
                    device._run_instrumentation_method(
                        device.COLD_START_SEED_METHOD,
                        extra_args=device.COLD_START_FIXTURE_ARGS,
                    )

        # Positive control: pass (0) succeeds with explicit -e coldStartSeed true.
        with patch.object(device, "shell", return_value=self._inst_pass(device.COLD_START_SEED_METHOD)) as mock_shell:
            report = device._run_instrumentation_method(
                device.COLD_START_SEED_METHOD,
                extra_args=device.COLD_START_FIXTURE_ARGS,
            )
        self.assertEqual({"pass": 1}, report["counts"])
        self.assertEqual(("-e", "coldStartSeed", "true"), mock_shell.call_args.args[7:10])

        # cold_start fails closed when seedOfflineAccount emits ASSUMPTION_FAILURE (-4) and still clears with flag.
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            group = root / "cgroup"
            group.mkdir()
            (root / "installed.json").write_text(
                device.json.dumps({"apks": ["a" * 64, "b" * 64]}), encoding="utf-8"
            )
            inputs = {"runs": 1, "width": 390, "font_scale": 1.0, "night": "no", "timeout": 10}
            inst_calls = []

            def seed_assumed_shell(*args, **kwargs):
                if args[:2] == ("am", "instrument"):
                    inst_calls.append(args)
                    method = args[6].removeprefix("app.hermes.android.")
                    code = -4 if method.endswith("seedOfflineAccount") else 0
                    return self._inst_outcome(method, code)
                return ""

            with patch.multiple(
                device, create=True, ROOT=root, GROUP=group, SERIAL="emulator-5582",
                installed_digest=Mock(side_effect=["a" * 64, "b" * 64]),
                offline_display=Mock(return_value={"width": 390}),
                adb=Mock(side_effect=AssertionError("unexpected adb")),
                shell=seed_assumed_shell,
            ):
                with self.assertRaisesRegex(
                    RuntimeError,
                    r"ColdStartSeedHelperTest#seedOfflineAccount failed.*'assumption': 1",
                ):
                    device.cold_start(inputs)
            self.assertEqual(
                [
                    "ColdStartSeedHelperTest#clearOfflineAccount",
                    "ColdStartSeedHelperTest#seedOfflineAccount",
                    "ColdStartSeedHelperTest#clearOfflineAccount",
                ],
                [args[6].removeprefix("app.hermes.android.") for args in inst_calls],
            )
            for args in inst_calls:
                self.assertEqual(("-e", "coldStartSeed", "true"), args[7:10])
                self.assertEqual(
                    device.TEST_PACKAGE + "/androidx.test.runner.AndroidJUnitRunner",
                    args[10],
                )

            # cold_start also fails closed when finally clearOfflineAccount emits ASSUMPTION_FAILURE (-4).
            visible_xml = self._xml(
                f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
                f'enabled="true" focused="true" password="false" text="perf-probe-1" bounds="[40,840][740,960]">'
                f'<node class="android.widget.TextView" package="{device.PACKAGE}" '
                f'text="发消息" bounds="[40,840][200,960]" />'
                f'</node>'
            )
            clear_count = 0
            finally_inst_calls = []

            def clear_assumed_shell(*args, **kwargs):
                nonlocal clear_count
                if args[:2] == ("am", "instrument"):
                    finally_inst_calls.append(args)
                    method = args[6].removeprefix("app.hermes.android.")
                    if method.endswith("clearOfflineAccount"):
                        clear_count += 1
                        if clear_count == 2:
                            return self._inst_outcome(method, -4)
                    return self._inst_outcome(method, 0)
                if args[:2] == ("am", "start"):
                    return self._am_start_out("COLD")
                if "uiautomator dump" in args[0]:
                    return visible_xml
                return ""

            pids = iter(["", "4321"])
            with patch.multiple(
                device, create=True, ROOT=root, GROUP=group, SERIAL="emulator-5582",
                installed_digest=Mock(side_effect=["a" * 64, "b" * 64]),
                offline_display=Mock(return_value={"width": 390}),
                adb=Mock(side_effect=lambda *a, **k: next(pids)),
                shell=clear_assumed_shell,
            ), patch.object(device.time, "sleep"):
                with self.assertRaisesRegex(
                    RuntimeError,
                    r"cold-start cleanup failed: clear seed:.*'assumption': 1",
                ):
                    device.cold_start(inputs)
            self.assertEqual(3, len(finally_inst_calls))
            for args in finally_inst_calls:
                self.assertEqual(("-e", "coldStartSeed", "true"), args[7:10])


class LoopbackColdStartTests(unittest.TestCase):
    COMPOSER_XML = (
        "UI hierchary dumped to: /data/local/tmp/cold_ui.xml\n"
        "<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>\n"
        "<hierarchy rotation='0'>\n"
        f'<node class="android.widget.EditText" package="{device.PACKAGE}" '
        'enabled="true" focused="true" password="false" text="perf-probe-1" bounds="[40,840][740,960]">'
        f'<node class="android.widget.TextView" package="{device.PACKAGE}" '
        'text="发消息" bounds="[40,840][200,960]" />'
        "</node>\n"
        "</hierarchy>\n"
    )

    def _inst_pass(self, method):
        cls, test = method.split("#")
        full_cls = "app.hermes.android." + cls
        return (
            f"INSTRUMENTATION_STATUS: class={full_cls}\n"
            f"INSTRUMENTATION_STATUS: test={test}\n"
            "INSTRUMENTATION_STATUS: numtests=1\n"
            "INSTRUMENTATION_STATUS_CODE: 1\n"
            f"INSTRUMENTATION_STATUS: class={full_cls}\n"
            f"INSTRUMENTATION_STATUS: test={test}\n"
            "INSTRUMENTATION_STATUS: numtests=1\n"
            "INSTRUMENTATION_STATUS_CODE: 0\n"
            "INSTRUMENTATION_CODE: -1\n"
        )

    def _find_openssl(self):
        found = shutil.which("openssl")
        if found:
            return found
        git_openssl = r"C:\Program Files\Git\usr\bin\openssl.exe"
        return git_openssl if os.path.isfile(git_openssl) else None

    def _create_loopback_cert(self, cert_dir):
        openssl = self._find_openssl()
        if openssl is None:
            self.skipTest("openssl binary not available on this host")
        with patch.object(device.shutil, "which", return_value=openssl):
            return device.generate_loopback_certificate(cert_dir)

    def _https_request(self, port, method, path, ssl_ctx, token=None):
        conn = http.client.HTTPSConnection("127.0.0.1", port, context=ssl_ctx, timeout=5)
        try:
            headers = {}
            if token is not None:
                headers["Authorization"] = f"Bearer {token}"
            conn.request(method, path, headers=headers)
            resp = conn.getresponse()
            body = resp.read().decode("utf-8")
            return resp.status, dict(resp.getheaders()), json.loads(body) if body else None
        finally:
            conn.close()

    def test_cli_cold_start_loopback_gateway_flag_forwarding(self):
        base_argv = [
            "lab.py", "--host", "lab.invalid", "--session", "a012bcde",
            "--port", "5582", "--adb", "5072",
        ]
        with patch.object(lab.Lab, "worker", return_value={"mode": "ok"}) as mock_worker, \
             patch.object(lab.sys, "argv", [*base_argv, "cold-start", "--loopback-gateway", "--runs", "2"]), \
             patch("builtins.print"):
            self.assertEqual(0, lab.main())
            mock_worker.assert_called_once_with(
                "cold-start",
                {
                    "runs": 2,
                    "width": 390,
                    "font_scale": 1,
                    "night": "no",
                    "timeout": 120,
                    "loopback_gateway": True,
                },
                timeout=540,
            )

    def test_generate_loopback_certificate_missing_openssl_fails_closed(self):
        with tempfile.TemporaryDirectory() as directory, \
             patch.object(device.shutil, "which", return_value=None):
            with self.assertRaisesRegex(RuntimeError, "openssl is required"):
                device.generate_loopback_certificate(directory)

    def test_loopback_https_server_auth_methods_shapes_and_ready_tracking(self):
        token = "ephemeral_loopback_token_for_unit_test_123456"
        with tempfile.TemporaryDirectory() as directory:
            cert_path, key_path = self._create_loopback_cert(directory)
            # Only cert.pem and key.pem remain after intermediate CA files are cleaned up.
            self.assertEqual({"cert.pem", "key.pem"}, {p.name for p in Path(directory).iterdir()})
            raw_pem = cert_path.read_text(encoding="utf-8")
            self.assertTrue(raw_pem.startswith("-----BEGIN CERTIFICATE-----"))
            self.assertTrue(raw_pem.strip().endswith("-----END CERTIFICATE-----"))
            self.assertLessEqual(cert_path.stat().st_size, device.MAX_LOOPBACK_CERT_BYTES)

            openssl = self._find_openssl()
            cert_dump = device.command(
                openssl, "x509", "-in", str(cert_path), "-noout", "-startdate", "-enddate", "-text",
                timeout=15,
            )
            self.assertIn("IP Address:127.0.0.1", cert_dump)
            dates = {}
            for line in cert_dump.splitlines():
                if line.startswith(("notBefore=", "notAfter=")):
                    key, val = line.split("=", 1)
                    dates[key] = datetime.datetime.strptime(
                        val.strip(), "%b %d %H:%M:%S %Y GMT"
                    ).replace(tzinfo=datetime.timezone.utc)
            now_utc = datetime.datetime.now(datetime.timezone.utc)
            self.assertLess(dates["notBefore"], now_utc)
            self.assertLess(datetime.timedelta(0), dates["notAfter"] - dates["notBefore"])
            self.assertLessEqual(dates["notAfter"] - dates["notBefore"], datetime.timedelta(hours=23))

            ssl_ctx = ssl.create_default_context(cafile=str(cert_path))
            server = device.LoopbackGatewayServer(cert_path, key_path, token)
            server.start()
            try:
                server.mark_run_start()
                self.assertIsNone(server.gateway_ready_ms())

                # Public pre-auth GET routes succeed without Authorization header.
                code, _, status_body = self._https_request(server.port, "GET", "/api/status", ssl_ctx)
                self.assertEqual(200, code)
                self.assertTrue(status_body["ok"])
                self.assertTrue(status_body["gateway_running"])
                self.assertEqual("running", status_body["gateway_state"])
                self.assertEqual("ok", status_body["overall"])

                code, _, providers_body = self._https_request(server.port, "GET", "/api/auth/providers", ssl_ctx)
                self.assertEqual(200, code)
                self.assertTrue(providers_body["ok"])
                self.assertEqual("local", providers_body["providers"][0]["name"])

                # Protected routes reject missing and wrong bearer tokens with 403.
                for path in (
                    "/api/auth/me",
                    "/api/profiles",
                    "/api/profiles/active",
                    "/api/profiles/sessions",
                    "/api/sessions",
                    f"/api/sessions/{device.LOOPBACK_SESSION_ID}/messages",
                ):
                    with self.subTest(unauth_path=path):
                        code, _, body = self._https_request(server.port, "GET", path, ssl_ctx)
                        self.assertEqual(403, code)
                        self.assertEqual({"error": "forbidden"}, body)
                        code_bad, _, _ = self._https_request(server.port, "GET", path, ssl_ctx, token="wrong-token")
                        self.assertEqual(403, code_bad)
                self.assertIsNone(server.gateway_ready_ms())

                # Mutating HTTP methods return 405 with Allow: GET regardless of token.
                for method in ("POST", "PUT", "DELETE", "PATCH"):
                    with self.subTest(method=method):
                        code, headers, body = self._https_request(
                            server.port, method, "/api/profiles", ssl_ctx, token=token
                        )
                        self.assertEqual(405, code)
                        self.assertEqual("GET", headers.get("Allow"))
                        self.assertEqual({"error": "method_not_allowed"}, body)

                # Authenticated required sequence completes gateway_ready_ms only after all 3 paths.
                code, _, me_body = self._https_request(server.port, "GET", "/api/auth/me", ssl_ctx, token=token)
                self.assertEqual(200, code)
                self.assertTrue(me_body["authenticated"])
                self.assertEqual(device.LOOPBACK_USER_ID, me_body["user_id"])
                self.assertEqual(device.LOOPBACK_PROVIDER, me_body["provider"])
                self.assertIsNone(server.gateway_ready_ms())

                code, _, profiles_body = self._https_request(server.port, "GET", "/api/profiles", ssl_ctx, token=token)
                self.assertEqual(200, code)
                self.assertEqual("default", profiles_body["profiles"][0]["name"])
                self.assertIsNone(server.gateway_ready_ms())

                code, _, active_body = self._https_request(server.port, "GET", "/api/profiles/active", ssl_ctx, token=token)
                self.assertEqual(200, code)
                self.assertEqual({"active": "default", "current": "default"}, active_body)
                ready_ms = server.gateway_ready_ms()
                self.assertIsNotNone(ready_ms)
                self.assertGreaterEqual(ready_ms, 0.0)

                # Directory and history endpoints return strict expected shapes and validate query params.
                code, _, prof_sess = self._https_request(
                    server.port, "GET", "/api/profiles/sessions?offset=0&limit=100", ssl_ctx, token=token
                )
                self.assertEqual(200, code)
                self.assertEqual(1, prof_sess["total"])
                self.assertEqual(0, prof_sess["offset"])
                self.assertEqual(100, prof_sess["limit"])
                self.assertEqual({"default": 1}, prof_sess["profile_totals"])
                self.assertEqual([], prof_sess["errors"])

                code, _, sessions = self._https_request(
                    server.port, "GET", "/api/sessions?profile=default&offset=0&limit=40", ssl_ctx, token=token
                )
                self.assertEqual(200, code)
                self.assertEqual(1, sessions["total"])
                self.assertEqual(device.LOOPBACK_SESSION_ID, sessions["sessions"][0]["id"])

                code, _, msgs = self._https_request(
                    server.port,
                    "GET",
                    f"/api/sessions/{device.LOOPBACK_SESSION_ID}/messages?profile=default&offset=0&limit=40",
                    ssl_ctx,
                    token=token,
                )
                self.assertEqual(200, code)
                self.assertEqual(device.LOOPBACK_SESSION_ID, msgs["session_id"])
                self.assertEqual(1, msgs["pagination"]["returned"])
                self.assertFalse(msgs["pagination"]["has_more"])
                self.assertEqual(device.LOOPBACK_CACHED_REPLY, msgs["messages"][0]["content"])

                code, _, _ = self._https_request(server.port, "GET", "/api/sessions?offset=abc", ssl_ctx, token=token)
                self.assertEqual(400, code)

                code, _, _ = self._https_request(server.port, "GET", "/api/unknown", ssl_ctx, token=token)
                self.assertEqual(404, code)

                # Snapshot must never leak bearer tokens or raw query strings,
                # and must record sanitized allowlisted query params and timing invariants.
                snapshot = server.requests_snapshot()
                serialized = json.dumps(snapshot)
                self.assertNotIn(token, serialized)
                self.assertNotIn("Authorization", serialized)
                self.assertNotIn("offset=", serialized)
                for entry in snapshot:
                    self.assertGreaterEqual(entry["started_ms"], 0.0)
                    self.assertLessEqual(entry["started_ms"], entry["elapsed_ms"])
                    self.assertGreaterEqual(entry["duration_ms"], 0.0)
                    self.assertIsInstance(entry["query"], dict)
                prof_sess_entry = next(
                    e for e in snapshot if e["path"] == "/api/profiles/sessions" and e["status"] == 200
                )
                self.assertEqual({"limit": "100", "offset": "0"}, prof_sess_entry["query"])
                sessions_entry = next(
                    e for e in snapshot if e["path"] == "/api/sessions" and e["status"] == 200
                )
                self.assertEqual({"limit": "40", "offset": "0", "profile": "default"}, sessions_entry["query"])

                # mark_run_start resets recorded state cleanly.
                server.mark_run_start()
                self.assertIsNone(server.gateway_ready_ms())
                self.assertEqual([], server.requests_snapshot())
            finally:
                server.stop()

    def test_loopback_query_sanitization_and_timing_invariants(self):
        self.assertEqual(
            frozenset({"days", "profile", "limit", "offset"}),
            device.LOOPBACK_SAFE_QUERY_KEYS,
        )
        self.assertEqual({}, device._sanitize_loopback_query(None))
        self.assertEqual({}, device._sanitize_loopback_query({}))
        self.assertEqual({}, device._sanitize_loopback_query("not-a-dict"))
        long_val = "  " + ("x" * 80) + "  "
        sanitized = device._sanitize_loopback_query({
            "offset": ["0"],
            "limit": ["", "   ", 123, "40"],
            "profile": ["p1", "", "p2", "p3", "p4", "p5", "p6"],
            "days": [long_val],
            "token": ["secret-token"],
            "api_key": ["sk-secret"],
            "password": ["pw-secret"],
            "code": ["oauth-code"],
            "secret": ["top-secret"],
            "authorization": ["Bearer xyz"],
            "DAYS": ["30"],
            "Token": ["cap-token"],
            "bad_container": "not-a-list",
            123: ["numeric-key"],
        })
        self.assertEqual(
            ["days", "limit", "offset", "profile"],
            list(sanitized.keys()),
        )
        self.assertEqual("x" * 64, sanitized["days"])
        self.assertEqual("40", sanitized["limit"])
        self.assertEqual("0", sanitized["offset"])
        self.assertEqual(["p1", "p2", "p3", "p4"], sanitized["profile"])
        self.assertEqual({}, device._sanitize_loopback_query({"profile": ["   ", ""], "days": [None]}))

        token = "ephemeral_loopback_token_for_query_test_987654"
        secrets_in_query = {
            "token": "tok_must_not_leak",
            "api_key": "ak_must_not_leak",
            "password": "pw_must_not_leak",
            "code": "cd_must_not_leak",
            "secret": "sec_must_not_leak",
            "authorization": "Bearer_must_not_leak",
        }
        with tempfile.TemporaryDirectory() as directory:
            cert_path, key_path = self._create_loopback_cert(directory)
            ssl_ctx = ssl.create_default_context(cafile=str(cert_path))
            server = device.LoopbackGatewayServer(cert_path, key_path, token)
            server.start()
            try:
                server.mark_run_start()

                unsafe_qs = "&".join(f"{k}={v}" for k, v in secrets_in_query.items())
                code, _, _ = self._https_request(
                    server.port,
                    "GET",
                    f"/api/sessions?days=7&profile=default&limit=40&offset=0&{unsafe_qs}",
                    ssl_ctx,
                    token=token,
                )
                self.assertEqual(200, code)

                code, _, _ = self._https_request(
                    server.port,
                    "GET",
                    f"/api/status?profile=a&profile=b&profile=c&profile=d&profile=e&profile=f&days={'9' * 75}&{unsafe_qs}",
                    ssl_ctx,
                )
                self.assertEqual(200, code)

                code, _, _ = self._https_request(
                    server.port,
                    "POST",
                    f"/api/profiles?profile=ops&days=14&{unsafe_qs}",
                    ssl_ctx,
                    token=token,
                )
                self.assertEqual(405, code)

                live_snapshot = server.requests_snapshot()
                live_serialized = json.dumps(live_snapshot)
                self.assertNotIn(token, live_serialized)
                for key, val in secrets_in_query.items():
                    self.assertNotIn(key, live_serialized)
                    self.assertNotIn(val, live_serialized)

                self.assertEqual(3, len(live_snapshot))
                self.assertEqual(
                    {"days": "7", "limit": "40", "offset": "0", "profile": "default"},
                    live_snapshot[0]["query"],
                )
                self.assertEqual(
                    {"days": "9" * 64, "profile": ["a", "b", "c", "d"]},
                    live_snapshot[1]["query"],
                )
                self.assertEqual("POST", live_snapshot[2]["method"])
                self.assertEqual(405, live_snapshot[2]["status"])
                self.assertEqual({"days": "14", "profile": "ops"}, live_snapshot[2]["query"])

                # Snapshot returns defensive copy of query lists.
                live_snapshot[1]["query"]["profile"].append("mutated")
                self.assertEqual(["a", "b", "c", "d"], server.requests_snapshot()[1]["query"]["profile"])

                for entry in live_snapshot:
                    self.assertGreaterEqual(entry["started_ms"], 0.0)
                    self.assertLessEqual(entry["started_ms"], entry["elapsed_ms"])
                    self.assertGreaterEqual(entry["duration_ms"], 0.0)

                # Default started_ts=None and rounding/boundary guards on _record.
                with patch.object(device.time, "monotonic", return_value=100.0):
                    server.mark_run_start()
                with patch.object(device.time, "monotonic", return_value=100.025):
                    server._record("GET", "/api/status", 200, False)
                with patch.object(device.time, "monotonic", return_value=100.050):
                    server._record(
                        "GET",
                        "/api/status",
                        200,
                        False,
                        query={"days": ["2"]},
                        started_ts=100.010,
                    )
                with patch.object(device.time, "monotonic", return_value=100.050004):
                    server._record(
                        "GET",
                        "/api/status",
                        200,
                        False,
                        query={"days": ["1"]},
                        started_ts=100.0500049,
                    )
                with patch.object(device.time, "monotonic", return_value=100.060):
                    server._record(
                        "GET",
                        "/api/status",
                        200,
                        False,
                        query={"limit": ["5"]},
                        started_ts=99.900,
                    )

                unit_snapshot = server.requests_snapshot()
                self.assertEqual(4, len(unit_snapshot))
                self.assertEqual(25.0, unit_snapshot[0]["started_ms"])
                self.assertEqual(25.0, unit_snapshot[0]["elapsed_ms"])
                self.assertEqual(0.0, unit_snapshot[0]["duration_ms"])
                self.assertEqual({}, unit_snapshot[0]["query"])

                self.assertEqual(10.0, unit_snapshot[1]["started_ms"])
                self.assertEqual(50.0, unit_snapshot[1]["elapsed_ms"])
                self.assertEqual(40.0, unit_snapshot[1]["duration_ms"])
                self.assertEqual({"days": "2"}, unit_snapshot[1]["query"])

                self.assertEqual(50.0, unit_snapshot[2]["started_ms"])
                self.assertEqual(50.0, unit_snapshot[2]["elapsed_ms"])
                self.assertEqual(0.0, unit_snapshot[2]["duration_ms"])
                self.assertEqual({"days": "1"}, unit_snapshot[2]["query"])

                self.assertEqual(0.0, unit_snapshot[3]["started_ms"])
                self.assertEqual(60.0, unit_snapshot[3]["elapsed_ms"])
                self.assertEqual(160.0, unit_snapshot[3]["duration_ms"])
                self.assertEqual({"limit": "5"}, unit_snapshot[3]["query"])

                for entry in unit_snapshot:
                    self.assertGreaterEqual(entry["started_ms"], 0.0)
                    self.assertLessEqual(entry["started_ms"], entry["elapsed_ms"])
                    self.assertGreaterEqual(entry["duration_ms"], 0.0)
            finally:
                server.stop()

    def test_cold_start_loopback_gateway_success_and_cleanup_on_exception(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            group = root / "cgroup"
            group.mkdir()
            (root / "installed.json").write_text(
                device.json.dumps({"apks": ["a" * 64, "b" * 64]}), encoding="utf-8"
            )
            inputs = {
                "runs": 1,
                "width": 390,
                "font_scale": 1.0,
                "night": "no",
                "timeout": 20,
                "loopback_gateway": True,
            }

            class FakeLoopbackServer:
                def __init__(self, cert_path, key_path, token):
                    self.cert_path = Path(cert_path)
                    self.key_path = Path(key_path)
                    self.token = token
                    self.port = 18443
                    self.started = False
                    self.stopped = False
                    self._ready = None

                def start(self):
                    self.started = True

                def mark_run_start(self, t0=None):
                    self._ready = 42.5

                def gateway_ready_ms(self):
                    return self._ready

                def missing_required_paths(self):
                    return []

                def requests_snapshot(self):
                    return [
                        {"method": "GET", "path": "/api/auth/me", "status": 200, "authenticated": True, "elapsed_ms": 20.0},
                        {"method": "GET", "path": "/api/profiles", "status": 200, "authenticated": True, "elapsed_ms": 30.0},
                        {"method": "GET", "path": "/api/profiles/active", "status": 200, "authenticated": True, "elapsed_ms": 42.5},
                    ]

                def stop(self):
                    self.stopped = True

            def fake_cert_gen(cert_dir):
                c = Path(cert_dir) / "cert.pem"
                k = Path(cert_dir) / "key.pem"
                c.write_text("-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n", encoding="utf-8")
                k.write_text("-----BEGIN PRIVATE KEY-----\nBBBB\n-----END PRIVATE KEY-----\n", encoding="utf-8")
                return c, k

            created = []

            def make_server(cert_path, key_path, token):
                srv = FakeLoopbackServer(cert_path, key_path, token)
                created.append(srv)
                return srv

            # Success path.
            adb_calls = []
            inst_calls = []
            pids = iter(["", "4321"])

            def fake_adb(*args, **kwargs):
                adb_calls.append(args)
                if args[:4] == ("shell", "-n", "pidof", device.PACKAGE):
                    return next(pids)
                return ""

            def fake_shell(*args, **kwargs):
                if args[:2] == ("am", "instrument"):
                    inst_calls.append(args)
                    return self._inst_pass(args[6].removeprefix("app.hermes.android."))
                if args[:2] == ("am", "start"):
                    return "Status: ok\nLaunchState: COLD\nTotalTime: 900\nWaitTime: 920\nComplete\n"
                if "uiautomator dump" in args[0]:
                    return self.COMPOSER_XML
                return ""

            with patch.multiple(
                device, create=True, ROOT=root, GROUP=group, SERIAL="emulator-5582",
                installed_digest=Mock(side_effect=["a" * 64, "b" * 64]),
                offline_display=Mock(return_value={"width": 390, "offline": True}),
                generate_loopback_certificate=fake_cert_gen,
                LoopbackGatewayServer=make_server,
                adb=fake_adb,
                shell=fake_shell,
            ), patch.object(device.time, "sleep"):
                result = device.cold_start(inputs)

            self.assertEqual("out_of_process_cold_start_loopback_https_synthetic", result["mode"])
            run = result["runs"][0]
            self.assertFalse(run["offline_mode"])
            self.assertEqual(42.5, run["gateway_ready_ms"])
            self.assertEqual(3, len(run["loopback_requests"]))
            self.assertIn(("reverse", "tcp:18443", "tcp:18443"), adb_calls)
            self.assertIn(("reverse", "--remove", "tcp:18443"), adb_calls)
            self.assertTrue(created[0].started)
            self.assertTrue(created[0].stopped)
            self.assertFalse(created[0].cert_path.parent.exists())
            self.assertEqual(
                [
                    device.LOOPBACK_CLEAR_METHOD,
                    device.LOOPBACK_SEED_METHOD,
                    device.LOOPBACK_CLEAR_METHOD,
                ],
                [args[6].removeprefix("app.hermes.android.") for args in inst_calls],
            )
            seed_args = inst_calls[1]
            for flag in ("coldStartSeed", "loopbackPort", "loopbackCertB64", "loopbackToken"):
                self.assertIn(flag, seed_args)
            self.assertNotIn(created[0].token, json.dumps(result))

            # Mid-run failure still runs clearLoopbackAccount, adb reverse --remove, server.stop(), and removes temp dir.
            created.clear()
            adb_calls.clear()
            inst_calls.clear()
            pids = iter(["", "4321"])

            def failing_shell(*args, **kwargs):
                if args[:2] == ("am", "instrument"):
                    inst_calls.append(args)
                    return self._inst_pass(args[6].removeprefix("app.hermes.android."))
                if args[:2] == ("am", "start"):
                    return "Status: ok\nLaunchState: WARM\nTotalTime: 100\nWaitTime: 120\nComplete\n"
                return ""

            with patch.multiple(
                device, create=True, ROOT=root, GROUP=group, SERIAL="emulator-5582",
                installed_digest=Mock(side_effect=["a" * 64, "b" * 64]),
                offline_display=Mock(return_value={"width": 390, "offline": True}),
                generate_loopback_certificate=fake_cert_gen,
                LoopbackGatewayServer=make_server,
                adb=fake_adb,
                shell=failing_shell,
            ), patch.object(device.time, "sleep"):
                with self.assertRaisesRegex(RuntimeError, "expected LaunchState=COLD"):
                    device.cold_start(inputs)

            self.assertIn(("reverse", "--remove", "tcp:18443"), adb_calls)
            self.assertTrue(created[0].stopped)
            self.assertFalse(created[0].cert_path.parent.exists())
            self.assertEqual(device.LOOPBACK_CLEAR_METHOD, inst_calls[-1][6].removeprefix("app.hermes.android."))

            # Timeout waiting for authenticated loopback sequence fails closed and cleans up.
            class NeverReadyServer(FakeLoopbackServer):
                def mark_run_start(self, t0=None):
                    self._ready = None

                def missing_required_paths(self):
                    return ["/api/auth/me"]

            created.clear()
            adb_calls.clear()
            inst_calls.clear()
            pids = iter(["", "4321"])
            clock = {"t": 0.0}

            def advancing_monotonic():
                clock["t"] += 15.0
                return clock["t"]

            def make_never_ready(cert_path, key_path, token):
                srv = NeverReadyServer(cert_path, key_path, token)
                created.append(srv)
                return srv

            with patch.multiple(
                device, create=True, ROOT=root, GROUP=group, SERIAL="emulator-5582",
                installed_digest=Mock(side_effect=["a" * 64, "b" * 64]),
                offline_display=Mock(return_value={"width": 390, "offline": True}),
                generate_loopback_certificate=fake_cert_gen,
                LoopbackGatewayServer=make_never_ready,
                adb=fake_adb,
                shell=fake_shell,
            ), patch.object(device.time, "monotonic", side_effect=advancing_monotonic), \
                 patch.object(device.time, "sleep"):
                with self.assertRaisesRegex(RuntimeError, r"missing: /api/auth/me"):
                    device.cold_start(inputs)
            self.assertIn(("reverse", "--remove", "tcp:18443"), adb_calls)
            self.assertTrue(created[0].stopped)
            self.assertFalse(created[0].cert_path.parent.exists())

            # Non-boolean loopback_gateway fails closed.
            with patch.multiple(
                device, create=True, ROOT=root, GROUP=group, SERIAL="emulator-5582",
                installed_digest=Mock(side_effect=["a" * 64, "b" * 64]),
            ):
                with self.assertRaisesRegex(RuntimeError, "loopback_gateway must be a boolean"):
                    device.cold_start({**inputs, "loopback_gateway": "true"})


if __name__ == "__main__":
    unittest.main()
