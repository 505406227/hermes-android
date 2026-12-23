"""Optional inspection of the exact Android libraries named by an AGP merge report.

Only public dependency coordinates, class names and selected constant-pool references
are retained. Reading a class reference does not establish that it was invoked.
"""

from __future__ import annotations

from collections import Counter
from hashlib import sha256
import io
import os
from pathlib import Path
import re
from struct import unpack_from
import zipfile

from service_index import PHONE, OS


COORDINATE = re.compile(r"\[([a-zA-Z0-9_.-]+:[a-zA-Z0-9_.-]+:[a-zA-Z0-9_.+-]+)]")
NETWORK = re.compile(r"^(?:java/net/(?:URL|(?:Http)?URLConnection|InetAddress|InetSocketAddress|Socket|DatagramSocket|"
                     r"MulticastSocket|ServerSocket)|javax/net/ssl/HttpsURLConnection|javax/net/(?:ssl/SSL)?SocketFactory|"
                     r"android/app/DownloadManager|"
                     r"android/webkit/WebView|androidx/core/provider/FontsContractCompat|okhttp3/(?:Call\$Factory|"
                     r"WebSocket\$Factory|OkHttpClient))$")
METHODS = set("""
openConnection openStream getContent getInputStream getOutputStream connect bind send receive
joinGroup getByName getAllByName createSocket enqueue loadUrl loadDataWithBaseURL fetchFonts newCall newWebSocket
""".split())
# Class constants are evidence of an SDK facility, never a list to probe.
SYMBOLS = {
    "EmojiCompatInitializer$BackgroundDefaultLoader": ("android.emoji", "DefaultEmojiCompatConfig",
                                                        "system emoji font provider"),
    "DefaultEmojiCompatConfig$DefaultEmojiCompatConfigFactory": (
        "android.emoji", "androidx.content.action.LOAD_EMOJI_FONT", "system emoji font provider"),
    "MlKitInitProvider": ("mlkit.init", "MlKitContext", "ML Kit SDK initialization"),
    "CctTransportBackend": ("android.datatransport", "CCTDestination", "SDK-controlled CCT destination"),
    "FirebaseMessagingService": ("google.fcm", "DisplayNotification", "SDK notification support"),
    "DisplayNotification": ("google.fcm", "ImageDownload", "optional notification image"),
    "GmsRpc": ("google.fcm", "cloudmessaging/Rpc", "Play services cloud messaging"),
    "GmsRegistrationClient": ("google.fcm", "FirebaseInstallationsApi", "Firebase Installations"),
    "FirebaseInstallationServiceClient": ("google.installations", "firebaseinstallations.googleapis.com",
                                           "firebaseinstallations.googleapis.com"),
    "TopicSubscriptionClient": ("google.fcm.topics", "fcmregistrations.googleapis.com",
                                "fcmregistrations.googleapis.com"),
    "RemoteModelDownloadManager": ("mlkit.model", "android/app/DownloadManager", "optional ML Kit model"),
}


def references(body):
    """Read method references, not bytecode or literal values from the application."""
    if body[:4] != b"\xca\xfe\xba\xbe":
        raise ValueError("Unexpected class file")
    size = unpack_from(">H", body, 8)[0]
    pool = [None] * size
    methods = []
    i, pos = 1, 10
    while i < size:
        tag = body[pos]
        pos += 1
        if tag == 1:
            count = unpack_from(">H", body, pos)[0]
            pos += 2
            pool[i] = body[pos:pos+count].decode("utf-8", errors="replace")
            pos += count
        elif tag in {3, 4}:
            pos += 4
        elif tag in {5, 6}:
            pos += 8
            i += 1
        elif tag in {7, 8, 16, 19, 20}:
            pool[i] = unpack_from(">H", body, pos)[0]
            pos += 2
        elif tag in {9, 10, 11, 12, 17, 18}:
            pool[i] = unpack_from(">HH", body, pos)
            if tag in {10, 11}:
                methods.append((i, *pool[i]))
            pos += 4
        elif tag == 15:
            pos += 3
        else:
            raise ValueError(f"Unknown class constant tag {tag}")
        i += 1
    for index, owner, member in methods:
        clazz = pool[pool[owner]]
        method = pool[pool[member][0]]
        if (method in METHODS or method == "<init>" and clazz.endswith("Socket")) and NETWORK.fullmatch(clazz):
            yield index, clazz, method


def sdk(service, report: Path, variant):
    # AGP reports contain private machine paths. Normalize to coordinates before indexing.
    coords = sorted(set(COORDINATE.findall(report.read_text(encoding="utf-8-sig"))))
    if not coords:
        raise ValueError("AGP report has no library coordinates")
    scope = "merged-" + variant + "-evidence"
    file = "generated/merged-" + variant + "/coordinates"
    service.source(file, "\n".join(coords), scope)
    cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
    counts = Counter()
    for line, coord in enumerate(coords, 1):
        group, module, version = coord.split(":")
        if any(part in {"..", "."} for part in (group, module, version)):
            raise ValueError("Invalid dependency coordinate")
        candidates = sorted((cache / group / module / version).glob("*/*.aar"))
        if len(candidates) != 1:
            service.unresolved(file, line, coord, "AAR absent or ambiguous in the Gradle cache")
            continue
        path = candidates[0]
        if not path.resolve().is_relative_to(cache.resolve()):
            raise ValueError("Dependency outside Gradle cache")
        counts["libraries"] += 1
        with zipfile.ZipFile(path) as artifact:
            native = sum(p.endswith(".so") for p in artifact.namelist())
            jars = sorted(p for p in artifact.namelist() if p == "classes.jar" or
                          p.startswith("libs/") and p.endswith(".jar"))
            counts["native_objects"] += native
            service.add(file, line, coord, "manifest-merge", "android.library", "dependency", coord,
                        scope=scope, kind="dependency", transport="none", policy="local",
                        effect="dependency", requirement="none", evidence="agp-merge-input",
                        native_objects=native, jars=len(jars))
            for member in jars:
                data = artifact.read(member)
                key = f"sdk/{variant}/{group}/{module}/{version}/{member}"
                service.files[key] = dict(file=key, scope=scope, bytes=len(data),
                                          sha256=sha256(data).hexdigest(), classes=0)
                with zipfile.ZipFile(io.BytesIO(data)) as archive:
                    for name in sorted(archive.namelist()):
                        if not name.endswith(".class"):
                            continue
                        counts["classes"] += 1
                        service.files[key]["classes"] += 1
                        body = archive.read(name)
                        owner = name.removesuffix(".class")
                        target = SYMBOLS.get(owner.split("/")[-1])
                        if group == "com.google.mlkit" and b"CCTDestination" in body and b"TransportRuntime" in body:
                            target = ("mlkit.transport", "TransportRuntime", "SDK-controlled CCT destination")
                        if target and target[1].encode() in body:
                            sid, token, endpoint = target
                            service.add(key, 1, owner, token, sid, "reference", endpoint,
                                        kind="declaration", transport="sdk", executor=OS,
                                        policy="unknown", effect="dependency", scope=scope,
                                        requirement="unknown", evidence="library-symbol-only", via=coord)
                        for index, recipient, method in references(body):
                            sdk_id = "android.emoji" if method == "fetchFonts" else (
                                "gecko.runtime" if module.startswith("geckoview") else "android.transitive")
                            service.add(key, 1, owner, method, sdk_id, "reference", recipient,
                                        kind="declaration", transport="sdk", executor=PHONE,
                                        policy="unknown", effect="dependency", scope=scope,
                                        requirement="unknown", evidence="method-reference-only",
                                        via=coord, column=index, condition="column is constant-pool index")
                            counts["method_references"] += 1
    return dict(counts)
