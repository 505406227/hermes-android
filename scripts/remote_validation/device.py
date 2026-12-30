"""Runs inside the short-lived unprivileged service. Only loopback is allowed."""
import base64
import collections
import datetime
import hashlib
import hmac
import http.server
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import ssl
import stat
import subprocess
import sys
import tempfile
import threading
import time
from urllib.parse import parse_qs, urlsplit
import xml.etree.ElementTree as ET


ROOT = Path.cwd()
MARKER = ROOT / ".hermes-android-verification-v1"
INSTANCE = ROOT / ".hermes-avd-instance"
PACKAGE = "app.hermes.android.debug"
TEST_PACKAGE = PACKAGE + ".test"
COLD_START_SEED_METHOD = "ColdStartSeedHelperTest#seedOfflineAccount"
COLD_START_CLEAR_METHOD = "ColdStartSeedHelperTest#clearOfflineAccount"
LOOPBACK_SEED_METHOD = "ColdStartSeedHelperTest#seedLoopbackAccount"
LOOPBACK_CLEAR_METHOD = "ColdStartSeedHelperTest#clearLoopbackAccount"
COLD_START_FIXTURE_ARGS = ("-e", "coldStartSeed", "true")
LOOPBACK_HOST = "127.0.0.1"
LOOPBACK_USER_ID = "coldstart-loopback-user"
LOOPBACK_PROVIDER = "local"
LOOPBACK_PROFILE = "default"
LOOPBACK_SESSION_ID = "sess-coldstart-loopback"
LOOPBACK_CACHED_REPLY = "cached-loopback-reply"
LOOPBACK_REQUIRED_PATHS = frozenset({"/api/auth/me", "/api/profiles", "/api/profiles/active"})
LOOPBACK_SAFE_QUERY_KEYS = frozenset({"days", "profile", "limit", "offset"})
MAX_LOOPBACK_CERT_BYTES = 8192
COLD_START_UI_XML = "/data/local/tmp/cold_ui.xml"
COLD_START_PROBE_TEXT = "perf-probe"
COMPOSER_PLACEHOLDERS = ("发消息", "输入下一条消息", "保存草稿", "发消息，@ 成员")
EXCLUDED_COMPOSER_LABELS = ("输入草稿",)
BOUNDS_RE = re.compile(r"^\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]$")
PROJECT_MOUNT = "/srv/hermes-android"
PROJECT_LAB_ROOT = "/srv/hermes-android/lab"


def is_mountpoint_in_mountinfo(mount_path):
    target = str(mount_path)
    for line in Path("/proc/self/mountinfo").read_text().splitlines():
        parts = line.split()
        if len(parts) > 4 and parts[4] == target:
            return True
    return False


def require(ok, problem):
    if not ok:
        raise RuntimeError(problem)


def command(*args, timeout=60, check=True):
    p = subprocess.run(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                       stderr=subprocess.PIPE, timeout=timeout)
    if check and p.returncode:
        raise RuntimeError(f"{Path(args[0]).name} exited {p.returncode}")
    return p.stdout.decode(errors="replace").strip()


def configure(session, serial, adb_port, storage="cache"):
    global ADB, SERIAL, NAME, GROUP
    require(storage in ("cache", "project"), "invalid storage mode")
    require(re.fullmatch("hav-[a-f0-9]{8}", session), "invalid lab id")
    require(os.getuid() > 0 and command("id", "-un") == session, "wrong worker identity")
    if storage == "cache":
        require(ROOT == Path("/var/cache/private") / session
                and ROOT == Path.home().resolve() and ROOT.stat().st_uid == os.getuid(),
                "unexpected home")
        expected_marker = f"v1 {session} {serial} {adb_port}\n"
    else:
        mount_path = Path(PROJECT_MOUNT)
        lab_root = Path(PROJECT_LAB_ROOT)
        require(ROOT == lab_root / session and ROOT == Path.home().resolve(),
                "unexpected home")
        mount_stat = mount_path.lstat()
        lab_stat = lab_root.lstat()
        root_stat = ROOT.lstat()
        for checked_stat in (mount_stat, lab_stat, root_stat):
            require(not stat.S_ISLNK(checked_stat.st_mode), "symlinked project storage path")
            require(stat.S_ISDIR(checked_stat.st_mode), "project storage path is not a directory")
        require(is_mountpoint_in_mountinfo(PROJECT_MOUNT), "project storage mount missing")
        require(lab_stat.st_dev == mount_stat.st_dev and root_stat.st_dev == mount_stat.st_dev,
                "project storage crosses mount boundary")
        require(root_stat.st_uid == os.getuid() and root_stat.st_gid == os.getgid()
                and stat.S_IMODE(root_stat.st_mode) == 0o700,
                "unexpected project storage ownership or mode")
        expected_marker = f"v1 {session} {serial} {adb_port} project\n"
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
    return expected_marker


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


def parse_psi(text):
    """Parse Linux PSI /proc/pressure/* or cgroup v2 *.pressure output."""
    parsed = {}
    for line in text.splitlines():
        parts = line.split()
        if not parts or parts[0] not in ("some", "full"):
            continue
        kind = parts[0]
        fields = {}
        for token in parts[1:]:
            key, sep, val = token.partition("=")
            if not sep or key not in ("avg10", "avg60", "avg300", "total"):
                raise RuntimeError(f"unexpected PSI token: {token}")
            fields[key] = int(val) if key == "total" else float(val)
        require({"avg10", "avg60", "avg300", "total"} <= fields.keys(), f"incomplete PSI {kind} row")
        parsed[kind] = fields
    require("some" in parsed, "missing PSI some row")
    return parsed


def read_psi_sources(root, cgroup=False):
    result = {}
    for resource in ("cpu", "memory", "io"):
        path = Path(root) / (f"{resource}.pressure" if cgroup else resource)
        require(path.is_file(), f"PSI unavailable: {path}")
        result[resource] = parse_psi(path.read_text())
    return result


def host_psi_admitted(psi):
    """Pre-flight admission gate before adding emulator load to a shared host."""
    cpu = psi["cpu"]["some"]
    mem_some, mem_full = psi["memory"]["some"], psi["memory"].get("full") or {}
    io_some, io_full = psi["io"]["some"], psi["io"].get("full") or {}
    return (
        cpu["avg10"] <= 25.0
        and cpu["avg60"] <= 15.0
        and mem_some["avg10"] <= 5.0
        and mem_full.get("avg10", 0.0) <= 1.0
        and mem_full.get("avg60", 0.0) <= 0.5
        and io_some["avg10"] <= 15.0
        and io_full.get("avg10", 0.0) <= 5.0
        and io_full.get("avg60", 0.0) <= 3.0
    )


def host_psi_admitted_dedicated(psi):
    """Pre-flight exhaustion gate on a dedicated host (ignores CPU pressure)."""
    mem_full = psi["memory"].get("full") or {}
    io_full = psi["io"].get("full") or {}
    return (
        mem_full.get("avg10", 0.0) <= 5.0
        and io_full.get("avg10", 0.0) <= 15.0
    )


def validate_resources(profile="shared", cores=2, memory_mb=1536):
    require(profile in ("shared", "dedicated"), "invalid resource profile")
    require(type(cores) is int and 2 <= cores <= 8, "cores must be between 2 and 8")
    require(type(memory_mb) is int and 1536 <= memory_mb <= 4096,
            "memory_mb must be between 1536 and 4096")
    if profile == "shared":
        require(cores == 2 and memory_mb == 1536, "custom resources require dedicated profile")


def update_avd_resources(avd_dir, cores, memory_mb):
    """Update only hw.cpu.ncore and hw.ramSize in config.ini, preserving all other keys."""
    require(type(cores) is int and 2 <= cores <= 8, "cores must be between 2 and 8")
    require(type(memory_mb) is int and 1536 <= memory_mb <= 4096,
            "memory_mb must be between 1536 and 4096")
    config_path = Path(avd_dir) / "config.ini"
    require(config_path.is_file() and not config_path.is_symlink(), "missing or linked AVD config")
    lines = config_path.read_text(encoding="utf-8").splitlines()
    replacements = {"hw.cpu.ncore": str(cores), "hw.ramSize": str(memory_mb)}
    seen = set()
    updated = []
    for line in lines:
        key, sep, _ = line.partition("=")
        if sep and key in replacements:
            updated.append(f"{key}={replacements[key]}")
            seen.add(key)
        else:
            updated.append(line)
    for key, value in replacements.items():
        if key not in seen:
            updated.append(f"{key}={value}")
    tmp_name = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="w", encoding="utf-8", newline="\n", dir=config_path.parent, delete=False
        ) as tmp:
            tmp_name = tmp.name
            tmp.write("\n".join(updated) + "\n")
        os.replace(tmp_name, config_path)
        tmp_name = None
    except BaseException:
        if tmp_name is not None:
            Path(tmp_name).unlink(missing_ok=True)
        raise


def _read_cgroup_value(filename):
    try:
        path = GROUP / filename
        return path.read_text(encoding="utf-8").strip() if path.is_file() else None
    except OSError:
        return None


def _load_avd_resources(profile="shared", cores=2, memory_mb=1536):
    path = ROOT / ".hermes-avd-resources.json"
    require(not path.is_symlink(), "linked AVD resource metadata")
    if path.is_file():
        data = json.loads(path.read_text(encoding="utf-8"))
        require(isinstance(data, dict), "invalid AVD resource metadata")
        loaded_profile = data.get("profile", profile)
        loaded_cores = data.get("cores", cores)
        loaded_memory = data.get("memory_mb", memory_mb)
        validate_resources(loaded_profile, loaded_cores, loaded_memory)
        return loaded_profile, loaded_cores, loaded_memory
    validate_resources(profile, cores, memory_mb)
    return profile, cores, memory_mb


def effective_resources(profile="shared", cores=2, memory_mb=1536):
    validate_resources(profile, cores, memory_mb)
    return {
        "profile": profile,
        "guest_vcpu": cores,
        "guest_memory_mb": memory_mb,
        "host_visible_cpus": os.cpu_count(),
        "cgroup_cpu_max": _read_cgroup_value("cpu.max"),
        "cgroup_memory_max": _read_cgroup_value("memory.max"),
    }


def _psi_interval(before, after, elapsed_usec):
    def pct(res, kind):
        if kind not in after[res] or kind not in before[res]:
            return 0.0
        delta = max(0, after[res][kind]["total"] - before[res][kind]["total"])
        return round(min(100.0, 100.0 * delta / elapsed_usec), 2)

    return {
        "cpu_some_pct": pct("cpu", "some"),
        "cpu_some_avg10": round(after["cpu"]["some"]["avg10"], 2),
        "cpu_some_avg60": round(after["cpu"]["some"]["avg60"], 2),
        "mem_some_pct": pct("memory", "some"),
        "mem_full_pct": pct("memory", "full"),
        "mem_some_avg10": round(after["memory"]["some"]["avg10"], 2),
        "mem_full_avg10": round(after["memory"].get("full", {}).get("avg10", 0.0), 2),
        "io_some_pct": pct("io", "some"),
        "io_full_pct": pct("io", "full"),
        "io_some_avg10": round(after["io"]["some"]["avg10"], 2),
        "io_full_avg10": round(after["io"].get("full", {}).get("avg10", 0.0), 2),
    }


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
    io_stat = GROUP / "io.stat"
    if io_stat.is_file():
        for item in values(io_stat):
            device = Path("/sys/dev/block") / item.split()[0]
            if device.exists() and not (device / "partition").exists() and not any((device / "slaves").iterdir()):
                disks[device.name] = int(values(device / "stat")[0].split()[9])
    return {
        "disks": disks,
        "psi_host": read_psi_sources("/proc/pressure", cgroup=False),
        "psi_cgroup": read_psi_sources(GROUP, cgroup=True),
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
    skip = {"disks", "psi_host", "psi_cgroup"}
    delta = {k: after[k] - before[k] for k in before if k not in skip}
    elapsed = max(0.001, delta["time"])
    used = [after["disks"][k] - before["disks"][k] for k in before["disks"].keys() & after["disks"].keys()]
    row = {
        "disk_busy": round(max(used) / (10 * elapsed), 1) if used else None,
        "elapsed": round(elapsed, 3),
        "cores": round(delta["usage_usec"] / 1e6 / elapsed, 3),
        "idle": round(100 * delta["idle"] / max(1, delta["total"]), 1),
        "wait": round(100 * delta["wait"] / max(1, delta["total"]), 1),
        "throttled_periods": delta.get("nr_throttled", 0),
        "periods": delta.get("nr_periods", 0),
        "throttled_thread_seconds": round(delta.get("throttled_usec", 0) / 1e6, 3),
        "swap_in_mib": round(delta["swap_in"], 2),
        "swap_out_mib": round(delta["swap_out"], 2),
        "available_mib": round(after["available_mib"]),
        "ram_mib": round(after["ram_mib"]),
        "project_swap": after["project_swap"],
    }
    if "psi_host" in before and "psi_host" in after and "psi_cgroup" in before and "psi_cgroup" in after:
        elapsed_usec = elapsed * 1e6
        row["psi"] = {
            "host": _psi_interval(before["psi_host"], after["psi_host"], elapsed_usec),
            "cgroup": _psi_interval(before["psi_cgroup"], after["psi_cgroup"], elapsed_usec),
        }
    return row


def psi_triggers_dedicated(row):
    """Return exceeded memory/IO PSI guardrail names for dedicated hosts (ignores host CPU PSI)."""
    psi = row.get("psi")
    if not psi:
        return []
    reasons = []
    host = psi.get("host") or {}
    cgroup = psi.get("cgroup") or {}
    if (
        host.get("mem_some_avg10", 0.0) > 10.0
        or host.get("mem_full_avg10", 0.0) > 3.0
        or host.get("mem_full_pct", 0.0) > 5.0
    ):
        reasons.append("host_mem_psi")
    if (
        host.get("io_some_avg10", 0.0) > 25.0
        or host.get("io_full_avg10", 0.0) > 10.0
        or host.get("io_full_pct", 0.0) > 15.0
    ):
        reasons.append("host_io_psi")
    # Cgroup CPU PSI reflects our own CPUQuota and is recorded for telemetry, not treated as host contention.
    if cgroup.get("mem_full_avg10", 0.0) > 5.0 or cgroup.get("mem_full_pct", 0.0) > 10.0:
        reasons.append("cgroup_mem_psi")
    if cgroup.get("io_full_avg10", 0.0) > 20.0 or cgroup.get("io_full_pct", 0.0) > 30.0:
        reasons.append("cgroup_io_psi")
    return reasons


def psi_triggers(row):
    """Return exceeded Linux PSI guardrail names (empty when within budget)."""
    psi = row.get("psi")
    if not psi:
        return []
    reasons = []
    host = psi.get("host") or {}
    if host.get("cpu_some_avg10", 0.0) > 45.0 or host.get("cpu_some_pct", 0.0) > 55.0:
        reasons.append("host_cpu_psi")
    reasons.extend(psi_triggers_dedicated(row))
    return reasons


def psi_severe(row):
    """Severe PSI stalls that require immediate emulator shutdown without waiting a second window."""
    psi = row.get("psi")
    if not psi:
        return False
    host = psi.get("host") or {}
    cgroup = psi.get("cgroup") or {}
    return (
        host.get("mem_full_avg10", 0.0) > 10.0
        or host.get("mem_full_pct", 0.0) > 20.0
        or host.get("io_full_avg10", 0.0) > 30.0
        or host.get("io_full_pct", 0.0) > 45.0
        or cgroup.get("mem_full_pct", 0.0) > 25.0
    )


def busy(row):
    disk = row["disk_busy"]
    return (row["idle"] < 22 or row["available_mib"] < 16384
            or row["wait"] > 17 or (row["wait"] > 8 and (disk is None or disk > 30))
            or (disk is not None and disk > 75)
            or row["swap_in_mib"] > 4 or row["swap_out_mib"] > 12
            or bool(psi_triggers(row)))


def busy_dedicated(row):
    disk = row["disk_busy"]
    return (row["available_mib"] < 6144
            or (disk is not None and disk > 90)
            or row["swap_in_mib"] > 8 or row["swap_out_mib"] > 32
            or bool(psi_triggers_dedicated(row)))


def supervise(serial, port, gpu, profile="shared", cores=2, memory_mb=1536):
    require(gpu in ("swiftshader", "swangle"), "unsupported software renderer")
    validate_resources(profile, cores, memory_mb)
    generation = os.environ["INVOCATION_ID"]
    require(re.fullmatch(r"[a-f0-9]{32}", generation), "missing emulator invocation")
    # Publish our identity before starting ADB, including a boot which never becomes ready.
    with tempfile.NamedTemporaryFile(dir=ROOT, delete=False) as receipt:
        receipt.write(f"{generation} {os.getpid()}\n".encode())
    os.replace(receipt.name, INSTANCE)
    require(command("emulator", "-list-avds") == NAME and
            not command("ss", "-ltnH"), "lab already occupied")
    avd_dir = ROOT / "avd" / (NAME + ".avd")
    config_path = avd_dir / "config.ini"
    if config_path.is_symlink() or config_path.is_file():
        update_avd_resources(avd_dir, cores, memory_mb)
    meta_name = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="w", encoding="utf-8", newline="\n", dir=ROOT, delete=False
        ) as meta:
            meta_name = meta.name
            meta.write(json.dumps({"profile": profile, "cores": cores, "memory_mb": memory_mb}) + "\n")
        os.replace(meta_name, ROOT / ".hermes-avd-resources.json")
        meta_name = None
    except BaseException:
        if meta_name is not None:
            Path(meta_name).unlink(missing_ok=True)
        raise
    (ROOT / "pressure-stop.json").unlink(missing_ok=True)
    command("adb", "-P", str(port), "start-server")
    proc = subprocess.Popen([
        "emulator", "-avd", NAME, "-port", str(serial), "-accel", "on",
        "-no-window", "-no-boot-anim", "-no-audio", "-no-metrics", "-no-snapshot",
        "-gpu", gpu, "-camera-back", "none", "-camera-front", "none",
        "-feature", "-Vulkan", "-cores", str(cores), "-memory", str(memory_mb),
    ], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    is_busy = busy_dedicated if profile == "dedicated" else busy
    get_triggers = psi_triggers_dedicated if profile == "dedicated" else psi_triggers
    pause_mem_floor = 6144 if profile == "dedicated" else 16384
    stop_mem_floor = 4096 if profile == "dedicated" else 13312
    stop_swap_out = 32 if profile == "dedicated" else 12
    old, count = probe(), 0
    boot_window = time.monotonic() + 100
    while proc.poll() is None:
        time.sleep(5)
        now = probe()
        row = interval(old, now)
        old = now
        count = count + 1 if is_busy(row) else 0
        if count == 1 and time.monotonic() < boot_window and proc.poll() is None and not (
            row["project_swap"] > 0 or row["available_mib"] < pause_mem_floor or psi_severe(row)
        ):
            # A cold image read can cause a short write-back burst. Pause only this child.
            proc.send_signal(signal.SIGSTOP)
            try:
                for _ in range(3):
                    time.sleep(4)
                    now = probe()
                    row = interval(old, now)
                    old = now
                    if not is_busy(row):
                        count = 0
                        break
                    if (row["swap_out_mib"] > stop_swap_out
                            or row["available_mib"] < pause_mem_floor or psi_severe(row)):
                        count = 2
                        break
                else:
                    count = 2
            finally:
                proc.send_signal(signal.SIGCONT)
        if count >= 2 or row["project_swap"] > 0 or row["available_mib"] < stop_mem_floor or psi_severe(row):
            reasons = get_triggers(row)
            stop_record = {**row, "psi_triggers": reasons} if reasons else row
            (ROOT / "pressure-stop.json").write_text(json.dumps(stop_record))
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


def parse_am_start(output):
    """Parse `am start -W -S` stdout fields into normalized metrics."""
    fields = {}
    for raw_line in output.splitlines():
        line = raw_line.strip()
        key, sep, value = line.partition(":")
        if sep and key in ("Status", "LaunchState", "Activity", "TotalTime", "WaitTime", "ThisTime"):
            fields[key] = value.strip()
    for required in ("Status", "LaunchState", "TotalTime", "WaitTime"):
        require(required in fields, f"incomplete am start output: missing {required}")
    for numeric in ("TotalTime", "WaitTime", "ThisTime"):
        if numeric in fields:
            require(re.fullmatch(r"[0-9]+", fields[numeric]) is not None,
                    f"invalid am start {numeric}: {fields[numeric]}")
    return {
        "status": fields["Status"],
        "launch_state": fields["LaunchState"],
        "activity": fields.get("Activity"),
        "total_time_ms": int(fields["TotalTime"]),
        "wait_time_ms": int(fields["WaitTime"]),
        "this_time_ms": int(fields["ThisTime"]) if "ThisTime" in fields else None,
    }


def _parse_bounds(raw):
    match = BOUNDS_RE.fullmatch((raw or "").strip())
    if not match:
        return None
    x1, y1, x2, y2 = (int(value) for value in match.groups())
    if x2 <= x1 or y2 <= y1:
        return None
    return (x1, y1, x2, y2)


def _parse_ui_xml(xml_text):
    raw_upper = xml_text.upper()
    require("<!DOCTYPE" not in raw_upper and "<!ENTITY" not in raw_upper, "unsafe XML construct in UI dump")
    start = xml_text.find("<?xml")
    if start < 0:
        start = xml_text.find("<hierarchy")
    require(start >= 0, "missing UI hierarchy XML")
    end = xml_text.rfind("</hierarchy>")
    require(end >= start, "truncated UI hierarchy XML")
    snippet = xml_text[start:end + len("</hierarchy>")]
    try:
        return ET.fromstring(snippet)
    except ET.ParseError as exc:
        raise RuntimeError(f"invalid UI hierarchy XML: {exc}") from exc


def _collect_node_metadata(node):
    labels = []
    resource_ids = []
    for elem in node.iter():
        res_id = (elem.attrib.get("resource-id") or "").strip()
        if res_id:
            resource_ids.append(res_id)
        for attr in ("text", "content-desc", "hint"):
            value = (elem.attrib.get(attr) or "").strip()
            if value:
                labels.append(value)
    return labels, resource_ids


def _is_eligible_composer_node(node, package):
    if node.attrib.get("class") != "android.widget.EditText":
        return None
    if node.attrib.get("enabled") != "true" or node.attrib.get("password") == "true":
        return None
    if node.attrib.get("package") != package:
        return None
    bounds = _parse_bounds(node.attrib.get("bounds"))
    if bounds is None:
        return None
    labels, resource_ids = _collect_node_metadata(node)
    if any(res_id == "local-cached-draft" or res_id.endswith(":id/local-cached-draft") for res_id in resource_ids):
        return None
    if any(excluded in label for excluded in EXCLUDED_COMPOSER_LABELS for label in labels):
        return None
    x1, y1, x2, y2 = bounds
    return {
        "bounds": bounds,
        "center": ((x1 + x2) // 2, (y1 + y2) // 2),
        "focused": node.attrib.get("focused") == "true",
        "text": node.attrib.get("text") or "",
        "labels": labels,
    }


def find_composer_node(xml_text, package=PACKAGE):
    """Return the unique enabled chat composer EditText matching known placeholders."""
    root = _parse_ui_xml(xml_text)
    matches = []
    for node in root.iter():
        candidate = _is_eligible_composer_node(node, package)
        if candidate is None:
            continue
        matched = next((label for label in candidate["labels"] if label in COMPOSER_PLACEHOLDERS), None)
        if matched is not None:
            matches.append({
                "bounds": candidate["bounds"],
                "center": candidate["center"],
                "focused": candidate["focused"],
                "text": candidate["text"],
                "matched_placeholder": matched,
            })
    return matches[0] if len(matches) == 1 else None


def find_focused_composer_node(xml_text, target_bounds=None, package=PACKAGE):
    """Return the unique focused non-excluded EditText matching placeholder or x-bounds."""
    root = _parse_ui_xml(xml_text)
    matches = []
    for node in root.iter():
        candidate = _is_eligible_composer_node(node, package)
        if candidate is None or not candidate["focused"]:
            continue
        placeholder_match = any(label in COMPOSER_PLACEHOLDERS for label in candidate["labels"])
        bounds_match = False
        if target_bounds is not None:
            x1, _, x2, _ = candidate["bounds"]
            tx1, _, tx2, _ = target_bounds
            bounds_match = abs(x1 - tx1) <= 24 and abs(x2 - tx2) <= 24
        if placeholder_match or bounds_match:
            matches.append({
                "bounds": candidate["bounds"],
                "center": candidate["center"],
                "focused": True,
                "text": candidate["text"],
            })
    return matches[0] if len(matches) == 1 else None


def find_composer_with_text(xml_text, expected_text=COLD_START_PROBE_TEXT, package=PACKAGE):
    """Return the unique enabled non-excluded EditText whose own text contains expected_text."""
    root = _parse_ui_xml(xml_text)
    matches = []
    for node in root.iter():
        candidate = _is_eligible_composer_node(node, package)
        if candidate is None:
            continue
        if expected_text in candidate["text"]:
            matches.append({
                "bounds": candidate["bounds"],
                "center": candidate["center"],
                "focused": candidate["focused"],
                "text": candidate["text"],
            })
    return matches[0] if len(matches) == 1 else None


def _pids_for_package(pkg=PACKAGE):
    out = adb("shell", "-n", "pidof", pkg, check=False, timeout=15)
    if not out:
        return []
    tokens = out.split()
    require(all(re.fullmatch(r"[0-9]+", token) is not None for token in tokens),
            f"unexpected pidof output for {pkg}")
    return [int(token) for token in tokens]


def _run_instrumentation_method(method, extra_args=None, timeout=120):
    output = shell(
        "am", "instrument", "-w", "-r", "-e", "class", "app.hermes.android." + method,
        *(extra_args or ()),
        TEST_PACKAGE + "/androidx.test.runner.AndroidJUnitRunner",
        timeout=timeout,
    )
    report = parse(output)
    check_selection(report, [method])
    require(
        report["complete"]
        and report["expected"] == 1
        and report["counts"].get("pass") == 1
        and len(report["cases"]) == 1
        and report["cases"][0]["outcome"] == "pass"
        and all(v == 0 for k, v in report["counts"].items() if k != "pass"),
        f"instrumentation {method} failed (counts={report['counts']}, status={report['runner_status']})",
    )
    return report


def _verify_installed_apks():
    report = json.loads((ROOT / "installed.json").read_text())
    for package, expected in zip((PACKAGE, TEST_PACKAGE), report["apks"], strict=True):
        require(installed_digest(package) == expected, "test target changed")
    return report


def test(inputs):
    report = _verify_installed_apks()
    targets = inputs["classes"]
    require(targets and len(targets) == len(set(targets)) and all(re.fullmatch(r"[A-Za-z0-9_]+(?:#[A-Za-z0-9_]+)?", x)
                            for x in targets), "specify explicit test classes or methods")
    classes = ",".join("app.hermes.android." + target for target in targets)
    screen = offline_display(inputs["width"], inputs["font_scale"], inputs["night"])
    old = probe()
    profile, cores, memory_mb = _load_avd_resources()
    resources = effective_resources(profile, cores, memory_mb)
    report.update(
        api=34, abi="x86_64", display=screen, session=ROOT.name, serial=SERIAL,
        mode="instrumentation, isolated emulator, synthetic data",
        started_utc=time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        deadline_seconds=inputs["timeout"], selected=targets, observations=[],
        **resources,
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


def generate_loopback_certificate(cert_dir):
    """Generate a short-lived (~22h, backdated 120s) RSA-2048 self-signed cert with IP SAN 127.0.0.1."""
    openssl = shutil.which("openssl")
    require(openssl is not None, "openssl is required for loopback HTTPS cold start")
    cert_dir_path = Path(cert_dir)
    cert_path = cert_dir_path / "cert.pem"
    key_path = cert_dir_path / "key.pem"
    ca_work = Path(tempfile.mkdtemp(prefix="ca-", dir=cert_dir_path))
    try:
        csr_path = ca_work / "req.csr"
        cnf_path = ca_work / "openssl.cnf"
        ext_path = ca_work / "ext.cnf"
        index_path = ca_work / "index.txt"
        serial_path = ca_work / "serial"
        newcerts_dir = ca_work / "newcerts"
        newcerts_dir.mkdir(mode=0o700)
        index_path.write_text("", encoding="utf-8")
        serial_path.write_text("01\n", encoding="utf-8")
        cnf_path.write_text(
            "\n".join([
                "[ca]",
                "default_ca = CA_default",
                "",
                "[CA_default]",
                f"dir = {ca_work.as_posix()}",
                f"new_certs_dir = {newcerts_dir.as_posix()}",
                f"database = {index_path.as_posix()}",
                f"serial = {serial_path.as_posix()}",
                "default_md = sha256",
                "policy = policy_any",
                "email_in_dn = no",
                "preserve = no",
                "rand_serial = no",
                "unique_subject = no",
                "",
                "[policy_any]",
                "commonName = supplied",
                "",
            ]),
            encoding="utf-8",
        )
        ext_path.write_text(
            "\n".join([
                "basicConstraints = critical,CA:TRUE,pathlen:0",
                "keyUsage = critical,keyCertSign,digitalSignature,keyEncipherment",
                "extendedKeyUsage = serverAuth",
                "subjectAltName = IP:127.0.0.1",
                "",
            ]),
            encoding="utf-8",
        )
        command(
            openssl, "req", "-newkey", "rsa:2048", "-nodes",
            "-keyout", str(key_path),
            "-out", str(csr_path),
            "-subj", "/CN=127.0.0.1",
            timeout=30,
        )
        if os.name == "posix":
            os.chmod(key_path, 0o600)
        now_utc = datetime.datetime.now(datetime.timezone.utc)
        start_utc = (now_utc - datetime.timedelta(seconds=120)).strftime("%Y%m%d%H%M%SZ")
        end_utc = (now_utc + datetime.timedelta(hours=22)).strftime("%Y%m%d%H%M%SZ")
        command(
            openssl, "ca", "-batch", "-selfsign", "-notext",
            "-config", str(cnf_path),
            "-keyfile", str(key_path),
            "-in", str(csr_path),
            "-out", str(cert_path),
            "-startdate", start_utc,
            "-enddate", end_utc,
            "-extfile", str(ext_path),
            "-md", "sha256",
            timeout=30,
        )
    finally:
        shutil.rmtree(ca_work, ignore_errors=True)
    cert_bytes = cert_path.read_bytes()
    require(1 <= len(cert_bytes) <= MAX_LOOPBACK_CERT_BYTES, "generated loopback certificate size out of bounds")
    cert_text = cert_bytes.decode("utf-8").strip()
    require(
        cert_text.startswith("-----BEGIN CERTIFICATE-----")
        and cert_text.endswith("-----END CERTIFICATE-----"),
        "generated loopback certificate must be pure PEM",
    )
    return cert_path, key_path


class _LoopbackThreadingHTTPServer(http.server.ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def _sanitize_loopback_query(query):
    if not isinstance(query, dict):
        return {}
    sanitized = {}
    for key in sorted(k for k in query if isinstance(k, str) and k in LOOPBACK_SAFE_QUERY_KEYS):
        raw_values = query[key]
        if not isinstance(raw_values, (list, tuple)):
            continue
        cleaned = []
        for raw in raw_values:
            if not isinstance(raw, str):
                continue
            val = raw.strip()[:64]
            if not val:
                continue
            cleaned.append(val)
            if len(cleaned) == 4:
                break
        if not cleaned:
            continue
        sanitized[key] = cleaned[0] if len(cleaned) == 1 else cleaned
    return sanitized


def _parse_non_negative_int_param(query, key, default, maximum=10_000):
    raw_values = query.get(key)
    if not raw_values:
        return default
    raw = raw_values[0]
    if re.fullmatch(r"[0-9]+", raw) is None:
        return None
    val = int(raw)
    return val if 0 <= val <= maximum else None


class LoopbackGatewayServer:
    """Ephemeral read-only TLS server on 127.0.0.1 serving synthetic cold-start GET routes."""

    def __init__(self, cert_path, key_path, token):
        require(isinstance(token, str) and len(token) >= 16, "ephemeral loopback token too short")
        self._token_bytes = token.encode("utf-8")
        self._lock = threading.Lock()
        self._run_t0 = time.monotonic()
        self._requests = []
        self._first_ready_ts = {}
        self._session_epoch = int(time.time())
        self._thread = None
        self._stopped = False

        owner = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, format, *args):
                return

            def _is_authenticated(self):
                auth_header = self.headers.get("Authorization") or ""
                prefix = "Bearer "
                if not auth_header.startswith(prefix):
                    return False
                provided = auth_header[len(prefix):]
                return bool(provided) and hmac.compare_digest(
                    provided.encode("utf-8"),
                    owner._token_bytes,
                )

            def _send_json(self, status, payload, extra_headers=None):
                body = json.dumps(payload, separators=(",", ":")).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Cache-Control", "no-store")
                self.send_header("Connection", "close")
                for header_name, header_value in (extra_headers or ()):
                    self.send_header(header_name, header_value)
                self.end_headers()
                self.wfile.write(body)

            def _synthetic_session_row(self):
                return {
                    "profile": LOOPBACK_PROFILE,
                    "id": LOOPBACK_SESSION_ID,
                    "title": "Synthetic Loopback Cold Start Session",
                    "message_count": 1,
                    "source": "local",
                    "started_at": owner._session_epoch - 60,
                    "last_active": owner._session_epoch,
                    "archived": False,
                    "pinned": False,
                }

            def _reject_method(self):
                started_ts = time.monotonic()
                parts = urlsplit(self.path)
                path = parts.path
                query = parse_qs(parts.query, keep_blank_values=False)
                owner._record(self.command, path, 405, False, query=query, started_ts=started_ts)
                self._send_json(405, {"error": "method_not_allowed"}, [("Allow", "GET")])

            def do_GET(self):
                started_ts = time.monotonic()
                parts = urlsplit(self.path)
                path = parts.path
                query = parse_qs(parts.query, keep_blank_values=False)
                authenticated = self._is_authenticated()

                if path == "/api/status":
                    owner._record("GET", path, 200, authenticated, query=query, started_ts=started_ts)
                    self._send_json(
                        200,
                        {
                            "ok": True,
                            "version": "1.1.2-loopback-synthetic",
                            "gateway_running": True,
                            "gateway_state": "running",
                            "overall": "ok",
                        },
                    )
                    return

                if path == "/api/auth/providers":
                    owner._record("GET", path, 200, authenticated, query=query, started_ts=started_ts)
                    self._send_json(
                        200,
                        {
                            "ok": True,
                            "providers": [
                                {
                                    "name": LOOPBACK_PROVIDER,
                                    "display_name": "Local",
                                    "supports_password": False,
                                }
                            ],
                        },
                    )
                    return

                if not authenticated:
                    owner._record("GET", path, 403, False, query=query, started_ts=started_ts)
                    self._send_json(403, {"error": "forbidden"})
                    return

                if path == "/api/auth/me":
                    owner._record("GET", path, 200, True, query=query, started_ts=started_ts)
                    self._send_json(
                        200,
                        {
                            "authenticated": True,
                            "user_id": LOOPBACK_USER_ID,
                            "provider": LOOPBACK_PROVIDER,
                            "display_name": "Loopback Synthetic",
                            "username": LOOPBACK_USER_ID,
                        },
                    )
                    return

                if path == "/api/profiles":
                    owner._record("GET", path, 200, True, query=query, started_ts=started_ts)
                    self._send_json(
                        200,
                        {
                            "profiles": [
                                {
                                    "name": LOOPBACK_PROFILE,
                                    "display_name": "Default",
                                    "bot_title": "Default",
                                    "is_default": True,
                                    "gateway_running": True,
                                }
                            ],
                            "unfinished_deletes": [],
                        },
                    )
                    return

                if path == "/api/profiles/active":
                    owner._record("GET", path, 200, True, query=query, started_ts=started_ts)
                    self._send_json(200, {"active": LOOPBACK_PROFILE, "current": LOOPBACK_PROFILE})
                    return

                if path == "/api/profiles/sessions":
                    offset = _parse_non_negative_int_param(query, "offset", 0)
                    limit = _parse_non_negative_int_param(query, "limit", 100)
                    if offset is None or limit is None or limit == 0:
                        owner._record("GET", path, 400, True, query=query, started_ts=started_ts)
                        self._send_json(400, {"error": "invalid_query"})
                        return
                    rows = [self._synthetic_session_row()] if offset == 0 else []
                    owner._record("GET", path, 200, True, query=query, started_ts=started_ts)
                    self._send_json(
                        200,
                        {
                            "sessions": rows,
                            "profile_totals": {LOOPBACK_PROFILE: 1},
                            "errors": [],
                            "total": 1,
                            "offset": offset,
                            "limit": limit,
                        },
                    )
                    return

                if path == "/api/sessions":
                    offset = _parse_non_negative_int_param(query, "offset", 0)
                    limit = _parse_non_negative_int_param(query, "limit", 40)
                    if offset is None or limit is None or limit == 0:
                        owner._record("GET", path, 400, True, query=query, started_ts=started_ts)
                        self._send_json(400, {"error": "invalid_query"})
                        return
                    rows = [self._synthetic_session_row()] if offset == 0 else []
                    owner._record("GET", path, 200, True, query=query, started_ts=started_ts)
                    self._send_json(
                        200,
                        {
                            "sessions": rows,
                            "total": 1,
                            "offset": offset,
                            "limit": limit,
                        },
                    )
                    return

                if path == f"/api/sessions/{LOOPBACK_SESSION_ID}/messages":
                    profile = (query.get("profile") or [LOOPBACK_PROFILE])[0]
                    offset = _parse_non_negative_int_param(query, "offset", 0)
                    limit = _parse_non_negative_int_param(query, "limit", 40)
                    if offset is None or limit is None or limit == 0:
                        owner._record("GET", path, 400, True, query=query, started_ts=started_ts)
                        self._send_json(400, {"error": "invalid_query"})
                        return
                    rows = (
                        [{"id": 1, "role": "assistant", "content": LOOPBACK_CACHED_REPLY}]
                        if offset == 0 and profile == LOOPBACK_PROFILE
                        else []
                    )
                    owner._record("GET", path, 200, True, query=query, started_ts=started_ts)
                    self._send_json(
                        200,
                        {
                            "profile": profile,
                            "session_id": LOOPBACK_SESSION_ID,
                            "pagination": {
                                "order": "latest",
                                "limit": limit,
                                "offset": offset,
                                "returned": len(rows),
                                "has_more": False,
                            },
                            "messages": rows,
                        },
                    )
                    return

                owner._record("GET", path, 404, True, query=query, started_ts=started_ts)
                self._send_json(404, {"error": "not_found"})

            do_POST = _reject_method
            do_PUT = _reject_method
            do_DELETE = _reject_method
            do_PATCH = _reject_method
            do_HEAD = _reject_method
            do_OPTIONS = _reject_method
            do_TRACE = _reject_method

        server = _LoopbackThreadingHTTPServer((LOOPBACK_HOST, 0), Handler)
        try:
            ssl_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            ssl_ctx.minimum_version = ssl.TLSVersion.TLSv1_2
            ssl_ctx.load_cert_chain(certfile=str(cert_path), keyfile=str(key_path))
            server.socket = ssl_ctx.wrap_socket(server.socket, server_side=True)
        except BaseException:
            server.server_close()
            raise
        self._server = server
        self.port = server.server_address[1]
        require(1024 <= self.port <= 65535, f"unexpected loopback server port: {self.port}")

    def _record(self, method, path, status, authenticated, query=None, started_ts=None):
        ts = time.monotonic()
        raw_start = ts if started_ts is None else started_ts
        with self._lock:
            elapsed_ms = round(max(0.0, (ts - self._run_t0) * 1000.0), 2)
            started_ms = min(elapsed_ms, round(max(0.0, (raw_start - self._run_t0) * 1000.0), 2))
            duration_ms = round(max(0.0, (ts - raw_start) * 1000.0), 2)
            self._requests.append({
                "method": method,
                "path": path,
                "status": status,
                "authenticated": bool(authenticated),
                "elapsed_ms": elapsed_ms,
                "started_ms": started_ms,
                "duration_ms": duration_ms,
                "query": _sanitize_loopback_query(query),
            })
            if (
                method == "GET"
                and status == 200
                and authenticated
                and path in LOOPBACK_REQUIRED_PATHS
                and path not in self._first_ready_ts
            ):
                self._first_ready_ts[path] = ts

    def mark_run_start(self, t0=None):
        start = time.monotonic() if t0 is None else t0
        with self._lock:
            self._run_t0 = start
            self._requests.clear()
            self._first_ready_ts.clear()

    def gateway_ready_ms(self):
        with self._lock:
            if not LOOPBACK_REQUIRED_PATHS <= self._first_ready_ts.keys():
                return None
            ready_ts = max(self._first_ready_ts[p] for p in LOOPBACK_REQUIRED_PATHS)
            return round(max(0.0, (ready_ts - self._run_t0) * 1000.0), 2)

    def missing_required_paths(self):
        with self._lock:
            return sorted(LOOPBACK_REQUIRED_PATHS - self._first_ready_ts.keys())

    def requests_snapshot(self):
        with self._lock:
            return [
                {
                    **item,
                    "query": {
                        k: list(v) if isinstance(v, list) else v
                        for k, v in item["query"].items()
                    },
                }
                for item in self._requests
            ]

    def start(self):
        if self._thread is not None:
            return
        self._thread = threading.Thread(
            target=self._server.serve_forever,
            kwargs={"poll_interval": 0.1},
            name="hermes-loopback-https",
            daemon=True,
        )
        self._thread.start()

    def stop(self):
        if self._stopped:
            return
        self._stopped = True
        try:
            if self._thread is not None:
                self._server.shutdown()
                self._thread.join(timeout=5)
        finally:
            self._server.server_close()


def cold_start(inputs):
    """Measure seeded out-of-process cold start from dead PID to verified composer input."""
    _verify_installed_apks()
    runs = inputs.get("runs", 3)
    timeout = inputs.get("timeout", 120)
    loopback_gateway = inputs.get("loopback_gateway", False)
    require(type(runs) is int and 1 <= runs <= 10, "runs must be between 1 and 10")
    require(type(timeout) is int and 10 <= timeout <= 600, "timeout must be between 10 and 600")
    require(type(loopback_gateway) is bool, "loopback_gateway must be a boolean")
    screen = offline_display(inputs["width"], inputs["font_scale"], inputs["night"])
    profile, cores, memory_mb = _load_avd_resources()
    resources = effective_resources(profile, cores, memory_mb)
    started_utc = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    run_results = []
    seed_attempted = False
    primary_error = None
    temp_dir = None
    server = None
    guest_port = None
    reverse_active = False
    clear_method = LOOPBACK_CLEAR_METHOD if loopback_gateway else COLD_START_CLEAR_METHOD
    seed_method = LOOPBACK_SEED_METHOD if loopback_gateway else COLD_START_SEED_METHOD
    clear_args = COLD_START_FIXTURE_ARGS
    seed_args = COLD_START_FIXTURE_ARGS
    try:
        if loopback_gateway:
            temp_dir = tempfile.TemporaryDirectory(prefix="hermes-loopback-")
            cert_path, key_path = generate_loopback_certificate(temp_dir.name)
            pem_bytes = cert_path.read_bytes()
            require(1 <= len(pem_bytes) <= MAX_LOOPBACK_CERT_BYTES, "loopback certificate size out of bounds")
            cert_b64 = base64.b64encode(pem_bytes).decode("ascii")
            require(re.fullmatch(r"[A-Za-z0-9+/=]+", cert_b64) is not None, "invalid base64 certificate")
            token = secrets.token_urlsafe(32)
            server = LoopbackGatewayServer(cert_path, key_path, token)
            server.start()
            guest_port = server.port
            adb("reverse", f"tcp:{guest_port}", f"tcp:{guest_port}", timeout=30)
            reverse_active = True
            clear_args = (*COLD_START_FIXTURE_ARGS, "-e", "loopbackPort", str(guest_port))
            seed_args = (
                *COLD_START_FIXTURE_ARGS,
                "-e", "loopbackPort", str(guest_port),
                "-e", "loopbackCertB64", cert_b64,
                "-e", "loopbackToken", token,
            )

        for run_index in range(1, runs + 1):
            # Reset synthetic account/draft state before every run so ComposerDraftStore cannot leak across runs.
            shell("am", "force-stop", PACKAGE, timeout=30)
            seed_attempted = True
            _run_instrumentation_method(clear_method, extra_args=clear_args, timeout=120)
            _run_instrumentation_method(seed_method, extra_args=seed_args, timeout=120)
            shell("am", "force-stop", PACKAGE, timeout=30)
            stop_deadline = time.monotonic() + 5.0
            while _pids_for_package(PACKAGE):
                require(time.monotonic() < stop_deadline, "process still alive before cold start")
                time.sleep(0.1)
            process_was_dead_before_start = True
            probe_text = f"{COLD_START_PROBE_TEXT}-{run_index}"

            dump_count = 0
            dump_overhead_ms = 0.0

            def dump_ui(deadline):
                nonlocal dump_count, dump_overhead_ms
                remaining = max(5.0, min(30.0, deadline - time.monotonic()))
                dt0 = time.monotonic()
                try:
                    return shell(
                        f"rm -f {COLD_START_UI_XML} && uiautomator dump {COLD_START_UI_XML} >/dev/null && cat {COLD_START_UI_XML}",
                        timeout=remaining,
                    )
                finally:
                    dump_overhead_ms += (time.monotonic() - dt0) * 1000.0
                    dump_count += 1

            def poll_ui(deadline, matcher, timeout_msg):
                while True:
                    xml_text = None
                    try:
                        xml_text = dump_ui(deadline)
                        matched = matcher(xml_text)
                        if matched is not None:
                            return matched
                    except (RuntimeError, subprocess.TimeoutExpired) as exc:
                        msg = str(exc)
                        if "unsafe XML construct" in msg:
                            raise
                        if time.monotonic() >= deadline:
                            raise RuntimeError(f"{timeout_msg} (last dump error: {exc})") from exc
                        transient = (
                            isinstance(exc, subprocess.TimeoutExpired)
                            or xml_text is None
                            or any(
                                marker in msg
                                for marker in (
                                    "missing UI hierarchy XML",
                                    "truncated UI hierarchy XML",
                                    "invalid UI hierarchy XML",
                                )
                            )
                        )
                        if not transient:
                            raise
                    require(time.monotonic() < deadline, timeout_msg)
                    time.sleep(0.25)

            t0 = time.monotonic()
            if server is not None:
                server.mark_run_start(t0)
            deadline = t0 + timeout
            am_out = shell(
                "am", "start", "-W", "-S", "-n", f"{PACKAGE}/app.hermes.android.MainActivity",
                timeout=min(timeout, 90),
            )
            am_start = parse_am_start(am_out)
            require(am_start["status"] == "ok", f"am start failed with status {am_start['status']}")
            require(am_start["launch_state"] == "COLD",
                    f"expected LaunchState=COLD, got {am_start['launch_state']}")
            require(bool(_pids_for_package(PACKAGE)), "app process not running after am start")

            composer = poll_ui(deadline, find_composer_node, "timed out waiting for visible chat composer")
            cold_to_composer_visible_ms = round((time.monotonic() - t0) * 1000.0, 2)

            cx, cy = composer["center"]
            shell("input", "tap", str(cx), str(cy), timeout=15)
            poll_ui(
                deadline,
                lambda xml: find_focused_composer_node(xml, target_bounds=composer["bounds"]),
                "timed out waiting for focused chat composer",
            )
            cold_to_composer_focused_ms = round((time.monotonic() - t0) * 1000.0, 2)

            shell("input", "text", probe_text, timeout=15)
            poll_ui(
                deadline,
                lambda xml: find_composer_with_text(xml, probe_text),
                "timed out verifying synthetic composer input",
            )
            cold_to_composer_input_verified_ms = round((time.monotonic() - t0) * 1000.0, 2)

            gateway_ready_ms = None
            if server is not None:
                while True:
                    gateway_ready_ms = server.gateway_ready_ms()
                    if gateway_ready_ms is not None:
                        break
                    if time.monotonic() >= deadline:
                        missing = ", ".join(server.missing_required_paths())
                        raise RuntimeError(
                            f"timed out waiting for authenticated loopback cold-start sequence (missing: {missing})"
                        )
                    time.sleep(0.1)

            entry = {
                "run_index": run_index,
                "probe_text": probe_text,
                "process_was_dead_before_start": process_was_dead_before_start,
                "am_start": am_start,
                "cold_to_composer_visible_ms": cold_to_composer_visible_ms,
                "cold_to_composer_focused_ms": cold_to_composer_focused_ms,
                "cold_to_composer_input_verified_ms": cold_to_composer_input_verified_ms,
                "uiautomator_dump_count": dump_count,
                "uiautomator_overhead_ms": round(dump_overhead_ms, 2),
                "gateway_ready_ms": gateway_ready_ms,
                "offline_mode": not loopback_gateway,
            }
            if server is not None:
                entry["loopback_requests"] = server.requests_snapshot()
            run_results.append(entry)
    except BaseException as exc:
        primary_error = exc
        raise
    finally:
        cleanup_errors = []
        try:
            shell("am", "force-stop", PACKAGE, timeout=30)
        except (OSError, RuntimeError, subprocess.SubprocessError) as exc:
            cleanup_errors.append(f"force-stop: {exc}")
        try:
            shell("rm", "-f", COLD_START_UI_XML, check=False, timeout=15)
        except (OSError, RuntimeError, subprocess.SubprocessError) as exc:
            cleanup_errors.append(f"rm xml: {exc}")
        if seed_attempted:
            try:
                _run_instrumentation_method(clear_method, extra_args=clear_args, timeout=120)
            except (OSError, RuntimeError, subprocess.SubprocessError) as exc:
                cleanup_errors.append(f"clear seed: {exc}")
        if reverse_active and guest_port is not None:
            try:
                adb("reverse", "--remove", f"tcp:{guest_port}", timeout=30)
            except (OSError, RuntimeError, subprocess.SubprocessError) as exc:
                cleanup_errors.append(f"reverse remove: {exc}")
        if server is not None:
            try:
                server.stop()
            except (OSError, RuntimeError, subprocess.SubprocessError) as exc:
                cleanup_errors.append(f"loopback server stop: {exc}")
        if temp_dir is not None:
            try:
                temp_dir.cleanup()
            except OSError as exc:
                cleanup_errors.append(f"temp cert cleanup: {exc}")
        if cleanup_errors:
            detail = "; ".join(cleanup_errors)
            if primary_error is None:
                raise RuntimeError(f"cold-start cleanup failed: {detail}")
            if hasattr(primary_error, "add_note"):
                primary_error.add_note(f"cold-start cleanup failed: {detail}")

    return {
        "mode": (
            "out_of_process_cold_start_loopback_https_synthetic"
            if loopback_gateway
            else "out_of_process_cold_start_offline_synthetic"
        ),
        **resources,
        "api": 34,
        "abi": "x86_64",
        "display": screen,
        "session": ROOT.name,
        "serial": SERIAL,
        "started_utc": started_utc,
        "runs": run_results,
    }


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
                and INSTANCE.stat().st_uid == os.getuid() and INSTANCE.read_text() == f"{generation} {pid}\n",
                "emulator instance changed")
        env_entries = (proc / "environ").read_bytes().split(b"\0")
        require(f"INVOCATION_ID={generation}".encode("ascii") in env_entries,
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
        if any(k in inputs for k in ("profile", "cores", "memory_mb")):
            profile = inputs.get("profile", "shared")
            cores = inputs.get("cores", 2)
            memory_mb = inputs.get("memory_mb", 1536)
            validate_resources(profile, cores, memory_mb)
        else:
            profile, cores, memory_mb = _load_avd_resources()
        for _ in range(120):
            if not GROUP.is_dir():
                raise RuntimeError("emulator stopped, inspect status")
            try:
                check_device()
                return {"ready": True, "name": NAME, "serial": SERIAL,
                        **effective_resources(profile, cores, memory_mb)}
            except (IndexError, RuntimeError, subprocess.TimeoutExpired):
                time.sleep(2)
        raise RuntimeError("emulator did not become ready")
    if action == "install":
        return install(inputs)
    if action == "test":
        check_device()
        return test(inputs)
    if action == "cold-start":
        check_device()
        return cold_start(inputs)
    if action == "clean":
        require(not GROUP.exists(), "stop the lab first")
        require(not GROUP.with_name(ROOT.name + "-gradle.service").exists(), "stop the lab build first")
        # No privileged recursion. Delete just this lab's direct entries as its own UID.
        require(shutil.rmtree.avoids_symlink_attacks, "safe traversal required")
        require(not any(len(parts) > 4 and parts[4].startswith(str(ROOT) + "/")
                        for parts in (line.split() for line in Path("/proc/self/mountinfo").read_text().splitlines())),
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
    args = sys.argv[1:]
    require(len(args) in (5, 6), "unexpected arguments")
    session, serial, port, action, options = args[:5]
    storage = args[5] if len(args) == 6 else "cache"
    value = configure(session, int(serial), int(port), storage)
    if action == "init":
        prepare(value)
    marker(value)
    if action == "emulator":
        opts = json.loads(options)
        supervise(
            int(serial), int(port), opts["gpu"],
            opts.get("profile", "shared"),
            opts.get("cores", 2),
            opts.get("memory_mb", 1536),
        )
    elif action != "init":
        print(json.dumps(destination(action, json.loads(options)), ensure_ascii=True))
