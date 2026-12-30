"""Hermes debug instrumentation over SSH with an isolated systemd user and network."""
import argparse
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import zipfile

import apk_stream
import device

HERE = Path(__file__).resolve().parent
SDK = "/opt/android-sdk"
PROJECT_MOUNT = "/srv/hermes-android"
PROJECT_LAB_ROOT = "/srv/hermes-android/lab"
APP_ID = "app.hermes.android.debug"
LIMITS = {150: 6, 200: 12, 250: 12, 300: 16, 400: 20, 500: 24}


def check(ok, problem):
    if not ok:
        raise ValueError(problem)


def quoted(value):
    return shlex.quote(str(value))


def source(filename):
    return (HERE / filename).read_text(encoding="utf-8")


def parse_cpu(value):
    if isinstance(value, str) and value == "unlimited":
        return "unlimited"
    if isinstance(value, bool) or not re.fullmatch(r"[0-9]+", str(value)):
        raise argparse.ArgumentTypeError("CPU quota must be an allowed integer or 'unlimited'")
    parsed = int(value)
    if parsed not in LIMITS:
        allowed = ", ".join(map(str, sorted(LIMITS)))
        raise argparse.ArgumentTypeError(f"unsupported CPU quota (allowed: {allowed} or 'unlimited')")
    return parsed


def validate_start_options(profile, cpu, cores, memory_mb):
    check(profile in ("shared", "dedicated"), "invalid resource profile")
    check(cpu == "unlimited" or (type(cpu) is int and cpu in LIMITS), "unsupported CPU quota")
    check(cpu != "unlimited" or profile == "dedicated",
          "unlimited CPU requires --profile dedicated")
    check(type(cores) is int and 2 <= cores <= 8, "cores must be between 2 and 8")
    check(profile == "dedicated" or cores == 2, "custom cores require --profile dedicated")
    check(type(memory_mb) is int and 1536 <= memory_mb <= 4096,
          "memory-mb must be between 1536 and 4096")
    check(profile == "dedicated" or memory_mb == 1536,
          "custom memory-mb requires --profile dedicated")


def local_apk(path, index, tools):
    """Both application ID and Android debug identity are mandatory before transfer."""
    path = Path(path)
    check(path.is_file() and not path.is_symlink(), "missing or linked APK")
    check(path.name == apk_stream.NAMES[index], "unexpected APK name")
    cert = subprocess.run(
        [str(tools / ("apksigner.bat" if os.name == "nt" else "apksigner")),
         "verify", "--print-certs", str(path)], stdout=subprocess.PIPE, text=True,
        errors="replace", check=True,
    ).stdout
    names = re.findall(r"certificate DN: (.*)", cert)
    check(len(names) == 1 and "CN=Android Debug" in names[0], "expected one Android Debug signer")
    signer = re.findall(r"certificate SHA-256 digest: ([0-9a-fA-F]{64})", cert)
    check(len(signer) == 1, "missing signer fingerprint")
    manifest = subprocess.check_output(
        [str(tools / ("aapt2.exe" if os.name == "nt" else "aapt2")), "dump", "badging", str(path)],
        text=True, errors="replace",
    )
    expected = APP_ID + (".test" if index else "")
    check(f"package: name='{expected}'" in manifest and "application-debuggable" in manifest,
          "only Hermes debug builds are accepted")
    if not index:
        check("native-code: 'x86_64'" in manifest, "expected x86_64")
    with zipfile.ZipFile(path) as entries:
        for name in entries.namelist():
            check(not re.search(
                r"(?i)\.(jks|keystore|key|p12|pfx|sqlite|db|log)$|(^|/)(\.env|\.ssh|local.properties|credentials|google-services.json)(/|$)",
                name), "unexpected private file in APK")
    return apk_stream.digest(path), signer[0]


class Lab:
    def __init__(self, args):
        check(re.fullmatch(r"[a-f0-9]{8}", args.session), "use eight lower-case hex digits")
        check(re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.@:-]*", args.host), "invalid SSH host")
        check(5554 <= args.port <= 5682 and args.port % 2 == 0 and
              5040 <= args.adb < 5554, "invalid emulator or ADB ports")
        storage = getattr(args, "storage", "cache")
        check(storage in ("cache", "project"), "invalid storage mode")
        profile = getattr(args, "profile", "shared")
        check(profile in ("shared", "dedicated"), "invalid resource profile")
        self.storage = storage
        self.profile = profile
        self.sudo = bool(getattr(args, "sudo", False))
        self.priv = "sudo -n " if self.sudo else ""
        self.name = "hav-" + args.session
        self.options = [self.name, str(args.port), str(args.adb)]
        self.marker_line = f"v1 {self.name} {args.port} {args.adb}" + (
            " project" if self.storage == "project" else "")
        self.marker_text = self.marker_line + "\n"
        self.ssh = ["ssh", "-T", "-o", "BatchMode=yes", "-o", "IdentitiesOnly=yes",
                    "-o", "ForwardAgent=no", "-o", "ClearAllForwardings=yes",
                    "-o", "UpdateHostKeys=no", "-o", "StrictHostKeyChecking=yes",
                    "-o", "ConnectTimeout=8", "-o", "ServerAliveInterval=15",
                    "-o", "ServerAliveCountMax=3"]
        if args.identity:
            self.ssh.extend(["-i", str(args.identity)])
        self.ssh.append(args.host)
        self.anchor = self.name + "-anchor.service"
        self.avd = self.name + "-avd.service"
        if self.storage == "project":
            self.base = self.private = f"{PROJECT_LAB_ROOT}/{self.name}"
        else:
            self.base = "/var/cache/" + self.name
            self.private = "/var/cache/private/" + self.name

    def device_args(self, action, payload=None):
        args = [*self.options, action, json.dumps(payload or {})]
        if self.storage != "cache":
            args.append(self.storage)
        return args

    def project_parent_checks(self):
        return f"""mountpoint -q {PROJECT_MOUNT}
test ! -L {PROJECT_MOUNT}
test -d {PROJECT_MOUNT}
test ! -L {PROJECT_LAB_ROOT}
test -d {PROJECT_LAB_ROOT}
mount_real=$(realpath -e {PROJECT_MOUNT})
test "$mount_real" = "{PROJECT_MOUNT}"
lab_real=$(realpath -e {PROJECT_LAB_ROOT})
test "$lab_real" = "{PROJECT_LAB_ROOT}"
lab_target=$(findmnt -n -o TARGET --target {PROJECT_LAB_ROOT})
test "$lab_target" = "{PROJECT_MOUNT}"
mount_uid=$(stat -c %u {PROJECT_MOUNT})
test "$mount_uid" = 0
mount_mode=$(stat -c %a {PROJECT_MOUNT})
test "$mount_mode" = 755 -o "$mount_mode" = 711
lab_uid=$(stat -c %u {PROJECT_LAB_ROOT})
invoker_uid=$(id -u)
test "$lab_uid" = 0 -o "$lab_uid" = "$invoker_uid"
lab_mode=$(stat -c %a {PROJECT_LAB_ROOT})
test "$lab_mode" = 755 -o "$lab_mode" = 711
"""

    def project_dir_checks(self):
        return f"""test ! -L {self.private}
test -d {self.private}
dir_real=$(realpath -e {self.private})
test "$dir_real" = "{self.private}"
dir_target=$(findmnt -n -o TARGET --target {self.private})
test "$dir_target" = "{PROJECT_MOUNT}"
mounts=$(awk -v p={self.private} '$5 == p || index($5, p "/") == 1 {{print $5; exit}}' /proc/self/mountinfo)
test -z "$mounts"
mp=0
mountpoint -q {self.private} || mp=$?
test "$mp" = 32
"""

    def call(self, script, data=b"", timeout=120):
        # The SSH command is built exclusively from fixed entry points and checked arguments.
        full_script = "set -euo pipefail\n" + script
        if data:
            cmd = [*self.ssh, "bash -ec " + quoted(full_script)]
            stdin_data = data
        else:
            cmd = [*self.ssh, "bash -es"]
            stdin_data = full_script.encode("utf-8")
        p = subprocess.run(cmd, input=stdin_data, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout)
        if p.returncode:
            raise RuntimeError(f"remote operation exited {p.returncode}")
        return p.stdout.decode("utf-8", "replace").strip()

    def ownership(self):
        tail = (
            self.project_parent_checks()
            + self.project_dir_checks()
            + f'dir_owner=$({self.priv}stat -c %u:%g:%a {self.private})\n'
            + 'target_gid=$(id -g "$n")\n'
            + 'test "$dir_owner" = "$target_uid:$target_gid:700"\n'
            if self.storage == "project"
            else f'base_real=$({self.priv}realpath -e {self.base})\ntest "$base_real" = "{self.private}"\n'
        )
        return f"""
a={self.anchor}
n={self.name}
active_state=$(systemctl is-active "$a")
test "$active_state" = active
transient=$(systemctl show "$a" -p Transient --value)
test "$transient" = yes
dynamic_user=$(systemctl show "$a" -p DynamicUser --value)
test "$dynamic_user" = yes
unit_user=$(systemctl show "$a" -p User --value)
test "$unit_user" = "$n"
private_net=$(systemctl show "$a" -p PrivateNetwork --value)
test "$private_net" = yes
pid=$(systemctl show "$a" -p MainPID --value)
test "$pid" -gt 1
proc_uid=$(stat -c %u /proc/$pid)
target_uid=$(id -u "$n")
test "$proc_uid" = "$target_uid"
ns_pid=$({self.priv}readlink /proc/$pid/ns/net)
ns_init=$({self.priv}readlink /proc/1/ns/net)
test -n "$ns_pid" && test -n "$ns_init" && test "$ns_pid" != "$ns_init"
{tail}"""

    def unit(self, role="worker", cpu=60):
        name = self.name
        props = {
            "User": name, "DynamicUser": "yes",
        }
        if self.storage == "cache":
            props.update(CacheDirectory=name, CacheDirectoryMode="0700")
        props.update({
            "UMask": "0077", "SupplementaryGroups": "kvm",
            "WorkingDirectory": "/" if (self.storage == "project" and role == "anchor") else self.base,
            "PrivateTmp": "yes", "NoNewPrivileges": "yes",
            "ProtectHome": "yes", "ProtectSystem": "strict", "ProtectKernelModules": "yes",
            "ProtectKernelTunables": "yes", "ProtectKernelLogs": "yes",
            "ProtectControlGroups": "yes", "RestrictSUIDSGID": "yes", "ReadOnlyPaths": SDK,
            "MemorySwapMax": 0, "TasksMax": 192, "TimeoutStopSec": 25,
            "KillMode": "control-group", "RuntimeMaxSec": 1200,
        })
        if self.profile == "shared":
            check(cpu != "unlimited", "unlimited CPU requires --profile dedicated")
            props.update({
                "Nice": 10, "CPUWeight": 10, "IOWeight": 10, "CPUQuota": f"{cpu}%",
                "IOSchedulingClass": "idle", "CPUQuotaPeriodSec": "10ms", "MemoryMax": "1200M",
            })
        elif role == "worker":
            props.update(CPUAccounting="yes", IOAccounting="yes", MemoryAccounting="yes",
                         TasksMax=1024)
        if self.storage == "project" and role != "anchor":
            props["ReadWritePaths"] = self.private
        options = [self.priv + "systemd-run", "--collect", "--service-type=exec", "--quiet",
                   "--setenv=LANG=C.UTF-8", "--setenv=HOME=" + self.base,
                   "--setenv=ANDROID_HOME=" + SDK]
        if role == "anchor":
            options.append("--unit=" + self.anchor)
            props.update(PrivateNetwork="yes", MemoryMax="128M", RuntimeMaxSec="6h")
        else:
            options.append('--property=NetworkNamespacePath="/proc/$pid/ns/net"')
            props.update(BindsTo=self.anchor, After=self.anchor)
        if role == "worker":
            options.extend(["--wait", "--pipe"])
        else:
            props.update(StandardOutput="null", StandardError="null")
        if role == "avd":
            options.append("--unit=" + self.avd)
            if self.profile == "dedicated":
                props.update(CPUAccounting="yes", IOAccounting="yes", MemoryAccounting="yes",
                             RuntimeMaxSec="2h", TasksMax=1024)
                if cpu != "unlimited":
                    check(type(cpu) is int and cpu in LIMITS, "unsupported CPU quota")
                    cap = LIMITS[cpu]
                    props.update(CPUQuota=f"{cpu}%", CPUQuotaPeriodSec="10ms",
                                 MemoryHigh=f"{int(cap * .8)}G", MemoryMax=f"{cap}G")
            else:
                cap = LIMITS[cpu]
                props.update(MemoryHigh=f"{int(cap * .8)}G", MemoryMax=f"{cap}G",
                             RuntimeMaxSec="2h", TasksMax=512)
        options.extend(f"--property={key}={value}" for key, value in props.items())
        return " ".join(options)

    def worker(self, action, payload=None, timeout=120):
        arguments = shlex.join(self.device_args(action, payload))
        script = self.ownership() + self.unit() + " /usr/bin/python3 -I -B - " + arguments
        code = (source("device.py") + "\nmain()\n").encode("utf-8")
        output = self.call(script, code, timeout)
        return json.loads(output) if output else {}

    def capacity(self):
        # Operators check existing application services independently. No host network changes.
        parent_checks = self.project_parent_checks() if self.storage == "project" else ""
        df_target = PROJECT_LAB_ROOT if self.storage == "project" else "/var/cache"
        if self.profile == "dedicated":
            mem_floor = 8388608
            shell_gates = (
                f'test "$mem" -gt {mem_floor} && test "$free" -gt 20971520\n'
                'test "$swapin" -lt 256 && test "$swapout" -lt 2048'
            )
        else:
            mem_floor = 18874368
            shell_gates = (
                f'test "$mem" -gt {mem_floor} && test "$free" -gt 20971520\n'
                'test "$idle" -ge 40 && test "$wait" -le 5 && test "$swapin" -lt 256 && test "$swapout" -lt 2048'
            )
        status = self.call(f"""{parent_checks}
for p in cpu memory io; do
  test -r "/proc/pressure/$p"
done
read -r idle wait swapin swapout <<<"$(vmstat -w 1 3 | tail -1 | awk '{{print $15,$16,$7,$8}}')"
mem=$(awk '/^MemAvailable:/{{print $2}}' /proc/meminfo)
free=$(df -Pk {df_target} | awk 'NR==2 {{print $4}}')
{shell_gates}
echo "METRICS $idle $wait $swapin $swapout $mem $free"
for p in cpu memory io; do
  echo "PSI $p"
  cat "/proc/pressure/$p"
done
""")
        metrics_line = None
        psi_raw = {}
        current_psi = None
        for line in status.splitlines():
            if line.startswith("METRICS "):
                metrics_line = line[8:]
                current_psi = None
            elif line.startswith("PSI "):
                current_psi = line[4:].strip()
                psi_raw[current_psi] = []
            elif current_psi is not None:
                psi_raw[current_psi].append(line)
        check(metrics_line is not None and set(psi_raw) == {"cpu", "memory", "io"},
              "incomplete host capacity or PSI report")
        values = list(map(int, metrics_line.split()))
        idle, wait, si, so, mem, free = values
        if self.profile == "dedicated":
            check(si < 256 and so < 2048 and mem > mem_floor and free > 20971520,
                  "host busy, avoid adding work")
        else:
            check(idle >= 40 and wait <= 5 and si < 256 and so < 2048 and mem > mem_floor
                  and free > 20971520, "host busy, avoid adding work")
        try:
            psi = {name: device.parse_psi("\n".join(rows)) for name, rows in psi_raw.items()}
        except RuntimeError as exc:
            raise ValueError(f"invalid host PSI report: {exc}") from exc
        psi_ok = (device.host_psi_admitted_dedicated(psi) if self.profile == "dedicated"
                  else device.host_psi_admitted(psi))
        check(psi_ok, "host PSI busy, avoid adding work")
        return dict(profile=self.profile, idle=idle, io_wait=wait, swap_in=si, swap_out=so,
                    available_kib=mem, disk_available_kib=free, psi=psi)

    def init(self):
        self.capacity()
        if self.storage == "cache":
            self.call(f"""
test -c /dev/kvm
test -f {SDK}/system-images/android-34/google_apis/x86_64/system.img
test ! -e {self.base}
test ! -L {self.base}
{self.priv}test ! -e {self.private}
{self.priv}test ! -L {self.private}
anchor_state=$(systemctl show {self.anchor} -p LoadState --value)
test "$anchor_state" = not-found
avd_state=$(systemctl show {self.avd} -p LoadState --value)
test "$avd_state" = not-found
if getent passwd {self.name} >/dev/null; then exit 3; fi
</dev/null {self.unit("anchor", 10)} /usr/bin/sleep infinity
""")
        else:
            self.call(f"""
test -c /dev/kvm
test -f {SDK}/system-images/android-34/google_apis/x86_64/system.img
{self.project_parent_checks()}test ! -e {self.private}
test ! -L {self.private}
anchor_state=$(systemctl show {self.anchor} -p LoadState --value)
test "$anchor_state" = not-found
avd_state=$(systemctl show {self.avd} -p LoadState --value)
test "$avd_state" = not-found
if getent passwd {self.name} >/dev/null; then exit 3; fi
</dev/null {self.unit("anchor", 10)} /usr/bin/sleep infinity
setup_ok=0
cleanup_anchor() {{
  if [ "$setup_ok" != 1 ]; then
    {self.priv}systemctl stop {self.anchor} >/dev/null 2>&1 || true
  fi
}}
trap cleanup_anchor EXIT
uid=$(id -u {self.name})
gid=$(id -g {self.name})
case "$uid" in ''|*[!0-9]*) exit 1;; esac
case "$gid" in ''|*[!0-9]*) exit 1;; esac
test "$uid" -ge 61184 -a "$uid" -le 65519 -a "$uid" -eq "$gid"
{self.priv}mkdir -m 0700 -- {self.private}
{self.priv}chown -h -- "$uid:$gid" {self.private}
setup_ok=1
trap - EXIT
""")
        self.worker("init")
        return self.worker("status")

    def resume(self):
        """Reattach an interrupted, id-mapped lab without initializing a replacement."""
        self.capacity()
        _, port, adb = self.options
        if self.storage == "cache":
            self.call(f"""
test -c /dev/kvm
test -f {SDK}/system-images/android-34/google_apis/x86_64/system.img
for unit in {self.anchor} {self.avd} {self.name}-gradle.service; do
  unit_state=$(systemctl show "$unit" -p LoadState --value)
  test "$unit_state" = not-found
done
result=0
getent passwd {self.name} >/dev/null || result=$?
test "$result" = 2
test -L {self.base}
base_real=$({self.priv}realpath -e {self.base})
test "$base_real" = "{self.private}"
{self.priv}test ! -L {self.private}
{self.priv}test -d {self.private}
private_meta=$({self.priv}stat -c %u:%g:%a {self.private})
IFS=: read -r old_uid old_gid old_mode <<<"$private_meta"
case "$old_uid" in ''|*[!0-9]*) exit 1;; esac
case "$old_gid" in ''|*[!0-9]*) exit 1;; esac
test "$old_mode" = 700
test "$old_uid" -eq "$old_gid"
if test "$old_uid" -ne 65534; then
  test "$old_uid" -ge 61184 -a "$old_uid" -le 65519
  r_pw=0
  getent passwd "$old_uid" >/dev/null || r_pw=$?
  test "$r_pw" = 2
  r_gr=0
  getent group "$old_gid" >/dev/null || r_gr=$?
  test "$r_gr" = 2
fi
marker={self.private}/.hermes-android-verification-v1
{self.priv}test -f "$marker"
{self.priv}test ! -L "$marker"
marker_meta=$({self.priv}stat -c %u:%g:%h "$marker")
test "$marker_meta" = "$old_uid:$old_gid:1"
printf '%s\\n' '{self.marker_line}' | {self.priv}cmp -s - "$marker"
listeners=$(ss -ltnH '( sport = :{port} or sport = :{int(port) + 1} or sport = :{adb} )')
test -z "$listeners"
</dev/null {self.unit("anchor", 10)} /usr/bin/sleep infinity
""")
        else:
            self.call(f"""
test -c /dev/kvm
test -f {SDK}/system-images/android-34/google_apis/x86_64/system.img
{self.project_parent_checks()}for unit in {self.anchor} {self.avd} {self.name}-gradle.service; do
  unit_state=$(systemctl show "$unit" -p LoadState --value)
  test "$unit_state" = not-found
done
result=0
getent passwd {self.name} >/dev/null || result=$?
test "$result" = 2
{self.project_dir_checks()}old_uid=$({self.priv}stat -c %u {self.private})
old_gid=$({self.priv}stat -c %g {self.private})
old_mode=$({self.priv}stat -c %a {self.private})
case "$old_uid" in ''|*[!0-9]*) exit 1;; esac
case "$old_gid" in ''|*[!0-9]*) exit 1;; esac
test "$old_mode" = 700
test "$old_uid" -ge 61184 -a "$old_uid" -le 65519 -a "$old_uid" -eq "$old_gid"
r_pw=0
getent passwd "$old_uid" >/dev/null || r_pw=$?
test "$r_pw" = 2
r_gr=0
getent group "$old_gid" >/dev/null || r_gr=$?
test "$r_gr" = 2
marker={self.private}/.hermes-android-verification-v1
{self.priv}test -f "$marker"
{self.priv}test ! -L "$marker"
marker_meta=$({self.priv}stat -c %u:%g:%h "$marker")
test "$marker_meta" = "$old_uid:$old_gid:1"
printf '%s\\n' '{self.marker_line}' | {self.priv}cmp -s - "$marker"
bad_owner=$({self.priv}find {self.private} -xdev \\( ! -uid "$old_uid" -o ! -gid "$old_gid" \\) -print -quit)
test -z "$bad_owner"
listeners=$(ss -ltnH '( sport = :{port} or sport = :{int(port) + 1} or sport = :{adb} )')
test -z "$listeners"
</dev/null {self.unit("anchor", 10)} /usr/bin/sleep infinity
uid=$(id -u {self.name})
gid=$(id -g {self.name})
case "$uid" in ''|*[!0-9]*) exit 1;; esac
case "$gid" in ''|*[!0-9]*) exit 1;; esac
test "$uid" -ge 61184 -a "$uid" -le 65519 -a "$uid" -eq "$gid"
{self.priv}chown -hR --from="$old_uid:$old_gid" -- "$uid:$gid" {self.private}
""")
        return self.worker("status")

    def start(self, cpu, gpu="swiftshader", cores=2, memory_mb=1536):
        validate_start_options(self.profile, cpu, cores, memory_mb)
        check(gpu in ("swiftshader", "swangle"), "unsupported software renderer")
        before = self.capacity()
        self.worker("status")
        code = source("device.py") + "\nmain()\n"
        if self.profile == "dedicated":
            emulator_payload = {"gpu": gpu, "profile": self.profile, "cores": cores, "memory_mb": memory_mb}
            wait_payload = {"profile": self.profile, "cores": cores, "memory_mb": memory_mb}
        else:
            emulator_payload = {"gpu": gpu}
            wait_payload = None
        args = shlex.join(self.device_args("emulator", emulator_payload))
        launch = self.ownership() + f"""
avd_state=$(systemctl show {self.avd} -p LoadState --value)
test "$avd_state" = not-found
</dev/null {self.unit("avd", cpu)} /usr/bin/python3 -I -B -c {quoted(code)} {args}
"""
        self.call(launch)
        return {"capacity": before, **self.worker("wait", wait_payload, timeout=360)}

    def stop(self):
        # Read just this unit. A missing unit is already stopped, never a reason to create one.
        link_check = f"test -L {self.base}\n" if self.storage == "cache" else ""
        raw = self.call(self.ownership() + f"""
{link_check}marker={self.private}/.hermes-android-verification-v1
{self.priv}test -f "$marker"
{self.priv}test ! -L "$marker"
marker_nlink=$({self.priv}stat -c %h "$marker")
test "$marker_nlink" = 1
printf '%s\\n' '{self.marker_line}' | {self.priv}cmp -s - "$marker"
avd_state=$(systemctl show {self.avd} -p LoadState --value)
if test "$avd_state" = not-found; then
  test ! -e /sys/fs/cgroup/system.slice/{self.avd}
  echo absent
else
  echo "AnchorPID=$pid"
  systemctl show {self.avd} -p ActiveState,Id,Transient,DynamicUser,User,ControlGroup,BindsTo,NetworkNamespacePath,KillMode,Restart,InvocationID,MainPID
fi
""")
        if raw == "absent":
            return {"lab": self.name, "stopped": True}
        rows = raw.splitlines()
        unit = dict(line.split("=", 1) for line in rows)
        anchor = unit.pop("AnchorPID", "")
        active_state = unit.pop("ActiveState", "")
        pid = unit.pop("MainPID", "")
        generation = unit.pop("InvocationID", "")
        check(len(rows) == len(unit) + 4, "refusing to stop an unverified emulator unit")
        if active_state in ("inactive", "failed"):
            self.call(self.ownership() + f"""
for i in {{1..30}}; do
  test -d /sys/fs/cgroup/system.slice/{self.avd} || break
  sleep 1
done
test ! -d /sys/fs/cgroup/system.slice/{self.avd}
""")
            return {"lab": self.name, "stopped": True}
        check(active_state in ("active", "activating", "deactivating")
              and re.fullmatch(r"[1-9][0-9]*", anchor)
              and re.fullmatch(r"[1-9][0-9]*", pid) and int(pid) > 1 and pid != anchor
              and re.fullmatch(r"[a-f0-9]{32}", generation) and int(generation, 16)
              and unit == {
                  "Id": self.avd, "Transient": "yes", "DynamicUser": "yes", "User": self.name,
                  "ControlGroup": "/system.slice/" + self.avd, "BindsTo": self.anchor,
                  "NetworkNamespacePath": f"/proc/{anchor}/ns/net", "KillMode": "control-group",
                  "Restart": "no",
              }, "refusing to stop an unverified emulator unit")
        self.worker("stop", {"pid": int(pid), "generation": generation})
        self.call(self.ownership() + f"""
for i in {{1..30}}; do
  test -d /sys/fs/cgroup/system.slice/{self.avd} || break
  sleep 1
done
test ! -d /sys/fs/cgroup/system.slice/{self.avd}
""")
        return self.worker("status")

    def clean(self):
        self.call(self.ownership() + """
lab_pids=$(ps -U "$n" -o pid= | awk '{print $1}')
test "$lab_pids" = "$pid"
""")
        check(self.worker("clean")["empty"], "directory still in use")
        if self.storage == "cache":
            self.call(self.ownership() + f"""
test ! -d /sys/fs/cgroup/system.slice/{self.avd}
test -L {self.base}
leftover=$({self.priv}find {self.private} -mindepth 1 -maxdepth 1 -print -quit)
test -z "$leftover"
{self.priv}systemctl stop {self.anchor}
test ! -e "/proc/$pid"
base_real=$({self.priv}realpath -e {self.base})
test "$base_real" = "{self.private}"
{self.priv}unlink -- {self.base}
{self.priv}rmdir -- {self.private}
test ! -e {self.base}
{self.priv}test ! -e {self.private}
""")
        else:
            self.call(self.ownership() + f"""
test ! -d /sys/fs/cgroup/system.slice/{self.avd}
leftover=$({self.priv}find {self.private} -mindepth 1 -maxdepth 1 -print -quit)
test -z "$leftover"
{self.priv}systemctl stop {self.anchor}
test ! -e "/proc/$pid"
{self.project_parent_checks()}{self.project_dir_checks()}leftover=$({self.priv}find {self.private} -mindepth 1 -maxdepth 1 -print -quit)
test -z "$leftover"
{self.priv}rmdir -- {self.private}
test ! -e {self.private}
""")
        return {"removed": self.name}

    def receiver(self, index, expected, signer, action):
        # Only an installed, same-signer, hash-matching debug build may be used as a base.
        code = source("apk_stream.py") + f"""
import json,sys
root=Path.cwd()
if os.getuid()==0 or root!=Path({self.private!r}) or root!=Path.home().resolve():
    raise ValueError('wrong worker')
if (root/'.hermes-android-verification-v1').read_text() != {self.marker_text!r}:
    raise ValueError('lab marker changed')
receipt=root/'installed.json'
report=json.loads(receipt.read_text()) if receipt.is_file() else {{}}
old=report['apks'][{index}] if report.get('signer')=={signer!r} else None
path=root/'inbox'/NAMES[{index}]
"""
        if action == "index":
            code += "print(json.dumps(known_blocks(path,old)))"
        else:
            prior = "old" if action == "delta" else "None"
            code += f"print(receive(path,sys.stdin.buffer,{expected!r},{prior}))"
        return self.ownership() + self.unit() + " /usr/bin/python3 -I -B -c " + quoted(code)

    def stage(self, index, path, expected, signer):
        known = json.loads(self.call(self.receiver(index, expected, signer, "index")))
        for mode in (["delta", "full"] if known else ["full"]):
            remote = self.receiver(index, expected, signer, mode)
            with subprocess.Popen([*self.ssh, "bash -ec " + quoted("set -euo pipefail\n" + remote)],
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as connection:
                try:
                    sent, reused = apk_stream.send(path, connection.stdin, known if mode == "delta" else {})
                    connection.stdin.close()
                    check(connection.wait(timeout=150) == 0, "transfer failed")
                    check(int(connection.stdout.read()) == path.stat().st_size, "incorrect length")
                    return dict(mode=mode, bytes_sent=sent, bytes_reused=reused)
                except (ValueError, BrokenPipeError, subprocess.TimeoutExpired):
                    if connection.poll() is None:
                        connection.kill()
                    if mode == "full":
                        raise

    def install(self, args):
        check(re.fullmatch(r"[a-f0-9]{64}", args.source), "pass the verified source fingerprint")
        self.worker("status")
        paths = [args.application, args.instrumentation]
        checked = [local_apk(path, index, args.tools) for index, path in enumerate(paths)]
        check(checked[0][1] == checked[1][1], "different debug signers")
        hashes = [pair[0] for pair in checked]
        check(hashes == args.sha256, "reviewed APK hashes do not match")
        report = dict(source=args.source, apks=hashes, signer=checked[0][1])
        report["transfers"] = [self.stage(index, path, digest, signer)
                               for index, (path, (digest, signer)) in enumerate(zip(paths, checked))]
        return self.worker("install", report, timeout=600)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", required=True, help="SSH host with a verified host key")
    parser.add_argument("--identity", type=Path, help="local identity, omit when using an SSH alias")
    parser.add_argument("--session", required=True, help="unique eight-digit hexadecimal session id")
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--adb", type=int, required=True)
    parser.add_argument("--storage", choices=("cache", "project"), default="cache",
                        help="session storage backend")
    parser.add_argument("--profile", choices=("shared", "dedicated"), default="shared",
                        help="host resource profile")
    parser.add_argument("--sudo", action="store_true", default=False,
                        help="use non-interactive sudo only for scoped privileged commands")
    commands = parser.add_subparsers(dest="action", required=True)
    for action in ("init", "resume", "status", "stop", "clean"):
        commands.add_parser(action)
    startup = commands.add_parser("start")
    startup.add_argument("--cpu", type=parse_cpu, required=True,
                         help="CPU quota percentage or 'unlimited' with --profile dedicated")
    startup.add_argument("--gpu", choices=("swiftshader", "swangle"), default="swiftshader")
    startup.add_argument("--cores", type=int, default=2,
                         help="virtual CPU cores for the emulator (2-8)")
    startup.add_argument("--memory-mb", type=int, default=1536,
                         help="emulator RAM in MiB (1536-4096)")
    install = commands.add_parser("install")
    install.add_argument("--tools", type=Path, required=True, help="local Android build-tools directory")
    install.add_argument("--source", required=True, help="lowercase SHA-256 of frozen production source")
    install.add_argument("--sha256", required=True, nargs=2, help="reviewed debug APK SHA-256 pair")
    install.add_argument("application", type=Path)
    install.add_argument("instrumentation", type=Path)
    test = commands.add_parser("test")
    test.add_argument("--width", type=int, default=390)
    test.add_argument("--font-scale", type=float, default=1)
    test.add_argument("--night", choices=["yes", "no"], default="no")
    test.add_argument("--timeout", type=int, default=600)
    test.add_argument("classes", nargs="+")
    cold_start = commands.add_parser("cold-start")
    cold_start.add_argument("--runs", type=int, default=3)
    cold_start.add_argument("--width", type=int, default=390)
    cold_start.add_argument("--font-scale", type=float, default=1)
    cold_start.add_argument("--night", choices=["yes", "no"], default="no")
    cold_start.add_argument("--timeout", type=int, default=120)
    cold_start.add_argument("--loopback-gateway", action="store_true", default=False,
                            help="serve ephemeral loopback HTTPS cold-start endpoints over adb reverse")
    args = parser.parse_args()
    lab = Lab(args)
    if args.action == "test":
        check(10 <= args.timeout <= 940, "split longer test groups")
        payload = {key: getattr(args, key) for key in ("width", "font_scale", "night", "timeout", "classes")}
        report = lab.worker("test", payload, timeout=args.timeout + 230)
    elif args.action == "cold-start":
        check(1 <= args.runs <= 10, "runs must be between 1 and 10")
        check(10 <= args.timeout <= 600, "timeout must be between 10 and 600 seconds")
        check(280 <= args.width <= 1200 and 0.85 <= args.font_scale <= 2,
              "unsupported display settings")
        payload = {key: getattr(args, key) for key in ("runs", "width", "font_scale", "night", "timeout")}
        if args.loopback_gateway:
            payload["loopback_gateway"] = True
        # Per-run budget covers cold start + clear/seed reset while staying under worker RuntimeMaxSec=1200.
        report = lab.worker("cold-start", payload, timeout=min(1180, args.runs * (args.timeout + 30) + 240))
    elif args.action == "start":
        validate_start_options(args.profile, args.cpu, args.cores, args.memory_mb)
        report = lab.start(args.cpu, args.gpu, args.cores, args.memory_mb)
    elif args.action == "install":
        report = lab.install(args)
    elif args.action == "status":
        report = lab.worker("status")
    else:
        report = getattr(lab, args.action)()
    print(json.dumps(report, ensure_ascii=False))
    if args.action == "test":
        return 0 if (report["complete"] and not report["exit_code"] and not report.get("timed_out")
                     and report["counts"].get("pass") == report["expected"]) else 1
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError, ValueError, subprocess.SubprocessError, zipfile.BadZipFile) as exc:
        # Never print the command line, SSH identity or private host information in receipts.
        print("Remote validation stopped:", type(exc).__name__,
              str(exc) if isinstance(exc, (RuntimeError, ValueError)) else "", file=sys.stderr)
        sys.exit(2)
