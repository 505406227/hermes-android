"""Runs inside the short-lived unprivileged service. Only loopback is allowed."""
import collections
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time


ROOT = Path.cwd()
MARKER = ROOT / ".hermes-android-verification-v1"
INSTANCE = ROOT / ".hermes-avd-instance"
PACKAGE = "app.hermes.android.debug"
TEST_PACKAGE = PACKAGE + ".test"


def require(ok, problem):
    if not ok:
        raise RuntimeError(problem)


def command(*args, timeout=60, check=True):
    p = subprocess.run(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                       stderr=subprocess.PIPE, timeout=timeout)
    if check and p.returncode:
        raise RuntimeError(f"{Path(args[0]).name} exited {p.returncode}")
    return p.stdout.decode(errors="replace").strip()


def configure(session, serial, adb_port):
    global ADB, SERIAL, NAME, GROUP
    require(re.fullmatch("hav-[a-f0-9]{8}", session), "invalid lab id")
    require(os.getuid() > 0 and command("id", "-un") == session, "wrong worker identity")
    require(ROOT == Path("/var/cache/private") / session
            and ROOT == Path.home().resolve() and ROOT.stat().st_uid == os.getuid(),
            "unexpected home")
    links = command("ip", "-o", "link").splitlines()
    require(len(links) == 1 and ": lo:" in links[0], "not an isolated namespace")
    require(serial % 2 == 0 and 5554 <= serial <= 5682 and 5040 <= adb_port < 5554,
            "invalid device ports")
    SERIAL, NAME = f"emulator-{serial}", f"Hermes_{session[4:]}"
    if MARKER.is_file() and (ROOT / "avd").is_dir():
        avds = list((ROOT / "avd").glob("*.ini"))
        require(len(avds) == 1 and re.fullmatch(r"Hermes[A-Za-z0-9_]+", avds[0].stem)
                and not avds[0].is_symlink(), "unexpected AVD configuration")
        NAME = avds[0].stem
    GROUP = Path("/sys/fs/cgroup/system.slice") / (session + "-avd.service")
    ADB = ["adb", "-H", "127.0.0.1", "-P", str(adb_port), "-s", SERIAL]
    sdk = Path(os.environ["ANDROID_HOME"])
    os.environ.update(
        HOME=str(ROOT), TMPDIR=str(ROOT / "tmp"), XDG_RUNTIME_DIR=str(ROOT / "tmp"),
        ANDROID_USER_HOME=str(ROOT / "android"), ANDROID_EMULATOR_HOME=str(ROOT / "android"),
        ANDROID_AVD_HOME=str(ROOT / "avd"), ANDROID_SDK_ROOT=str(sdk),
        ANDROID_SERIAL=SERIAL, ANDROID_ADB_SERVER_PORT=str(adb_port),
        ADB_SERVER_PORT=str(adb_port), ADB_SERVER_SOCKET=f"tcp:127.0.0.1:{adb_port}",
        ADB_LOCAL_TRANSPORT_MAX_PORT=str(serial + 1),
        GRADLE_USER_HOME=str(ROOT / "gradle"),
        PATH=f"{sdk}/platform-tools:{sdk}/emulator:/usr/local/bin:/usr/bin:/usr/sbin:/bin:/sbin",
    )
    return f"v1 {session} {serial} {adb_port}\n"


def marker(value):
    require(MARKER.is_file() and not MARKER.is_symlink() and MARKER.read_text() == value,
            "wrong lab ownership or ports")


def prepare(value):
    if MARKER.exists():
        marker(value)
        return
    require(not any(ROOT.iterdir()), "refusing to adopt occupied workspace")
    image = "system-images/android-34/google_apis/x86_64/"
    sdk = Path(os.environ["ANDROID_HOME"])
    require((sdk / image / "system.img").is_file(), "install the SDK image separately")
    require(os.access("/dev/kvm", os.R_OK | os.W_OK) and
            "usable" in command("emulator-check", "accel"), "KVM unavailable")
    MARKER.write_text(value)
    for directory in ("android", "avd", "inbox", "tmp"):
        (ROOT / directory).mkdir(mode=0o700)
    avd = ROOT / "avd" / (NAME + ".avd")
    avd.mkdir(mode=0o700)
    (ROOT / "avd" / (NAME + ".ini")).write_text(
        f"avd.ini.encoding=UTF-8\npath={avd}\ntarget=android-34\n")
    options = {
        "AvdId": NAME, "avd.ini.displayname": NAME, "avd.ini.encoding": "UTF-8",
        "image.sysdir.1": image, "abi.type": "x86_64", "hw.cpu.arch": "x86_64",
        "tag.display": "Google APIs", "tag.id": "google_apis", "PlayStore.enabled": "false",
        "hw.cpu.ncore": 2, "hw.ramSize": 1536, "hw.device.name": "pixel_5",
        "hw.keyboard": "yes", "hw.mainKeys": "no", "hw.gps": "yes", "hw.sdCard": "no",
        "hw.audioInput": "no", "hw.audioOutput": "no", "hw.camera.back": "none",
        "hw.camera.front": "none", "hw.lcd.width": 780, "hw.lcd.height": 1688,
        "hw.lcd.density": 320, "disk.dataPartition.size": "4096M", "vm.heapSize": 256,
        "hw.gpu.enabled": "yes", "hw.gpu.mode": "software", "showDeviceFrame": "no",
        "skin.dynamic": "yes", "skin.name": "780x1688", "skin.path": "_no_skin",
    }
    (avd / "config.ini").write_text("".join(f"{k}={v}\n" for k, v in options.items()))
    require(command("emulator", "-list-avds") == NAME, "unexpected AVD inventory")


def adb(*args, **kwargs):
    return command(*ADB, *args, **kwargs)


def shell(*args, **kwargs):
    return adb("shell", "-n", *args, **kwargs)


def check_device():
    require(adb("emu", "avd", "name", timeout=10).splitlines()[0] == NAME, "AVD mismatch")
    for key, value in (("ro.build.version.sdk", "34"), ("ro.product.cpu.abi", "x86_64"),
                       ("sys.boot_completed", "1")):
        require(shell("getprop", key) == value, f"{key} mismatch")


def installed_digest(pkg):
    path = shell("pm", "path", pkg).removeprefix("package:")
    require(re.fullmatch(r"/data/app/[-A-Za-z0-9_.~/+=]+/base\.apk", path),
            "unexpected package location")
    return shell("sha256sum", path, timeout=100).split()[0]


def installed_info(pkg):
    text = shell("dumpsys", "package", pkg)
    fields = dict(re.findall(r"^\s*(versionCode|versionName|firstInstallTime|lastUpdateTime)=(.*)$",
                             text, re.M))
    require("versionCode" in fields and "firstInstallTime" in fields, "missing package metadata")
    return fields


def package_paths():
    return [ROOT / "inbox" / n for n in ("app-debug.apk", "app-debug-androidTest.apk")]


def sha256(path):
    with path.open("rb") as src:
        return hashlib.file_digest(src, "sha256").hexdigest()


def install(inputs):
    check_device()
    packages = (PACKAGE, TEST_PACKAGE)
    for path, expected in zip(package_paths(), inputs["apks"], strict=True):
        require(path.is_file() and not path.is_symlink() and sha256(path) == expected,
                "APK mismatch before install")
    for path in package_paths():
        require("Success" in adb("install", "-r", "-t", "--no-incremental", str(path), timeout=240),
                "installation failed")
    require([installed_digest(pkg) for pkg in packages] == inputs["apks"], "installed hash mismatch")
    inputs["packages"] = [installed_info(pkg) for pkg in packages]
    (ROOT / "installed.json").write_text(json.dumps(inputs))
    return inputs


def probe():
    """Read cumulative counts without touching another task's files or process state."""
    def values(path):
        return Path(path).read_text().splitlines()

    def pairs(path):
        return {k: int(v) for k, v in (row.split()[:2] for row in values(path))}

    cpu = list(map(int, values("/proc/stat")[0].split()[1:9]))
    mem, swap = pairs("/proc/meminfo"), pairs("/proc/vmstat")
    # Read only aggregate counters for the devices this cgroup actually uses.
    disks = {}
    for item in values(GROUP / "io.stat"):
        device = Path("/sys/dev/block") / item.split()[0]
        if device.exists() and not (device / "partition").exists() and not any((device / "slaves").iterdir()):
            disks[device.name] = int(values(device / "stat")[0].split()[9])
    return {
        "disks": disks,
        "time": time.monotonic(),
        "idle": cpu[3],
        "wait": cpu[4],
        "total": sum(cpu),
        "available_mib": mem["MemAvailable:"] / 1024,
        "swap_in": swap["pswpin"] * os.sysconf("SC_PAGE_SIZE") / 1048576,
        "swap_out": swap["pswpout"] * os.sysconf("SC_PAGE_SIZE") / 1048576,
        "load": os.getloadavg()[0],
        "ram_mib": int((GROUP / "memory.current").read_text()) / 1048576,
        "project_swap": int((GROUP / "memory.swap.current").read_text()),
        **pairs(GROUP / "cpu.stat"),
    }


def interval(before, after):
    delta = {k: after[k] - before[k] for k in before if k != "disks"}
    elapsed = max(0.001, delta["time"])
    used = [after["disks"][k] - before["disks"][k] for k in before["disks"].keys() & after["disks"].keys()]
    return {
        "disk_busy": round(max(used) / (10 * elapsed), 1) if used else None,
        "elapsed": round(elapsed, 3),
        "cores": round(delta["usage_usec"] / 1e6 / elapsed, 3),
        "idle": round(100 * delta["idle"] / max(1, delta["total"]), 1),
        "wait": round(100 * delta["wait"] / max(1, delta["total"]), 1),
        "throttled_periods": delta["nr_throttled"],
        "periods": delta["nr_periods"],
        "throttled_thread_seconds": round(delta["throttled_usec"] / 1e6, 3),
        "swap_in_mib": round(delta["swap_in"], 2),
        "swap_out_mib": round(delta["swap_out"], 2),
        "available_mib": round(after["available_mib"]),
        "ram_mib": round(after["ram_mib"]),
        "project_swap": after["project_swap"],
    }


def busy(row):
    disk = row["disk_busy"]
    return (row["idle"] < 22 or row["available_mib"] < 16384
            or row["wait"] > 17 or (row["wait"] > 8 and (disk is None or disk > 30))
            or (disk is not None and disk > 75)
            or row["swap_in_mib"] > 4 or row["swap_out_mib"] > 12)


def supervise(serial, port, gpu):
    require(gpu in ("swiftshader", "swangle"), "unsupported software renderer")
    generation = os.environ["INVOCATION_ID"]
    require(re.fullmatch(r"[a-f0-9]{32}", generation), "missing emulator invocation")
    # Publish our identity before starting ADB, including a boot which never becomes ready.
    with tempfile.NamedTemporaryFile(dir=ROOT, delete=False) as receipt:
        receipt.write(f"{generation} {os.getpid()}\n".encode())
    os.replace(receipt.name, INSTANCE)
    require(command("emulator", "-list-avds") == NAME and
            not command("ss", "-ltnH"), "lab already occupied")
    (ROOT / "pressure-stop.json").unlink(missing_ok=True)
    command("adb", "-P", str(port), "start-server")
    proc = subprocess.Popen([
        "emulator", "-avd", NAME, "-port", str(serial), "-accel", "on",
        "-no-window", "-no-boot-anim", "-no-audio", "-no-metrics", "-no-snapshot",
        "-gpu", gpu, "-camera-back", "none", "-camera-front", "none",
        "-feature", "-Vulkan", "-cores", "2", "-memory", "1536",
    ], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    old, count = probe(), 0
    boot_window = time.monotonic() + 100
    while proc.poll() is None:
        time.sleep(5)
        now = probe()
        row = interval(old, now)
        old = now
        count = count + 1 if busy(row) else 0
        if count == 1 and time.monotonic() < boot_window and proc.poll() is None and not (
            row["project_swap"] or row["available_mib"] < 16384
        ):
            # A cold image read can cause a short write-back burst. Pause only this child.
            proc.send_signal(signal.SIGSTOP)
            try:
                for _ in range(3):
                    time.sleep(4)
                    now = probe()
                    row = interval(old, now)
                    old = now
                    if not busy(row):
                        count = 0
                        break
                    if row["swap_out_mib"] > 12 or row["available_mib"] < 16384:
                        count = 2
                        break
                else:
                    count = 2
            finally:
                proc.send_signal(signal.SIGCONT)
        if count >= 2 or row["project_swap"] or row["available_mib"] < 13312:
            (ROOT / "pressure-stop.json").write_text(json.dumps(row))
            adb("emu", "kill", timeout=8, check=False)
            return
    require(proc.returncode == 0, "emulator stopped abnormally")


def offline_display(width, font, night):
    check_device()
    require(280 <= width <= 1200 and 0.85 <= font <= 2 and night in ("yes", "no"),
            "unsupported display settings")
    shell("cmd", "connectivity", "airplane-mode", "enable")
    shell("svc", "wifi", "disable")
    shell("svc", "data", "disable")
    shell("settings", "put", "system", "screen_off_timeout", "1800000")
    shell("settings", "put", "system", "font_scale", str(font))
    shell("wm", "size", f"{2 * width}x1688")
    shell("cmd", "uimode", "night", night)
    shell("input", "keyevent", "KEYCODE_WAKEUP")
    shell("wm", "dismiss-keyguard")
    time.sleep(2)
    require("Active default network: none" in shell("dumpsys", "connectivity"),
            "Android still reports an active network")
    result = {
        "width": width, "height": 844, "font_scale": float(shell("settings", "get", "system", "font_scale")),
        "night": shell("cmd", "uimode", "night").split()[-1], "offline": True,
        "density": shell("wm", "density").split()[-1],
    }
    require(result["night"] == night and result["font_scale"] == font and result["density"] == "320"
            and shell("wm", "size").endswith(f"{2 * width}x1688"), "display mismatch")
    return result


RESULTS = {0: "pass", -1: "error", -2: "fail", -3: "skip", -4: "assumption"}


def parse(text):
    """Never count startup, an assumption failure, or missing method exit as a pass."""
    active, fields, cases = {}, {}, []
    started_once = set()
    duplicates = set()
    times, status, expected = [], None, None
    for line in text.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: "):
            key, _, value = line[24:].partition("=")
            fields[key] = value
            if key == "numtests" and value.isdigit():
                expected = int(value)
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            code = int(line.rsplit(" ", 1)[-1])
            case = fields.get("class", "") + "#" + fields.get("test", "")
            if not re.fullmatch(r"[A-Za-z0-9_.]+#[A-Za-z0-9_]+", case):
                case = "<invalid-case>"
            if code == 1:
                if case in started_once:
                    duplicates.add(case)
                started_once.add(case)
                active[case] = True
            elif code in RESULTS:
                started = active.pop(case, False)
                row = {"case": case, "outcome": RESULTS[code] if started else "unpaired"}
                if code:
                    # Assertion text can contain sensitive data. Only preserve exception types.
                    reason = fields.get("stack", "").split(":", 1)[0].strip()
                    row["reason"] = reason if re.fullmatch(r"[a-zA-Z0-9_.$]{1,80}", reason) else "unknown"
                    if "source" in fields:
                        row["source"] = fields["source"]
                cases.append(row)
            fields = {}
        elif line.startswith("INSTRUMENTATION_CODE: "):
            status = int(line.rsplit(" ", 1)[-1])
        elif re.fullmatch(r"Time: [0-9]+(?:[.,][0-9]+)?", line):
            times.append(line[6:])
        elif "stack" in fields and "source" not in fields and "app.hermes.android." in line:
            location = re.search(r"\((\w+\.kt:\d+)\)", line)
            if location:
                fields["source"] = location[1]
    counts = dict(collections.Counter(item["outcome"] for item in cases))
    return {
        "cases": cases, "counts": counts, "unfinished": sorted(active),
        "runner_status": status, "runner_time": times, "expected": expected,
        "duplicates": sorted(duplicates),
        "complete": status == -1 and not active and bool(cases) and expected == len(cases)
        and not counts.get("unpaired") and not duplicates and "<invalid-case>" not in started_once,
    }


def check_selection(report, targets):
    """Check requested classes and explicit methods against completed method names."""
    requested = {"app.hermes.android." + target for target in targets}
    actual = {row["case"] for row in report["cases"]}
    parents = {case.partition("#")[0] for case in actual}
    missing = requested - actual - parents
    extra = {case for case in actual if case not in requested and case.partition("#")[0] not in requested}
    report.update(missing=sorted(missing), unexpected=sorted(extra))
    report["complete"] = report["complete"] and not missing and not extra


def test(inputs):
    report = json.loads((ROOT / "installed.json").read_text())
    for package, expected in zip((PACKAGE, TEST_PACKAGE), report["apks"], strict=True):
        require(installed_digest(package) == expected, "test target changed")
    targets = inputs["classes"]
    require(targets and len(targets) == len(set(targets)) and all(re.fullmatch(r"[A-Za-z0-9_]+(?:#[A-Za-z0-9_]+)?", x)
                            for x in targets), "specify explicit test classes or methods")
    classes = ",".join("app.hermes.android." + target for target in targets)
    screen = offline_display(inputs["width"], inputs["font_scale"], inputs["night"])
    old = probe()
    report.update(
        api=34, abi="x86_64", display=screen, session=ROOT.name, serial=SERIAL,
        mode="instrumentation, isolated emulator, synthetic data",
        started_utc=time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        deadline_seconds=inputs["timeout"], selected=targets, observations=[],
        cpu_max=(GROUP / "cpu.max").read_text().strip(),
        memory_max=(GROUP / "memory.max").read_text().strip(),
    )
    with tempfile.TemporaryFile() as log:
        p = subprocess.Popen(
            [*ADB, "shell", "-n", "am", "instrument", "-w", "-r", "-e", "class", classes,
             TEST_PACKAGE + "/androidx.test.runner.AndroidJUnitRunner"],
            stdin=subprocess.DEVNULL, stdout=log, stderr=subprocess.STDOUT,
        )
        last = old
        while p.poll() is None:
            try:
                p.wait(timeout=5)
            except subprocess.TimeoutExpired:
                pass
            current = probe()
            report["observations"].append(interval(last, current))
            last = current
            if current["time"] - old["time"] > inputs["timeout"] and p.poll() is None:
                adb("emu", "kill", timeout=8, check=False)
                p.terminate()
                p.wait(timeout=10)
                report["timed_out"] = True
                break
        log.seek(0)
        report.update(parse(log.read().decode(errors="replace")))
    check_selection(report, targets)
    report["elapsed"] = round(time.monotonic() - old["time"], 3)
    report["exit_code"] = p.returncode
    return report


def stop_supervisor(pid, generation):
    # This worker shares the lab UID and namespace. A pidfd can never signal a reused PID.
    require(type(pid) is int and pid > 1 and re.fullmatch(r"[a-f0-9]{32}", generation),
            "missing emulator identity")
    fd = os.pidfd_open(pid)
    try:
        proc = Path("/proc") / str(pid)
        require(proc.stat().st_uid == os.getuid() != 0
                and (proc / "ns/net").samefile("/proc/self/ns/net")
                and (proc / "cgroup").read_text() == f"0::/system.slice/{GROUP.name}\n",
                "wrong emulator process")
        require(INSTANCE.is_file() and not INSTANCE.is_symlink() and INSTANCE.stat().st_nlink == 1
                and INSTANCE.stat().st_uid == os.getuid() and INSTANCE.read_text() == f"{generation} {pid}\n"
                and sorted(command("systemctl", "show", GROUP.name,
                                   "-p", "InvocationID,MainPID").splitlines()) ==
                [f"InvocationID={generation}", f"MainPID={pid}"],
                "emulator instance changed")
        signal.pidfd_send_signal(fd, signal.SIGTERM)
    finally:
        os.close(fd)


def destination(action, inputs):
    if action == "status":
        result = {"lab": ROOT.name, "kvm": os.access("/dev/kvm", os.R_OK | os.W_OK)}
        if (ROOT / "pressure-stop.json").exists():
            result["pressure"] = json.loads((ROOT / "pressure-stop.json").read_text())
        if GROUP.is_dir():
            result["memory"] = probe()
        return result
    if action == "stop":
        stop_supervisor(inputs["pid"], inputs["generation"])
        return {"stop": True}
    if action == "wait":
        for _ in range(120):
            if not GROUP.is_dir():
                raise RuntimeError("emulator stopped, inspect status")
            try:
                check_device()
                return {"ready": True, "name": NAME, "serial": SERIAL}
            except (IndexError, RuntimeError, subprocess.TimeoutExpired):
                time.sleep(2)
        raise RuntimeError("emulator did not become ready")
    if action == "install":
        return install(inputs)
    if action == "test":
        check_device()
        return test(inputs)
    if action == "clean":
        require(not GROUP.exists(), "stop the lab first")
        require(not GROUP.with_name(ROOT.name + "-gradle.service").exists(), "stop the lab build first")
        # No privileged recursion. Delete just this lab's direct entries as its own UID.
        require(shutil.rmtree.avoids_symlink_attacks, "safe traversal required")
        require(not any(line.split()[4].startswith(str(ROOT) + "/")
                        for line in Path("/proc/self/mountinfo").read_text().splitlines()),
                "mounted directory in project")
        for entry in ROOT.iterdir():
            if entry == MARKER:
                continue
            if entry.is_symlink() or not entry.is_dir():
                entry.unlink()
            else:
                require(not entry.is_mount(), "unexpected mount")
                shutil.rmtree(entry)
        MARKER.unlink()
        return {"empty": not any(ROOT.iterdir())}
    raise RuntimeError("unsupported operation")


def main():
    session, serial, port, action, options = sys.argv[1:]
    value = configure(session, int(serial), int(port))
    if action == "init":
        prepare(value)
    marker(value)
    if action == "emulator":
        supervise(int(serial), int(port), json.loads(options)["gpu"])
    elif action != "init":
        print(json.dumps(destination(action, json.loads(options)), ensure_ascii=True))
