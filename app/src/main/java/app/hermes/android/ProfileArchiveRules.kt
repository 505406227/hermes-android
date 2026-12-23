package app.hermes.android

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

internal const val AGENT_STAGE_LIMIT = 16 * 1024 * 1024

internal class AgentArchiveProblem(
    val notice: String,
) : IOException(notice)

internal fun InputStream.readAgentArchive(): ByteArray {
    val output = ByteArrayOutputStream()
    val chunk = ByteArray(32 * 1024)
    while (true) {
        val count = read(chunk)
        if (count == -1) break
        if (count <= 0 || output.size() + count > AGENT_STAGE_LIMIT) throw AgentArchiveProblem("请选择不超过 16 MiB 的文件。")
        output.write(chunk, 0, count)
    }
    if (output.size() == 0) throw AgentArchiveProblem("文件为空。请重新选择。")
    return output.toByteArray()
}

// Credential stores and approval records are never portable. Keep in sync with Hermes
// profiles.profile_path_is_private, home_data_layout and profiles_initialization.is_consent_store.
private val privateProfileNames =
    setOf(
        "npmrc",
        ".npmrc",
        ".op.env",
        ".anthropic_oauth.json",
        ".copilot_jwt.json",
        "google_token.json",
        "google_oauth.json",
        "google_oauth_pending.json",
        "google_client_secret.json",
        "google_chat_user_tokens",
        "google_chat_user_client_secret.json",
        "google_chat_user_oauth_pending.json",
        "google_chat_user_token.json",
        "google_chat_user_oauth_pending",
        "slack_tokens.json",
        "honcho.json",
        "mem0.json",
        "webhook_subscriptions.json",
        "teams_pipeline_store.json",
        "mcp-tokens",
        "vault",
        "pairing",
        "backend_migration",
        "backend_migration.json",
        "browser-profile",
        "browser_auth",
        "bot-desktop",
        "webapp",
        "browser-profiles",
        "browser_profiles",
        "feishu_comment_pairing.json",
        "bws_cache.json",
        "bws_cache.enc.json",
        "op_cache.json",
        "photon-sidecar.json",
        "node_token.json",
        "proxy",
        "proxy_token",
        "chrome-debug",
        "state-snapshots",
        "backups",
        "home",
        "uploads",
        "id_rsa",
        "id_ed25519",
        ".ssh",
        ".gnupg",
        "credentials.json",
        "auth.json",
        ".env",
    )
private val privateProfileTrees =
    listOf(
        "whatsapp/session",
        "platforms/whatsapp/session",
        "matrix/store",
        "platforms/matrix/store",
        "weixin/accounts",
    )

internal fun privateProfilePath(parts: List<String>): Boolean {
    val names = parts.map { it.trimEnd(' ', '.').lowercase() }
    if (names.any { name ->
            name in privateProfileNames ||
                name.startsWith("auth.json.") ||
                name.startsWith(".env.") &&
                name !in setOf(".env.template", ".env.example") ||
                name.startsWith(".proxy_token.") ||
                name.startsWith("shell-hooks-allowlist.json") ||
                name.startsWith("config.yaml.bak") ||
                name.startsWith("config.yaml.corrupt.") ||
                name.endsWith(".pem") ||
                name.endsWith(".p12") ||
                name.endsWith(".pfx") ||
                name.endsWith(".jks")
        }
    ) {
        return true
    }
    val path = names.joinToString("/")
    return privateProfileTrees.any { path == it || path.startsWith("$it/") }
}

private val envIdentifier = Regex("[a-zA-Z_][a-zA-Z_0-9]{0,127}")
private val sensitiveEnv =
    Regex("(?:api[_-]?key|secret|token|password|passwd|private[_-]?key|access[_-]?key|auth[_-]?header)$", RegexOption.IGNORE_CASE)

internal fun sensitiveProfileField(name: String): Boolean = sensitiveEnv.containsMatchIn(name)

internal fun DistributionManifest.validateMobileManifest() {
    require(nativeProfileName.matches(name.lowercase()) && version.isNotBlank())
    require(
        listOf(name, version, description, author, hermesRequires, license, source, installedAt).all {
            it.length <= 4096 && it.none(Char::isISOControl)
        },
    )
    require(envRequires.size <= 256 && envRequires.distinctBy { it.name }.size == envRequires.size)
    for (item in envRequires) {
        require(envIdentifier.matches(item.name) && item.description.none(Char::isISOControl))
        require(item.defaultValue?.none(Char::isISOControl) != false)
        require(!sensitiveProfileField(item.name) || item.defaultValue.isNullOrEmpty())
    }
    require(distributionOwned.size <= 512 && distributionOwned.distinct().size == distributionOwned.size)
    for (item in distributionOwned) {
        require(normalizeTarPath(item) == item && !AgentExportScrubber.isMandatorySecretOrRuntimePath(item.split('/')))
        require(item.substringBefore('/').lowercase() !in PERSONAL_DATA_ROOT_NAMES)
    }
}

/**
 * The distribution manifest contains a flat mapping plus two block lists. Accept the forms emitted
 * by Hermes and this app. Never resolve object tags, aliases, merge keys, or external references.
 */
internal fun parseDistributionYaml(yamlText: String): DistributionManifest {
    require(yamlText.length in 1..262144)
    val fields = linkedMapOf<String, String>()
    val vars = mutableListOf<MutableMap<String, String>>()
    val paths = mutableListOf<String>()
    var section = ""
    var listIndent = -1
    var listStarted = false
    val scalarNames = setOf("name", "version", "description", "hermes_requires", "author", "license", "source", "installed_at")

    fun scalar(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) return ""
        return when (text.first()) {
            '"' -> StrictJsonReader(text).read() as String
            '\'' -> {
                require(text.length >= 2 && text.last() == '\'')
                val inner = text.drop(1).dropLast(1)
                require('\'' !in inner.replace("''", ""))
                inner.replace("''", "'")
            }
            else -> {
                require(text.first() !in "!&*|[{@%" && !text.startsWith("> ") && text != ">" && ": " !in text)
                text.substringBefore(" #").trimEnd()
            }
        }
    }

    fun parseEntry(raw: String): Pair<String, String> {
        val at = raw.indexOf(':')
        require(at > 0 && (at == raw.lastIndex || raw[at + 1] == ' '))
        return raw.take(at).trim() to raw.drop(at + 1).trim()
    }
    for (raw in yamlText.removePrefix("\uFEFF").lineSequence()) {
        if (raw.isBlank() || raw.trimStart().startsWith("#")) continue
        require(raw.length <= 8192 && raw.none(Char::isISOControl))
        val row = raw.trim()
        val depth = raw.length - raw.trimStart().length
        val listItem = row.startsWith("- ")
        if (depth == 0 && !listItem) {
            require(section.isEmpty() || listStarted)
            val (name, value) = parseEntry(row)
            require(name !in fields)
            section = ""
            if (name == "env_requires" || name == "distribution_owned") {
                require(value.isEmpty() || value == "[]")
                if (value.isEmpty()) section = name
                fields[name] = ""
                listIndent = -1
                listStarted = false
            } else {
                require(name in scalarNames)
                fields[name] = scalar(value)
            }
            continue
        }
        require(section.isNotBlank())
        if (listItem) {
            if (!listStarted) listIndent = depth
            require(depth == listIndent)
            listStarted = true
            if (section == "distribution_owned") {
                paths.add(scalar(row.drop(2)).trimEnd('/'))
                continue
            }
            vars.add(linkedMapOf())
        } else {
            require(listStarted && depth == listIndent + 2)
        }
        require(section == "env_requires")
        val (key, value) = parseEntry(row.removePrefix("- "))
        require(key in setOf("name", "description", "required", "default") && key !in vars.last())
        if (key == "required") require(value.lowercase() in setOf("true", "false"))
        vars.last()[key] = scalar(value)
    }
    require(section.isEmpty() || listStarted)
    return DistributionManifest(
        name = fields.getValue("name"),
        version = fields["version"] ?: "0.1.0",
        description = fields["description"].orEmpty(),
        hermesRequires = fields["hermes_requires"].orEmpty(),
        author = fields["author"].orEmpty(),
        license = fields["license"].orEmpty(),
        source = fields["source"].orEmpty(),
        installedAt = fields["installed_at"].orEmpty(),
        envRequires =
            vars.map {
                DistributionEnvRequirement(
                    it.getValue("name"),
                    it["description"].orEmpty(),
                    it["required"]?.lowercase() != "false",
                    it["default"],
                )
            },
        distributionOwned = paths.ifEmpty { DEFAULT_DISTRIBUTION_OWNED_PATHS },
    ).also { it.validateMobileManifest() }
}
