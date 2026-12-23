"""Device/handler, browser, consent-gated SDK, background job and loopback bindings."""

from __future__ import annotations

from pathlib import Path

from service_catalog import link
from service_http import values
from service_index import PHONE, OS, RUNTIME, HERMES, RELAY


# A SAF, MediaStore or external recipient may be backed by cloud storage.
# This is not evidence that Android or this app always performs network I/O.
READ_DOCUMENT = {
    "OpenDocument", "OpenMultipleDocuments", "GetContent", "OpenDocumentTree", "PickVisualMedia",
    "PickMultipleVisualMedia", "openInputStream", "openAssetFileDescriptor", "openTypedAssetFileDescriptor",
    "openFileDescriptor", "loadThumbnail", "getStreamTypes",
}
WRITE_DOCUMENT = {"CreateDocument", "openOutputStream"}
LOCAL_PROVIDERS = {
    "MobileCalendarExecutor": "CalendarContract", "LocalMobileActionDevice": "CalendarContract",
    "MobileContactsExecutor": "ContactsContract", "DownloadDestination": "MediaStore.Downloads",
    "ComposerPhotos": "MediaStore.Images",
}
EXTERNAL = {
    "BotCapabilitiesScreen": ("oauth.mcp", "{MCP OAuth authorization URL}"),
    "HostedConnectorsClient": ("oauth.hosted", "{hosted connector authorization URL}"),
    "PluginCenterScreen": ("oauth.connector", "{connector authorization URL}"),
    "ParityWorkspaceRoutes": ("link.external", "{validated external URL}"),
    "ParityRootOverlays": ("link.media", "{media descriptor URL}"),
    "TelegramQuickSetupSheet": ("link.telegram", "{HTTPS or tg onboarding link}"),
    "LoginTabs": ("oauth.hermes", "{validated login URL}"),
    "AppUpdateSheet": ("link.release", "{release page or GitHub releases/latest}"),
    "LibraryArtifactsScreen": ("link.artifact", "{artifact URL}"),
}
SHARE = {"LibraryShare", "RoutinesInboxScreen", "StarMapScreen", "TranscriptExportActions"}
HANDLERS = {"AttachmentTray", "ManagedSaveCard", "PhoneAssistTargets", "ReplyCalendarAction"}
FRAMEWORK = {
    "LanguageSettingsSheet", "LiveVoiceClient", "MobileActionControls", "MobileGrantPermissionRequests",
    "ProfileSettingsLocation", "ResultReminderSettings", "SystemPermissionRouter", "SessionBubbleHost",
    "PhoneAssist", "ProcessTextActivity", "LoginTabReturn",
}
LOCAL_SERVER = {
    "NativeLoginCallback": "OAuth /cb", "ModelRelay": "model and feed relay", "PreviewOrigin": "message preview",
    "WebPreviewTabs": "local project mount",
}

# WorkManager's network constraint is a scheduling guard, not proof of reachability.
BACKGROUND = {
    ("RelayWorkManagerSync", "drain"): ("relay.jobs", "RelayJobs.drain", "relay", RELAY),
    ("RelayWorkManagerSync", "check"): ("github.release.check", "AppUpdates.check", "market", "github"),
    ("RelayWorkManagerSync", "backgroundDownload"): ("github.release.asset", "AppUpdates.backgroundDownload", "artifact", "github"),
    ("RelayJobs", "drain"): ("relay.jobs", "RelayJobs.drain", "relay", RELAY),
    ("RelayJobs", "sync"): ("relay.jobs", "PushRelayCoordinator.sync", "relay", RELAY),
    ("AndroidUpdates", "check"): ("github.release.check", "AppUpdates.check", "market", "github"),
    ("AndroidUpdates", "backgroundDownload"): ("github.release.asset", "AppUpdates.backgroundDownload", "artifact", "github"),
    ("MobileConnectorWakeReceiver", "executeWakePass"): ("hermes.connector.wake", "executeWakePass", "private", HERMES),
    ("MobileConnectorBackgroundService", "claimPending"): ("hermes.connector.poll", "claimPending", "private", HERMES),
    ("MobileConnectorBackgroundService", "executeAndSubmit"): ("hermes.connector.poll", "executeAndSubmit", "mutation", HERMES),
    ("MobileConnectorBackgroundService", "syncRegistration"): ("hermes.connector.poll", "syncRegistration", "mutation", HERMES),
    ("RetryAfterScheduler", "onBackgroundRetryWake"): ("hermes.retry", "authorized one-off", "private", HERMES),
    ("ParityRootOverlays", "executeRetry"): ("hermes.retry", "executeRetry", "mutation", HERMES),
    ("NotificationQuickReplyReceiver", "callProfile"): ("hermes.reply", "prompt.submit", "mutation", HERMES),
}


def local(service, c, sid, target, kind="platform", effect="local", **opts):
    params = dict(kind=kind, effect=effect, requirement="none", transport="android", policy="local")
    params.update(opts)
    service.call(c, sid, c.name, target, **params)


def sdk(service, c, sid, target, policy="private", **opts):
    params = dict(kind="sdk", executor=OS, effect="dispatch", requirement="conditional",
                  transport="platform", policy=policy, evidence="implementation-dependent")
    params.update(opts)
    service.call(c, sid, c.name, target, **params)


def handlers(service, c, file):
    name, owner = c.name, c.owner.name
    if name in {"openUri", "launchUrl", "startActivity", "startActivityForResult"}:
        if file == "AboutHermes":
            link(service, c, "link.external", "{LinkRow.url}", kind="transport")
        elif (file, owner, name) == ("TaskRecoveryHost", "ErrorRecoveryHost", "startActivity") and (
                values(c) == ["Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)"]):
            local(service, c, "android.intent", "Settings.ACTION_INTERNAL_STORAGE_SETTINGS",
                  executor=OS, effect="navigate", via="ErrorRecoveryCard.onOpenStorage")
        elif file == "AppUpdateSheet" and name == "startActivity":
            local(service, c, "android.package", "AndroidUpdates.installation", effect="open-installer", policy="private")
        elif file in SHARE or (file == "ParityWorkspaceRoutes" and owner == "shareRedactedLogText"):
            sdk(service, c, "android.share", "{user-selected ACTION_SEND recipient}", effect="share")
        elif file in HANDLERS:
            sdk(service, c, "android.handler", "{user-selected content, app or editor handler}", effect="open")
        elif file in EXTERNAL:
            sid, target = EXTERNAL[file]
            link(service, c, sid, target, "oauth" if sid.startswith("oauth.") else "link")
        elif file in FRAMEWORK:
            local(service, c, "android.intent", owner, effect="navigate")
        else:
            service.unresolved(c.src.path, c.line, c.display, "new platform navigation")
    elif name in {"launchHostedConnectorAuthTab", "launchOAuthUrl", "openExternalUrlWithCustomTabs", "openExternalDeepLink"}:
        if c.kind == "R":
            return
        link(service, c, "link.external", "{" + owner + " URL}", "oauth" if "Auth" in name else "link",
             kind="binding", via=name)
    elif name in {"Url", "Clickable"} and "LinkAnnotation" in c.receiver:
        link(service, c, "link.message", "{validated message URL}", executor=PHONE, transport="geckoview",
             kind="binding", via=name)
    elif name == "BrowserDialog":
        if file == "AboutHermes":
            local(service, c, "browser.license", "about:license", effect="display", transport="geckoview")
        else:
            link(service, c, "browser.navigation", "{document link}", executor=PHONE, transport="geckoview")
    elif name in READ_DOCUMENT | WRITE_DOCUMENT:
        writable = name in WRITE_DOCUMENT or (name == "openFileDescriptor" and any("w" in a for a in values(c)[1:2]))
        if file in LOCAL_PROVIDERS:
            local(service, c, "android.data", LOCAL_PROVIDERS[file], effect="write" if writable else "read")
        else:
            sdk(service, c, "android.documents", "{selected content provider}", effect="write" if writable else "read",
                condition="provider may need network for unpinned content")
    elif name in {"insert", "delete", "update", "query", "getType"} and "resolver" in c.receiver.lower():
        if file in LOCAL_PROVIDERS:
            local(service, c, "android.data", LOCAL_PROVIDERS[file], effect=name)
        elif file != "GuideVisualImage" or name != "update":
            sdk(service, c, "android.documents", "{selected content provider}", effect=name)
    elif file == "AndroidUpdates" and name == "setDataAndType":
        local(service, c, "android.package", "ACTION_VIEW APK content URI", effect="prepare-installer")
    elif file in {"MobileHealthConnectExecutor", "SystemPermissionRouter"} and name in {
        "getOrCreate", "getGrantedPermissions", "getSdkStatus", "readRecords", "insertRecords", "deleteRecords",
    }:
        local(service, c, "android.health", "Health Connect", effect=name, policy="private")


def browser(service, c, file):
    name, owner = c.name, c.owner.name
    if file == "EmbeddedBrowser" and name == "create" and "GeckoRuntime" in c.receiver:
        sdk(service, c, "gecko.runtime", "GeckoRuntime.create", "unknown", executor=PHONE,
            transport="sdk", evidence="runtime-settings-do-not-prove-network-silence", requirement="unknown")
    if file == "EmbeddedBrowser" and name in {"loadUri", "load", "reload", "goBack", "goForward"}:
        if name == "load" or (name == "loadUri" and values(c)[0] == "url"):
            local(service, c, "browser.preview", "http://127.0.0.1:{port}/{local-mount}", transport="geckoview",
                  policy="loopback", effect="preview")
        else:
            if name == "loadUri":
                local(service, c, "browser.license", "about:license", effect="display", transport="geckoview")
            sdk(service, c, "browser.navigation", "{validated URL, redirects and document subresources}", "link",
                transport="geckoview", executor=PHONE, effect="navigate", condition="external page")
    elif file == "WebCommentBridge" and name == "ensureBuiltIn":
        local(service, c, "browser.comment", "assets/web-comment-ext", transport="geckoview", effect="load-extension")
    elif file == "PhoneShell" and name == "loadDataWithBaseURL":
        local(service, c, "browser.shell", "assets/phone-shell/worker.js", transport="webview",
              effect="run-private-worker", evidence="network-blocked-in-WebSettings")
    elif name in {"loadUrl", "loadUri", "loadDataWithBaseURL", "openConnection", "openStream"}:
        if not (file == "BotScreenView" and name == "openStream"):
            service.unresolved(c.src.path, c.line, name, "new raw transport or web navigation")


def network(service, c, file):
    name, owner = c.name, c.owner.name
    if name == "getByName":
        if values(c) == ['"127.0.0.1"'] and file == "ModelRelay":
            local(service, c, "loopback.ModelRelay", "127.0.0.1", transport="tcp", effect="bind", policy="loopback")
        else:
            service.unresolved(c.src.path, c.line, name, "new address resolution")
    elif name == "ServerSocket":
        if file in LOCAL_SERVER:
            local(service, c, "loopback." + file, LOCAL_SERVER[file], transport="tcp", effect="listen", policy="loopback")
        else:
            service.unresolved(c.src.path, c.line, name, "new listener")
    elif file == "ModelRelay" and name == "read" and c.receiver == "PublicLinks":
        service.call(c, "feed.public", "read", "/phone/feed → PublicLinks.read", policy="media",
                     kind="binding", via="ModelRelay.serve")
    elif name in {"getNetworkCapabilities", "registerDefaultNetworkCallback", "registerNetworkCallback",
                  "unregisterNetworkCallback", "hasTransport", "hasCapability", "setRequiredNetworkType"}:
        local(service, c, "android.connectivity", c.display if len(c.display) < 60 else name, kind="signal",
              effect="observe", policy="signal", evidence="device-only")
    elif name == "lookup" and file in {"PublicLinks", "ToolHosts", "RichMediaEmbeds"}:
        if file == "PublicLinks" and "hermes-android.invalid" in c.code:
            target = "hermes-android.invalid"
            condition = "only for synthetic DNS answers"
        elif file == "ToolHosts":
            target, condition = "{saved HTTPS tool and selected account hosts}", "build guest private hosts file"
        else:
            target, condition = "{requested public hostname}", "public lookup"
        service.call(c, "phone.dns", "resolve", target, transport="dns", policy="runtime",
                     kind="transport", condition=condition)
    elif name in {"Socket", "DatagramSocket", "newDatagramSocket", "getAllByName", "openSocket"}:
        service.unresolved(c.src.path, c.line, name, "new raw network transport")


def platform(service, c, file):
    name, owner = c.name, c.owner.name
    if file == "RelayFirebaseClient":
        if name == "initializeApp":
            sdk(service, c, "google.firebase", "FirebaseApp.initializeApp", "relay", condition="authorized enrollment")
        elif name in {"register", "unregister"} and "FirebaseMessaging" in c.receiver:
            sdk(service, c, "google.fcm", "FirebaseMessaging." + name, "private", requirement="required",
                condition="authorized enrollment or cleanup", effect=name, evidence="firebase-messaging")
        elif name in {"getInstance", "delete"} and "FirebaseInstallations" in c.receiver:
            action = "delete" if name == "delete" else "id" if "getInstance().id" in c.src.span(c.start, c.end + 3) else ""
            if action:
                sdk(service, c, "google.installations", "FirebaseInstallations." + action, "private",
                    effect=action, evidence="firebase-installations")
    elif file == "GuideVisualOcr" and name in {"getClient", "process"}:
        local(service, c, "mlkit.ocr", "bundled Chinese text recognition", effect="ocr", kind="sdk",
              evidence="com.google.mlkit:text-recognition-chinese")
    elif file == "PhoneContextGeocoder" and name == "getFromLocation":
        sdk(service, c, "android.geocoder", "Geocoder.getFromLocation", condition="city cache miss")
    elif file == "PhoneContextLocation":
        if name == "getCurrentLocation":
            for provider in ("FUSED_PROVIDER", "GPS_PROVIDER", "NETWORK_PROVIDER"):
                sdk(service, c, "android.location", "LocationManager." + provider,
                    requirement="none" if provider == "GPS_PROVIDER" else "conditional",
                    condition="enabled and permitted")
        elif name == "getLastKnownLocation":
            local(service, c, "android.location", "cached fix", policy="private", effect="location-read")
    elif file == "GuideSetup" and name in {"startListening", "createSpeechRecognizer"}:
        sdk(service, c, "android.asr", "SpeechRecognizer default engine", effect="voice",
            condition="engine may be remote")
    elif file in {"ListeningService", "VoiceChoiceDialog", "SystemSpeech"} and name in {
        "TextToSpeech", "setLanguage", "synthesizeToFile", "speak",
    }:
        if name == "speak" and c.receiver != "speech":
            return
        if name in {"synthesizeToFile", "speak"}:
            local(service, c, "android.tts", "installed local voice", effect="voice", condition="local voice")
            sdk(service, c, "android.tts", "network voice", effect="voice", condition="isNetworkConnectionRequired")
        else:
            sdk(service, c, "android.tts", "TextToSpeech engine", effect="initialize", policy="unknown")
    elif file == "ListeningService" and name == "setDataSource":
        local(service, c, "android.audio", "app audio file", effect="play")
    elif file == "RichMediaEmbeds" and name in {"setDataSource", "setVideoURI"}:
        local(service, c, "media.local", "{local audio or video URI}", effect="play", condition="!item.isRemote")
        sdk(service, c, "media.playback", "{validated public HTTPS media}", "media", effect="play",
            condition="item.isRemote", requirement="required")
    elif name in {"setDataSource", "setVideoURI", "createSpeechRecognizer", "getFromLocation", "getCurrentLocation"}:
        service.unresolved(c.src.path, c.line, name, "new implicit network dependency")


def background(service, c, file):
    name, owner = c.name, c.owner.name
    if (file, name) in BACKGROUND:
        sid, operation, policy, target = BACKGROUND[file, name]
        if file == "AndroidUpdates" and owner != "onStartJob":
            return
        service.call(c, sid, operation, target, kind="background", transport="dispatch", downstream=target,
                     policy=policy, requirement="conditional", effect="background", evidence="scheduled-or-event")
    if name in {"enqueueUniqueWork", "enqueueUniquePeriodicWork", "PeriodicWorkRequestBuilder", "OneTimeWorkRequestBuilder"}:
        local(service, c, "android.work", owner, kind="schedule", effect="schedule", policy="signal")
    if name == "armRetryOnce" and "Retry" in c.name:
        local(service, c, "android.retry", owner, kind="schedule", effect="schedule", policy="private",
              evidence="one-off user authorization")


def scan_android(service, graph):
    file = Path(graph.src.path).stem
    for c in graph.calls:
        if file == "ProjectLinks" and c.name == "startActivity":
            link(service, c, "link.external", "{selected public page}", kind="transport",
                 via="ProjectLinkHandlers.open", condition="explicit tap only")
            continue
        if file == "ProjectLinks" and c.name in {"queryIntentActivities", "resolveActivity"}:
            local(service, c, "android.packages", "com.android.vending" if "storeListing" in c.code else
                  "general HTTPS browsers", effect="query", evidence="package-visibility-only")
        if c.kind == "R" and c.name == "openFileDescriptor" and file == "PhoneFolder":
            sdk(service, c, "android.documents", "{selected content provider}", effect="write",
                condition="staged replacement opened via PhoneStagingFile")
        if c.kind != "C" or not c.owner:
            continue
        handlers(service, c, file)
        browser(service, c, file)
        network(service, c, file)
        platform(service, c, file)
        background(service, c, file)
