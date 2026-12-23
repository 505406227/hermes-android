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
APP_ID = "app.hermes.android.debug"
LIMITS = {150: 6, 200: 12, 250: 12, 300: 16, 400: 20, 500: 24}


def check(ok, problem):
    if not ok:
        raise ValueError(problem)


def quoted(value):
    return shlex.quote(str(value))


def source(filename):
    return (HERE / filename).read_text(encoding="utf-8")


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
        self.name = "hav-" + args.session
        self.options = [self.name, str(args.port), str(args.adb)]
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
        self.base = "/var/cache/" + self.name
        self.private = "/var/cache/private/" + self.name

    def call(self, script, data=b"", timeout=120):
        # The SSH command is built exclusively from fixed entry points and checked arguments.
        cmd = [*self.ssh, "bash -ec " + quoted("set -euo pipefail\n" + script)]
        p = subprocess.run(cmd, input=data, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout)
        if p.returncode:
            raise RuntimeError(f"remote operation exited {p.returncode}")
        return p.stdout.decode("utf-8", "replace").strip()

    def ownership(self):
        return f"""
a={self.anchor}
n={self.name}
test "$(systemctl is-active "$a")" = active
test "$(systemctl show "$a" -p Transient --value)" = yes
test "$(systemctl show "$a" -p DynamicUser --value)" = yes
test "$(systemctl show "$a" -p User --value)" = "$n"
test "$(systemctl show "$a" -p PrivateNetwork --value)" = yes
pid=$(systemctl show "$a" -p MainPID --value)
test "$pid" -gt 1
test "$(stat -c %u /proc/$pid)" = "$(id -u "$n")"
test "$(readlink /proc/$pid/ns/net)" != "$(readlink /proc/1/ns/net)"
test "$(realpath -e {self.base})" = "{self.private}"
"""

    def unit(self, role="worker", cpu=60):
        name = self.name
        props = {
            "User": name, "DynamicUser": "yes", "CacheDirectory": name,
            "CacheDirectoryMode": "0700", "UMask": "0077", "SupplementaryGroups": "kvm",
            "WorkingDirectory": self.base, "PrivateTmp": "yes", "NoNewPrivileges": "yes",
            "ProtectHome": "yes", "ProtectSystem": "strict", "ProtectKernelModules": "yes",
            "ProtectKernelTunables": "yes", "ProtectKernelLogs": "yes",
            "ProtectControlGroups": "yes", "RestrictSUIDSGID": "yes", "ReadOnlyPaths": SDK,
            "Nice": 10, "CPUWeight": 10, "IOWeight": 10, "CPUQuota": f"{cpu}%",
            "IOSchedulingClass": "idle",
            "CPUQuotaPeriodSec": "10ms", "MemoryMax": "1200M", "MemorySwapMax": 0,
            "TasksMax": 192, "TimeoutStopSec": 25, "KillMode": "control-group", "RuntimeMaxSec": 1200,
        }
        options = ["systemd-run", "--collect", "--service-type=exec", "--quiet",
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
            cap = LIMITS[cpu]
            options.append("--unit=" + self.avd)
            props.update(MemoryHigh=f"{int(cap * .8)}G", MemoryMax=f"{cap}G",
                         RuntimeMaxSec="2h", TasksMax=512)
        options.extend(f"--property={key}={value}" for key, value in props.items())
        return " ".join(options)

    def worker(self, action, payload=None, timeout=120):
        arguments = shlex.join([*self.options, action, json.dumps(payload or {})])
        script = self.ownership() + self.unit() + " /usr/bin/python3 -I -B - " + arguments
        code = (source("device.py") + "\nmain()\n").encode("utf-8")
        output = self.call(script, code, timeout)
        return json.loads(output) if output else {}

    def capacity(self):
        # Operators check existing application services independently. No host network changes.
        status = self.call("""
for p in cpu memory io; do
  test -r "/proc/pressure/$p"
done
read -r idle wait swapin swapout <<<"$(vmstat -w 1 3 | tail -1 | awk '{print $15,$16,$7,$8}')"
mem=$(awk '/^MemAvailable:/{print $2}' /proc/meminfo)
free=$(df -Pk /var/cache | awk 'NR==2 {print $4}')
test "$mem" -gt 18874368 && test "$free" -gt 20971520
test "$idle" -ge 40 && test "$wait" -le 5 && test "$swapin" -lt 256 && test "$swapout" -lt 2048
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
        check(idle >= 40 and wait <= 5 and si < 256 and so < 2048 and mem > 18874368
              and free > 20971520, "host busy, avoid adding work")
        try:
            psi = {name: device.parse_psi("\n".join(rows)) for name, rows in psi_raw.items()}
        except RuntimeError as exc:
            raise ValueError(f"invalid host PSI report: {exc}") from exc
        check(device.host_psi_admitted(psi), "host PSI busy, avoid adding work")
        return dict(idle=idle, io_wait=wait, swap_in=si, swap_out=so,
                    available_kib=mem, disk_available_kib=free, psi=psi)

    def init(self):
        self.capacity()
        self.call(f"""
test -c /dev/kvm
test -f {SDK}/system-images/android-34/google_apis/x86_64/system.img
test ! -e {self.base}
test ! -L {self.base}
test ! -e {self.private}
test ! -L {self.private}
test "$(systemctl show {self.anchor} -p LoadState --value)" = not-found
test "$(systemctl show {self.avd} -p LoadState --value)" = not-found
if getent passwd {self.name} >/dev/null; then exit 3; fi
{self.unit("anchor", 10)} /usr/bin/sleep infinity
""")
        self.worker("init")
        return self.worker("status")

    def resume(self):
        """Reattach an interrupted, id-mapped lab without initializing a replacement."""
        self.capacity()
        _, port, adb = self.options
        self.call(f"""
test -c /dev/kvm
test -f {SDK}/system-images/android-34/google_apis/x86_64/system.img
for unit in {self.anchor} {self.avd} {self.name}-gradle.service; do
  test "$(systemctl show "$unit" -p LoadState --value)" = not-found
done
result=0
getent passwd {self.name} >/dev/null || result=$?
test "$result" = 2
test -L {self.base}
test "$(realpath -e {self.base})" = "{self.private}"
test ! -L {self.private}
test -d {self.private}
test "$(stat -c %u:%g:%a {self.private})" = 65534:65534:700
marker={self.private}/.hermes-android-verification-v1
test -f "$marker"
test ! -L "$marker"
test "$(stat -c %u:%g:%h "$marker")" = 65534:65534:1
printf '%s\\n' 'v1 {self.name} {port} {adb}' | cmp -s - "$marker"
listeners=$(ss -ltnH '( sport = :{port} or sport = :{int(port) + 1} or sport = :{adb} )')
test -z "$listeners"
{self.unit("anchor", 10)} /usr/bin/sleep infinity
""")
        return self.worker("status")

    def start(self, cpu, gpu="swiftshader"):
        check(gpu in ("swiftshader", "swangle"), "unsupported software renderer")
        before = self.capacity()
        self.worker("status")
        code = source("device.py") + "\nmain()\n"
        args = shlex.join([*self.options, "emulator", json.dumps({"gpu": gpu})])
        launch = self.ownership() + f"""
test "$(systemctl show {self.avd} -p LoadState --value)" = not-found
{self.unit("avd", cpu)} /usr/bin/python3 -I -B -c {quoted(code)} {args}
"""
        self.call(launch)
        return {"capacity": before, **self.worker("wait", timeout=360)}

    def stop(self):
        # Read just this unit. A missing unit is already stopped, never a reason to create one.
        raw = self.call(self.ownership() + f"""
test -L {self.base}
marker={self.private}/.hermes-android-verification-v1
test -f "$marker"
test ! -L "$marker"
test "$(stat -c %h "$marker")" = 1
printf '%s\\n' 'v1 {" ".join(self.options)}' | cmp -s - "$marker"
if test "$(systemctl show {self.avd} -p LoadState --value)" = not-found; then
  test ! -e /sys/fs/cgroup/system.slice/{self.avd}
  echo absent
else
  echo "AnchorPID=$pid"
  systemctl show {self.avd} -p Id,Transient,DynamicUser,User,ControlGroup,BindsTo,NetworkNamespacePath,KillMode,Restart,InvocationID,MainPID
fi
""")
        if raw == "absent":
            return {"lab": self.name, "stopped": True}
        rows = raw.splitlines()
        unit = dict(line.split("=", 1) for line in rows)
        anchor = unit.pop("AnchorPID", "")
        pid = unit.pop("MainPID", "")
        generation = unit.pop("InvocationID", "")
        check(len(rows) == len(unit) + 3 and re.fullmatch(r"[1-9][0-9]*", anchor)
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
test "$(ps -U "$n" -o pid= | awk '{print $1}')" = "$pid"
""")
        check(self.worker("clean")["empty"], "directory still in use")
        self.call(self.ownership() + f"""
test ! -d /sys/fs/cgroup/system.slice/{self.avd}
test -L {self.base}
test -z "$(find {self.private} -mindepth 1 -maxdepth 1 -print -quit)"
systemctl stop {self.anchor}
test ! -e "/proc/$pid"
test "$(realpath -e {self.base})" = "{self.private}"
unlink -- {self.base}
rmdir -- {self.private}
test ! -e {self.base}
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
if (root/'.hermes-android-verification-v1').read_text() != {"v1 " + " ".join(self.options) + chr(10)!r}:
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
    commands = parser.add_subparsers(dest="action", required=True)
    for action in ("init", "resume", "status", "stop", "clean"):
        commands.add_parser(action)
    startup = commands.add_parser("start")
    startup.add_argument("--cpu", type=int, choices=sorted(LIMITS), required=True)
    startup.add_argument("--gpu", choices=("swiftshader", "swangle"), default="swiftshader")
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
    args = parser.parse_args()
    lab = Lab(args)
    if args.action == "test":
        check(10 <= args.timeout <= 940, "split longer test groups")
        payload = {key: getattr(args, key) for key in ("width", "font_scale", "night", "timeout", "classes")}
        report = lab.worker("test", payload, timeout=args.timeout + 230)
    elif args.action == "start":
        report = lab.start(args.cpu, args.gpu)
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
