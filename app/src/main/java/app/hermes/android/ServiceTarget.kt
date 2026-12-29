package app.hermes.android

import java.security.MessageDigest
import java.security.SecureRandom

/** The wire inventory uses these fixed IDs. User-supplied names never become service IDs. */
internal enum class ServiceId(
    val id: String,
) {
    ACCOUNT_MINIMAX_OAUTH("account.minimax-oauth"),
    ACCOUNT_NOUS("account.nous"),
    ACCOUNT_OPENAI_CODEX("account.openai-codex"),
    ACCOUNT_XAI_OAUTH("account.xai-oauth"),
    ANDROID_ASR("android.asr"),
    ANDROID_GEOCODER("android.geocoder"),
    ANDROID_TTS("android.tts"),
    BROWSER_NAVIGATION("browser.navigation"),
    BROWSER_PREVIEW("browser.preview"),
    FEED_PUBLIC("feed.public"),
    GITHUB_RELEASE_API("github.release.api"),
    GITHUB_RELEASE_ASSET("github.release.asset"),
    GITHUB_RELEASE_CHECK("github.release.check"),
    GITHUB_RELEASE_POINTER("github.release.pointer"),
    GOOGLE_FCM("google.fcm"),
    GOOGLE_FIREBASE("google.firebase"),
    GOOGLE_INSTALLATIONS("google.installations"),
    HERMES_CHANNEL("hermes.channel"),
    HERMES_CONNECTOR_POLL("hermes.connector.poll"),
    HERMES_CONNECTOR_WAKE("hermes.connector.wake"),
    HERMES_DOWNSTREAM("hermes.downstream"),
    HERMES_HTTP("hermes.http"),
    HERMES_MARKETPLACE("hermes.marketplace"),
    HERMES_REPLY("hermes.reply"),
    HERMES_REST_ACTIONS("hermes.rest.actions"),
    HERMES_REST_ANALYTICS("hermes.rest.analytics"),
    HERMES_REST_AUDIO("hermes.rest.audio"),
    HERMES_REST_AUTH("hermes.rest.auth"),
    HERMES_REST_CAPABILITIES("hermes.rest.capabilities"),
    HERMES_REST_CLOUD("hermes.rest.cloud"),
    HERMES_REST_CONFIG("hermes.rest.config"),
    HERMES_REST_CREDENTIALS("hermes.rest.credentials"),
    HERMES_REST_CRON("hermes.rest.cron"),
    HERMES_REST_CURATOR("hermes.rest.curator"),
    HERMES_REST_DASHBOARD("hermes.rest.dashboard"),
    HERMES_REST_DELEGATION("hermes.rest.delegation"),
    HERMES_REST_ENV("hermes.rest.env"),
    HERMES_REST_FILES("hermes.rest.files"),
    HERMES_REST_FS("hermes.rest.fs"),
    HERMES_REST_GATEWAY("hermes.rest.gateway"),
    HERMES_REST_GATEWAY_CONNECTIONS("hermes.rest.gateway-connections"),
    HERMES_REST_GIT("hermes.rest.git"),
    HERMES_REST_HEALTH("hermes.rest.health"),
    HERMES_REST_HOST("hermes.rest.host"),
    HERMES_REST_LEARNING("hermes.rest.learning"),
    HERMES_REST_LINEAR("hermes.rest.linear"),
    HERMES_REST_LOCAL_MODELS("hermes.rest.local-models"),
    HERMES_REST_LOGS("hermes.rest.logs"),
    HERMES_REST_MCP("hermes.rest.mcp"),
    HERMES_REST_MEDIA("hermes.rest.media"),
    HERMES_REST_MEMORY("hermes.rest.memory"),
    HERMES_REST_MESSAGING("hermes.rest.messaging"),
    HERMES_REST_MODEL("hermes.rest.model"),
    HERMES_REST_OPS("hermes.rest.ops"),
    HERMES_REST_PAIRING("hermes.rest.pairing"),
    HERMES_REST_PLUGINS("hermes.rest.plugins"),
    HERMES_REST_PORTAL("hermes.rest.portal"),
    HERMES_REST_PROFILES("hermes.rest.profiles"),
    HERMES_REST_PROVIDERS("hermes.rest.providers"),
    HERMES_REST_SESSIONS("hermes.rest.sessions"),
    HERMES_REST_SKILLS("hermes.rest.skills"),
    HERMES_REST_STATUS("hermes.rest.status"),
    HERMES_REST_SYSTEM("hermes.rest.system"),
    HERMES_REST_TOOLS("hermes.rest.tools"),
    HERMES_REST_WEBHOOKS("hermes.rest.webhooks"),
    HERMES_RPC("hermes.rpc"),
    HERMES_RPC_APPROVAL("hermes.rpc.approval"),
    HERMES_RPC_BILLING("hermes.rpc.billing"),
    HERMES_RPC_BOT_DELIVERY("hermes.rpc.bot_delivery"),
    HERMES_RPC_CLARIFY("hermes.rpc.clarify"),
    HERMES_RPC_CLIENT("hermes.rpc.client"),
    HERMES_RPC_COMMAND("hermes.rpc.command"),
    HERMES_RPC_CONFIG("hermes.rpc.config"),
    HERMES_RPC_CONNECTION("hermes.rpc.connection"),
    HERMES_RPC_CONNECTORS("hermes.rpc.connectors"),
    HERMES_RPC_CRON("hermes.rpc.cron"),
    HERMES_RPC_DIAGNOSTICS("hermes.rpc.diagnostics"),
    HERMES_RPC_DISPLAY("hermes.rpc.display"),
    HERMES_RPC_FILE("hermes.rpc.file"),
    HERMES_RPC_FREE_TIER("hermes.rpc.free_tier"),
    HERMES_RPC_GROUPS("hermes.rpc.groups"),
    HERMES_RPC_HANDOFF("hermes.rpc.handoff"),
    HERMES_RPC_IMAGE("hermes.rpc.image"),
    HERMES_RPC_INBOX("hermes.rpc.inbox"),
    HERMES_RPC_MEDIA("hermes.rpc.media"),
    HERMES_RPC_MESSAGE("hermes.rpc.message"),
    HERMES_RPC_MODEL("hermes.rpc.model"),
    HERMES_RPC_ONBOARDING("hermes.rpc.onboarding"),
    HERMES_RPC_PDF("hermes.rpc.pdf"),
    HERMES_RPC_PROCESS("hermes.rpc.process"),
    HERMES_RPC_PROFILES("hermes.rpc.profiles"),
    HERMES_RPC_PROJECTS("hermes.rpc.projects"),
    HERMES_RPC_PROMPT("hermes.rpc.prompt"),
    HERMES_RPC_RELOAD("hermes.rpc.reload"),
    HERMES_RPC_ROLLBACK("hermes.rpc.rollback"),
    HERMES_RPC_RUNTIME("hermes.rpc.runtime"),
    HERMES_RPC_SESSION("hermes.rpc.session"),
    HERMES_RPC_SKILLS("hermes.rpc.skills"),
    HERMES_RPC_SLASH("hermes.rpc.slash"),
    HERMES_RPC_SUBAGENT("hermes.rpc.subagent"),
    HERMES_RPC_SUBSCRIPTION("hermes.rpc.subscription"),
    HERMES_RPC_USAGE("hermes.rpc.usage"),
    HERMES_RPC_VAULT("hermes.rpc.vault"),
    HERMES_WS_AUDIO("hermes.ws.audio"),
    HERMES_WS_DISPLAY("hermes.ws.display"),
    HERMES_WS_EVENTS("hermes.ws.events"),
    HERMES_WS_REVERSE("hermes.ws.reverse"),
    HERMES_WS_RPC("hermes.ws.rpc"),
    HERMES_WS_TERMINAL("hermes.ws.terminal"),
    LINK_EXTERNAL("link.external"),
    LINK_GITHUB_COM("link.github.com"),
    LINK_NOUSRESEARCH_COM("link.nousresearch.com"),
    LINK_PLAY_GOOGLE_COM("link.play.google.com"),
    MEDIA_MAPS_APPLE("media.maps.apple"),
    MEDIA_MAPS_GOOGLE("media.maps.google"),
    MEDIA_MAPS_OSM("media.maps.osm"),
    MEDIA_OEMBED_GENERIC("media.oembed.generic"),
    MEDIA_OEMBED_SPOTIFY("media.oembed.spotify"),
    MEDIA_OEMBED_TWITTER("media.oembed.twitter"),
    MEDIA_OEMBED_VIMEO("media.oembed.vimeo"),
    MEDIA_OEMBED_YOUTUBE("media.oembed.youtube"),
    MEDIA_PLAYBACK("media.playback"),
    MEDIA_REMOTE("media.remote"),
    MODEL_CHAT("model.chat"),
    MODEL_DISCOVERY("model.discovery"),
    MODEL_DOWNLOAD("model.download"),
    MODEL_PRESET_HERMES("model.preset.hermes"),
    MODEL_PRESET_PHONE("model.preset.phone"),
    OAUTH_CONNECTOR("oauth.connector"),
    OAUTH_HERMES("oauth.hermes"),
    OAUTH_HOSTED("oauth.hosted"),
    OAUTH_MCP("oauth.mcp"),
    RELAY_ACTIVITY("relay.activity"),
    RELAY_CONTROL("relay.control"),
    RELAY_JOBS("relay.jobs"),
    RUNTIME_DOWNLOAD("runtime.download"),
    VISUALSTUDIO_GALLERY("visualstudio.gallery"),
    VISUALSTUDIO_VSIX("visualstudio.vsix"),
    VOICE_DIRECT("voice.direct"),
    VOICE_DIRECT_ELEVENLABS("voice.direct.elevenlabs"),
    VOICE_DIRECT_GEMINI("voice.direct.gemini"),
    VOICE_DIRECT_GPT("voice.direct.gpt"),
    VOICE_DIRECT_XAI("voice.direct.xai"),
}

/** Scope is process-local. Never pass credentials, arbitrary queries or user content. */
internal class ServiceScope private constructor(
    private val digest: ByteArray,
) {
    override fun equals(other: Any?): Boolean = other is ServiceScope && digest.contentEquals(other.digest)

    override fun hashCode(): Int = digest.contentHashCode()

    override fun toString(): String = "<scope>"

    companion object {
        private val salt = ByteArray(32).also(SecureRandom()::nextBytes)

        fun of(vararg ids: String?): ServiceScope {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(salt)
            for (id in ids) {
                val bytes = id?.toByteArray()
                digest.update((bytes?.size ?: -1).toString().toByteArray())
                digest.update(':'.code.toByte())
                if (bytes != null) digest.update(bytes)
            }
            return ServiceScope(digest.digest())
        }
    }
}

internal enum class ServicePath {
    PHONE,
    LOOPBACK,
    GATEWAY,
    LOCAL_HERMES,
    REMOTE_HERMES,
}

/** Action distinguishes evidence, never permission or retry safety. */
internal enum class ServiceAction {
    GET,
    HEAD,
    POST,
    PUT,
    PATCH,
    DELETE,
    HTTP,
    RPC,
    CONNECT,
    READ,
    WRITE,
    DISCOVER,
    CHECK,
    DOWNLOAD,
    UPLOAD,
    STREAM,
    INPUT,
    OUTPUT,
    SEND,
    OPEN,
}

internal data class ServiceTarget(
    val service: ServiceId,
    val action: ServiceAction,
    val path: ServicePath,
    val subject: ServiceScope? = null,
    val profile: ServiceScope? = null,
    val operation: ServiceScope? = null,
) {
    companion object {
        fun phone(
            service: ServiceId,
            action: ServiceAction,
            subject: ServiceScope? = null,
        ) = ServiceTarget(service, action, ServicePath.PHONE, subject)

        fun health(server: DashboardServer) =
            ServiceTarget(
                ServiceId.HERMES_REST_STATUS,
                ServiceAction.CHECK,
                server.networkPath,
                ServiceScope.of(server.origin.scheme, server.origin.host, server.origin.port.toString()),
            )
    }
}

private val serviceIds = ServiceId.entries.associateBy { it.id }
private val httpActions = ServiceAction.entries.takeWhile { it != ServiceAction.HTTP }.associateBy { it.name }
private val rpcSubOperationPattern = Regex("[a-z0-9][a-z0-9_.-]{0,63}")

internal fun ServiceAvailability.rest(
    path: String,
    method: String = "GET",
    profile: String? = null,
    subject: ServiceScope? = null,
): ServiceTarget {
    val route = path.substringBefore('?').substringBefore('#')
    val family = route.removePrefix("/api/").substringBefore('/')
    return ServiceTarget(
        serviceIds["hermes.rest.$family"] ?: ServiceId.HERMES_HTTP,
        httpActions[method] ?: ServiceAction.HTTP,
        instancePath,
        subject,
        profile?.let { ServiceScope.of(it) },
        ServiceScope.of(route),
    )
}

internal fun ServiceAvailability.rpc(
    method: String,
    profile: String,
    session: String? = null,
    attachmentName: String? = null,
    subOperation: String? = null,
    subjectId: String? = null,
): ServiceTarget {
    val cleanSubOperation = subOperation?.takeIf(rpcSubOperationPattern::matches)
    val subject =
        when {
            attachmentName != null -> ServiceScope.of(session, attachmentName)
            subjectId != null -> ServiceScope.of(session, subjectId)
            else -> session?.let { ServiceScope.of(it) }
        }
    return ServiceTarget(
        serviceIds["hermes.rpc." + method.substringBefore('.')] ?: ServiceId.HERMES_RPC,
        ServiceAction.RPC,
        instancePath,
        subject,
        ServiceScope.of(profile),
        if (cleanSubOperation != null) ServiceScope.of(method, cleanSubOperation) else ServiceScope.of(method),
    )
}

internal val wsProbeOperationScope: ServiceScope = ServiceScope.of("probe")

internal fun ServiceAvailability.socket(
    profile: String,
    voice: VoiceStreamPath? = null,
    probe: Boolean = false,
) = ServiceTarget(
    if (voice == null) ServiceId.HERMES_WS_RPC else ServiceId.HERMES_WS_AUDIO,
    when (voice) {
        null -> ServiceAction.CONNECT
        VoiceStreamPath.Input -> ServiceAction.INPUT
        VoiceStreamPath.Output -> ServiceAction.OUTPUT
    },
    instancePath,
    profile = ServiceScope.of(profile),
    operation = if (probe && voice == null) wsProbeOperationScope else null,
)

/** The embedded engine uses an in-process grant, remote transports mint their own ticket. */
internal fun ServiceAvailability.gatewayReads(profile: String): List<ServiceTarget> =
    buildList {
        if (!local) add(rest("/api/auth/ws-ticket", "POST"))
        add(socket(profile))
    }

/** Only for a service execution the selected Hermes instance itself confirmed. */
internal fun ServiceAvailability.downstream(
    service: ServiceId,
    action: ServiceAction,
    subject: ServiceScope,
    profile: String? = null,
) = ServiceTarget(
    service,
    action,
    if (local) ServicePath.LOCAL_HERMES else ServicePath.REMOTE_HERMES,
    subject,
    profile?.let { ServiceScope.of(it) },
)
