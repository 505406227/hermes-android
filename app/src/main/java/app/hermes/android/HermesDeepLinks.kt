package app.hermes.android

import android.content.Intent
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

internal const val HERMES_DEEP_LINK_SCHEME: String = "hermes"
private const val MAX_DEEP_LINK_LENGTH: Int = 4096
private val deepLinkSlugRegex = Regex("""^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$""")
private val deepLinkRepoRegex = Regex("""^[a-zA-Z0-9._-]{1,100}/[a-zA-Z0-9._-]{1,100}$""")
private val deepLinkIdRegex = Regex("""^[a-zA-Z0-9._:-]{1,128}$""")

// The external link may use a short alias, while the native hub accepts source IDs.
// Keep plugin origins independent of the skill directory.
private val distributionOrigins = setOf("hub", "catalog", "git", "url")
private val skillOrigins =
    distributionOrigins +
        setOf(
            "all",
            "official",
            "hermes-index",
            "skills-sh",
            "skills.sh",
            "well-known",
            "github",
            "clawhub",
            "lobehub",
            "browse-sh",
        )

internal fun HermesDeepLink.SkillInstall.hubSource(): String =
    when (source) {
        null, "hub" -> "all"
        "catalog" -> "official"
        "git" -> "github"
        "skills.sh" -> "skills-sh"
        else -> source
    }

internal fun HermesDeepLink.SkillInstall.matchesSkill(entry: SkillHubEntry): Boolean {
    if (entry.identifier.isBlank() || name != entry.name && name != entry.identifier) return false
    val expected = hubSource()
    val actual = if (entry.source == "skills.sh") "skills-sh" else entry.source
    return expected == "all" || expected == actual
}

internal enum class HermesLaunchTargetMode(
    val wireValue: String,
) {
    CHAT("chat"),
    NEW_CHAT("new_chat"),
    VOICE("voice"),
    COMMAND_CENTER("command_center"),
    FILES("files"),
    ;

    companion object {
        fun fromWire(raw: String?): HermesLaunchTargetMode =
            entries.firstOrNull { it.wireValue == raw?.trim()?.lowercase(Locale.ROOT) } ?: CHAT
    }
}

internal sealed interface HermesDeepLink {
    val requiresUserConfirmation: Boolean

    data class Launch(
        val mode: HermesLaunchTargetMode = HermesLaunchTargetMode.CHAT,
        val profile: String? = null,
        val sessionId: String? = null,
        val prompt: String? = null,
    ) : HermesDeepLink {
        override fun toString(): String = "Launch(mode=$mode, profile=$profile, prompt=redacted)"

        override val requiresUserConfirmation: Boolean get() = false
    }

    data class PluginInstall(
        val name: String,
        val source: String? = null,
        val repo: String? = null,
        val profile: String? = null,
    ) : HermesDeepLink {
        override val requiresUserConfirmation: Boolean get() = true
    }

    data class SkillInstall(
        val name: String,
        val source: String? = null,
        val profile: String? = null,
    ) : HermesDeepLink {
        override val requiresUserConfirmation: Boolean get() = true
    }

    data class BlueprintInstantiate(
        val blueprintName: String,
        val profile: String? = null,
    ) : HermesDeepLink {
        override val requiresUserConfirmation: Boolean get() = true
    }

    data class ConnectionsDone(
        val provider: String? = null,
        val connectionId: String? = null,
        val status: String = "ok",
        val stateNonce: String? = null,
    ) : HermesDeepLink {
        override val requiresUserConfirmation: Boolean get() = false

        override fun toString(): String =
            "ConnectionsDone(provider=$provider, connectionId=$connectionId, status=$status, stateNonce=redacted)"
    }

    data class Unsupported(
        val reason: String,
    ) : HermesDeepLink {
        override val requiresUserConfirmation: Boolean get() = false
    }
}

/**
 * Pure JVM parser & security validator for official Hermes deep links:
 * - `hermes://launch`
 * - `hermes://plugin/install`
 * - `hermes://skill/install`
 * - `hermes://blueprint/<name>`
 * - `hermes://connections/done`
 */
internal fun parseHermesDeepLink(rawUri: String?): HermesDeepLink? {
    val trimmed = rawUri?.trim() ?: return null
    if (trimmed.isEmpty() || trimmed.length > MAX_DEEP_LINK_LENGTH) {
        return HermesDeepLink.Unsupported("链接长度超出限制")
    }
    if (trimmed.any { it.isISOControl() }) {
        return HermesDeepLink.Unsupported("链接包含非法控制字符")
    }
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return HermesDeepLink.Unsupported("链接格式无效")
    if (!uri.scheme.equals(HERMES_DEEP_LINK_SCHEME, ignoreCase = true)) return null
    if (uri.rawUserInfo != null) {
        return HermesDeepLink.Unsupported("链接不允许包含凭据")
    }
    val host =
        uri.host
            ?.trim()
            ?.lowercase(Locale.ROOT)
            .orEmpty()
    val rawPath = uri.rawPath.orEmpty()
    if (".." in rawPath || '\\' in rawPath) {
        return HermesDeepLink.Unsupported("链接路径包含非法遍历字符")
    }
    val segments =
        rawPath
            .split('/')
            .filter { it.isNotEmpty() }
            .map { decodeQueryPart(it) }
    val params = parseQueryParams(uri.rawQuery) ?: return HermesDeepLink.Unsupported("链接参数重复或无效。")
    val profile = params["profile"]
    if (profile != null && (!validDeepLinkProfile(profile) || profile != profile.trim() || host == "connections")) {
        return HermesDeepLink.Unsupported("请检查链接中的 Bot。")
    }
    if (uri.port != -1 ||
        uri.rawFragment != null ||
        segments.any { it == "." || it == ".." || '/' in it || '\\' in it } ||
        host != "launch" &&
        params.keys.any { it in setOf("session", "prompt", "mode") }
    ) {
        return HermesDeepLink.Unsupported("链接目标不明确。")
    }
    val source = params["source"]?.trim()?.lowercase(Locale.ROOT)
    if (host == "skill" || host == "plugin") {
        val origins = if (host == "skill") skillOrigins else distributionOrigins
        if (segments.size > 2 ||
            segments.size == 2 &&
            params["name"]?.let { it != segments[1] } == true ||
            source != null &&
            source !in origins ||
            host == "skill" &&
            "repo" in params
        ) {
            return HermesDeepLink.Unsupported("请检查名称和来源。")
        }
    }

    return when (host) {
        "launch" -> {
            val session = params["session"]
            if (segments.isNotEmpty() ||
                session != null &&
                !deepLinkIdRegex.matches(session) ||
                params["mode"]?.let { mode -> HermesLaunchTargetMode.entries.none { it.wireValue.equals(mode, true) } } == true
            ) {
                return HermesDeepLink.Unsupported("请检查链接中的对话和打开方式。")
            }
            val mode = HermesLaunchTargetMode.fromWire(params["mode"])
            val prompt = params["prompt"]?.trim()
            if (session != null &&
                mode == HermesLaunchTargetMode.NEW_CHAT ||
                prompt != null &&
                (prompt.isEmpty() || prompt.length > 2000 || prompt.any(Char::isISOControl))
            ) {
                return HermesDeepLink.Unsupported("请检查目标对话或草稿内容。")
            }
            HermesDeepLink.Launch(
                mode = mode,
                profile = profile,
                sessionId = session,
                prompt = prompt,
            )
        }
        "plugin" -> {
            if (segments.firstOrNull()?.lowercase(Locale.ROOT) != "install") {
                return HermesDeepLink.Unsupported("不支持的插件链接操作")
            }
            val name =
                (params["name"] ?: segments.getOrNull(1))
                    ?.trim()
                    ?.takeIf { deepLinkSlugRegex.matches(it) }
                    ?: return HermesDeepLink.Unsupported("缺少有效的插件名称")
            val repo = params["repo"]?.trim()?.takeIf { deepLinkRepoRegex.matches(it) }
            if ("repo" in params && (repo == null || repo.split('/').any { it == "." || it == ".." })) {
                return HermesDeepLink.Unsupported("请检查插件仓库地址。")
            }
            HermesDeepLink.PluginInstall(name = name, source = source, repo = repo, profile = profile)
        }
        "skill" -> {
            if (segments.firstOrNull()?.lowercase(Locale.ROOT) != "install") {
                return HermesDeepLink.Unsupported("不支持的技能链接操作")
            }
            val name =
                (params["name"] ?: segments.getOrNull(1))
                    ?.trim()
                    ?.takeIf { deepLinkSlugRegex.matches(it) }
                    ?: return HermesDeepLink.Unsupported("缺少有效的技能名称")
            HermesDeepLink.SkillInstall(name = name, source = source, profile = profile)
        }
        "blueprint" -> {
            if (segments.size > 1 || segments.isNotEmpty() && params["name"]?.let { it != segments.first() } == true) {
                return HermesDeepLink.Unsupported("请确认要使用哪个任务模板。")
            }
            val name =
                (segments.firstOrNull() ?: params["name"])
                    ?.trim()
                    ?.takeIf { deepLinkSlugRegex.matches(it) }
                    ?: return HermesDeepLink.Unsupported("缺少有效的蓝图名称")
            HermesDeepLink.BlueprintInstantiate(blueprintName = name, profile = profile)
        }
        "connections" -> {
            if (segments.singleOrNull()?.lowercase(Locale.ROOT) != "done") {
                return HermesDeepLink.Unsupported("不支持的连接回调路径")
            }
            val provider = params["provider"]?.trim()?.takeIf { deepLinkSlugRegex.matches(it) }
            val connectionId = params["connection_id"]?.trim()?.takeIf { deepLinkIdRegex.matches(it) }
            val status =
                params["status"]
                    ?.trim()
                    ?.lowercase(Locale.ROOT)
                    ?.takeIf { it in setOf("ok", "success", "error", "cancelled") }
                    ?: "ok"
            val stateNonce = params["state"]?.trim()?.takeIf { it.length in 8..256 && it.none(Char::isISOControl) }
            HermesDeepLink.ConnectionsDone(
                provider = provider,
                connectionId = connectionId,
                status = status,
                stateNonce = stateNonce,
            )
        }
        else -> HermesDeepLink.Unsupported("不支持的 Hermes 链接目标: $host")
    }
}

internal fun parseHermesDeepLinkIntent(intent: Intent?): HermesDeepLink? {
    if (intent?.action != Intent.ACTION_VIEW) return null
    val uriString = intent.data?.toString() ?: return null
    return parseHermesDeepLink(uriString)
}

private fun validDeepLinkProfile(profile: String): Boolean {
    val clean = profile.trim()
    return nativeProfileName.matches(clean) && clean !in setOf("all", "current")
}

private fun parseQueryParams(rawQuery: String?): Map<String, String>? {
    if (rawQuery.isNullOrBlank()) return emptyMap()
    val map = LinkedHashMap<String, String>()
    for (pair in rawQuery.split('&')) {
        if (pair.isEmpty()) continue
        val eq = pair.indexOf('=')
        val key = if (eq >= 0) decodeQueryPart(pair.substring(0, eq)) else decodeQueryPart(pair)
        val value = if (eq >= 0) decodeQueryPart(pair.substring(eq + 1)) else ""
        val normalized = key.lowercase(Locale.ROOT)
        if (normalized.isBlank() || normalized in map || normalized.any(Char::isISOControl) || '\uFFFD' in value) return null
        map[normalized] = value
    }
    return map
}

private fun decodeQueryPart(raw: String): String = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
