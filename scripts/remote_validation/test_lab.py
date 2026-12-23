"""Offline checks for APK identity and instrumentation result accounting."""
import io
from pathlib import Path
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
        self.unit = dict(AnchorPID="212", MainPID="345", InvocationID=self.generation,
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
        self.properties = Mock(return_value=f"MainPID=345\nInvocationID={self.generation}")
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
                  (self.properties, "return_value", "MainPID=345\nInvocationID=" + "b" * 32),
                  (self.properties, "return_value", f"MainPID=987\nInvocationID={self.generation}"))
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
                      "65534:65534:700", "65534:65534:1", 'test ! -L "$marker"',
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


if __name__ == "__main__":
    unittest.main()
