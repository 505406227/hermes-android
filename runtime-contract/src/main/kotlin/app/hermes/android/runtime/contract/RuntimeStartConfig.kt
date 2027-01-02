package app.hermes.android.runtime.contract

import java.util.Locale

/** Validated hostname-to-IP-literal entry written to `:runtime`'s isolated dynamic hosts file. */
data class RuntimeHostEntry(
    val host: String,
    val ip: String,
) {
    init {
        require(RuntimeStartConfig.isValidHostname(host)) { "Invalid host entry hostname" }
        require(RuntimeStartConfig.isValidIpLiteral(ip)) { "Invalid host entry IP literal" }
    }
}

/** Validated loopback-only model relay profile passed to `:runtime` on `TX_START_GATEWAY`. */
data class RuntimeStartProfile(
    val id: String,
    val label: String,
    val host: String = RuntimeStartConfig.LOOPBACK_HOST,
    val port: Int,
    val grant: String,
    val model: String,
    val apiMode: String = RuntimeStartConfig.API_MODE_CHAT_COMPLETIONS,
) {
    init {
        require(PROFILE_ID_PATTERN.matches(id)) { "Invalid profile id" }
        val trimmed = label.trim()
        require(
            trimmed.length in 1..80 &&
                trimmed.none { it.code < 32 || it.code in 127..159 } &&
                RuntimeStartConfig.hasOnlyValidSurrogatePairs(trimmed),
        ) {
            "Invalid profile label"
        }
        require("://" !in trimmed) { "Profile label must not contain a URL" }
        require(host == RuntimeStartConfig.LOOPBACK_HOST) { "Profile host must be 127.0.0.1" }
        require(port in RuntimeStartConfig.MIN_PORT..RuntimeStartConfig.MAX_PORT) {
            "Profile port out of range: $port"
        }
        require(HEX64_PATTERN.matches(grant)) { "Invalid profile grant" }
        require(MODEL_ID_PATTERN.matches(model) && "://" !in model) { "Invalid profile model id" }
        require(apiMode in RuntimeStartConfig.VALID_API_MODES) { "Invalid profile apiMode" }
    }

    override fun toString(): String = "RuntimeStartProfile(id=$id, host=$host, port=$port, model=$model)"

    internal fun appendJson(out: StringBuilder) {
        out.append("{\"apiMode\":")
        appendJsonString(out, apiMode)
        out.append(",\"grant\":")
        appendJsonString(out, grant)
        out.append(",\"host\":")
        appendJsonString(out, host)
        out.append(",\"id\":")
        appendJsonString(out, id)
        out.append(",\"label\":")
        appendJsonString(out, label.trim())
        out.append(",\"model\":")
        appendJsonString(out, model)
        out.append(",\"port\":")
        out.append(port)
        out.append('}')
    }

    internal companion object {
        val PROFILE_ID_PATTERN = Regex("[a-f0-9]{32}")
        val HEX64_PATTERN = Regex("[a-f0-9]{64}")
        val MODEL_ID_PATTERN = Regex("[a-zA-Z0-9][a-zA-Z0-9_./:+@~-]{0,191}")
        val ALLOWED_KEYS = setOf("apiMode", "grant", "host", "id", "label", "model", "port")
    }
}

/**
 * Validated start configuration sent on `TX_START_GATEWAY`.
 *
 * Strictly forbids remote URLs, API key fields, non-`127.0.0.1` hosts in [profiles], ports outside
 * `1024..65535`, non-64-hex grants, duplicate JSON keys, unknown JSON keys, and oversized payloads.
 */
data class RuntimeStartConfig(
    val port: Int,
    val grant: String,
    val exportOwner: String = "",
    val profiles: List<RuntimeStartProfile> = emptyList(),
    val zone: String = "UTC",
    val login: String? = null,
    val model: String,
    val apiMode: String? = API_MODE_CHAT_COMPLETIONS,
    val applyModel: Boolean = false,
    val hosts: List<RuntimeHostEntry> = emptyList(),
) {
    init {
        require(port in MIN_PORT..MAX_PORT) { "Start config port out of range: $port" }
        require(RuntimeStartProfile.HEX64_PATTERN.matches(grant)) { "Invalid start config grant" }
        require(exportOwner.isEmpty() || RuntimeStartProfile.HEX64_PATTERN.matches(exportOwner)) {
            "Invalid exportOwner"
        }
        require(profiles.size <= MAX_PROFILES) { "Too many profiles: ${profiles.size}" }
        require(profiles.map { it.id }.toSet().size == profiles.size) { "Duplicate profile id" }
        require(profiles.map { it.port }.toSet().size == profiles.size) { "Duplicate profile port" }
        require(hosts.size <= MAX_HOSTS) { "Too many hosts: ${hosts.size}" }
        require(hosts.map { it.host }.toSet().size == hosts.size) { "Duplicate host entry hostname" }
        require(ZONE_PATTERN.matches(zone) && !zone.startsWith('/')) { "Invalid timezone" }
        require(login == null || login in VALID_ACCOUNT_LOGINS) { "Invalid login provider" }
        require(RuntimeStartProfile.MODEL_ID_PATTERN.matches(model) && "://" !in model) {
            "Invalid model id"
        }
        require(apiMode == null || apiMode in VALID_API_MODES) { "Invalid apiMode" }
        if (login == null) {
            require(apiMode != null) { "apiMode is required when login is null" }
        }
    }

    override fun toString(): String =
        "RuntimeStartConfig(port=$port, model=$model, profiles=${profiles.size}, hosts=${hosts.size})"

    fun toJsonString(): String {
        val out = StringBuilder(512)
        out.append("{\"apiMode\":")
        if (apiMode == null) out.append("null") else appendJsonString(out, apiMode)
        out.append(",\"applyModel\":")
        out.append(applyModel)
        out.append(",\"exportOwner\":")
        appendJsonString(out, exportOwner)
        out.append(",\"grant\":")
        appendJsonString(out, grant)
        out.append(",\"hosts\":[")
        hosts.forEachIndexed { index, entry ->
            if (index > 0) out.append(',')
            out.append("{\"host\":")
            appendJsonString(out, entry.host)
            out.append(",\"ip\":")
            appendJsonString(out, entry.ip)
            out.append('}')
        }
        out.append("],\"login\":")
        if (login == null) out.append("null") else appendJsonString(out, login)
        out.append(",\"model\":")
        appendJsonString(out, model)
        out.append(",\"port\":")
        out.append(port)
        out.append(",\"profiles\":[")
        profiles.forEachIndexed { index, profile ->
            if (index > 0) out.append(',')
            profile.appendJson(out)
        }
        out.append("],\"zone\":")
        appendJsonString(out, zone)
        out.append('}')
        val encoded = out.toString()
        require(encoded.length <= StandaloneRuntimeProtocol.MAX_START_CONFIG_JSON_LENGTH) {
            "Start config exceeds max length"
        }
        require(encoded.toByteArray(Charsets.UTF_8).size <= StandaloneRuntimeProtocol.MAX_START_CONFIG_JSON_LENGTH) {
            "Start config exceeds max UTF-8 byte length"
        }
        return encoded
    }

    companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
        const val MIN_PORT = 1024
        const val MAX_PORT = 65535
        const val MAX_PROFILES = 32
        const val MAX_HOSTS = 128

        const val API_MODE_CHAT_COMPLETIONS = "chat_completions"
        const val API_MODE_ANTHROPIC_MESSAGES = "anthropic_messages"
        const val API_MODE_CODEX_RESPONSES = "codex_responses"

        val VALID_API_MODES: Set<String> =
            setOf(
                API_MODE_CHAT_COMPLETIONS,
                API_MODE_ANTHROPIC_MESSAGES,
                API_MODE_CODEX_RESPONSES,
            )

        val VALID_ACCOUNT_LOGINS: Set<String> =
            setOf(
                "openai-codex",
                "nous",
                "minimax-oauth",
                "xai-oauth",
            )

        private val ZONE_PATTERN = Regex("[a-zA-Z0-9+_/-]{1,64}")
        private val HOST_PATTERN = Regex("[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?")
        private val ROOT_KEYS =
            setOf(
                "apiMode",
                "applyModel",
                "exportOwner",
                "grant",
                "hosts",
                "login",
                "model",
                "port",
                "profiles",
                "zone",
            )
        private val HOST_KEYS = setOf("host", "ip")

        /**
         * Strictly parses a JSON representation of [RuntimeStartConfig], rejecting duplicate keys,
         * unknown fields (including API keys and URLs), wrong value types, trailing content, and
         * oversized UTF-8 payloads.
         */
        fun fromJsonString(raw: String): RuntimeStartConfig {
            require(
                raw.isNotEmpty() &&
                    raw.length <= StandaloneRuntimeProtocol.MAX_START_CONFIG_JSON_LENGTH &&
                    raw.toByteArray(Charsets.UTF_8).size <= StandaloneRuntimeProtocol.MAX_START_CONFIG_JSON_LENGTH,
            ) {
                "Invalid start config JSON length"
            }
            val parser = StrictStartConfigJsonParser(raw)
            val fields = parser.parseRootObject(ROOT_KEYS)
            require(parser.isAtEnd()) { "Trailing content in start config JSON" }

            val portLong = fields["port"] as? Long ?: error("port must be an integer")
            require(portLong in MIN_PORT.toLong()..MAX_PORT.toLong()) { "port out of range" }
            val grant = fields["grant"] as? String ?: error("grant must be a string")
            val exportOwner = fields["exportOwner"] as? String ?: error("exportOwner must be a string")
            val zone = fields["zone"] as? String ?: error("zone must be a string")
            val login =
                when (val rawLogin = fields["login"]) {
                    null -> null
                    is String -> rawLogin
                    else -> error("login must be a string or null")
                }
            val model = fields["model"] as? String ?: error("model must be a string")
            val apiMode =
                when (val rawMode = fields["apiMode"]) {
                    null -> null
                    is String -> rawMode
                    else -> error("apiMode must be a string or null")
                }
            val applyModel = fields["applyModel"] as? Boolean ?: error("applyModel must be a boolean")
            val rawProfiles = fields["profiles"] as? List<*> ?: error("profiles must be an array")
            val profiles = rawProfiles.map(::parseProfile)
            val rawHosts = fields["hosts"] as? List<*> ?: error("hosts must be an array")
            val hosts = rawHosts.map(::parseHostEntry)

            return RuntimeStartConfig(
                port = portLong.toInt(),
                grant = grant,
                exportOwner = exportOwner,
                profiles = profiles,
                zone = zone,
                login = login,
                model = model,
                apiMode = apiMode,
                applyModel = applyModel,
                hosts = hosts,
            )
        }

        private fun parseProfile(item: Any?): RuntimeStartProfile {
            val map = item as? Map<*, *> ?: error("profile entry must be an object")
            require(map.keys == RuntimeStartProfile.ALLOWED_KEYS) {
                "profile entry has unexpected or missing keys"
            }
            val portLong = map["port"] as? Long ?: error("profile port must be an integer")
            require(portLong in MIN_PORT.toLong()..MAX_PORT.toLong()) { "profile port out of range" }
            return RuntimeStartProfile(
                id = map["id"] as? String ?: error("profile id must be a string"),
                label = map["label"] as? String ?: error("profile label must be a string"),
                host = map["host"] as? String ?: error("profile host must be a string"),
                port = portLong.toInt(),
                grant = map["grant"] as? String ?: error("profile grant must be a string"),
                model = map["model"] as? String ?: error("profile model must be a string"),
                apiMode = map["apiMode"] as? String ?: error("profile apiMode must be a string"),
            )
        }

        private fun parseHostEntry(item: Any?): RuntimeHostEntry {
            val map = item as? Map<*, *> ?: error("host entry must be an object")
            require(map.keys == HOST_KEYS) { "host entry has unexpected or missing keys" }
            return RuntimeHostEntry(
                host = map["host"] as? String ?: error("host entry hostname must be a string"),
                ip = map["ip"] as? String ?: error("host entry ip must be a string"),
            )
        }

        internal fun hasOnlyValidSurrogatePairs(value: String): Boolean {
            var index = 0
            while (index < value.length) {
                val ch = value[index]
                if (ch.isHighSurrogate()) {
                    if (index + 1 >= value.length || !value[index + 1].isLowSurrogate()) {
                        return false
                    }
                    index += 2
                } else if (ch.isLowSurrogate()) {
                    return false
                } else {
                    index += 1
                }
            }
            return true
        }

        fun isValidHostname(host: String): Boolean =
            host.length in 1..253 &&
                HOST_PATTERN.matches(host) &&
                !host.contains("..") &&
                host.split('.').all { label ->
                    label.isNotEmpty() && label.length <= 63 && !label.startsWith('-') && !label.endsWith('-')
                }

        /** Pure-JVM strict parser for IPv4 and IPv6 literals without performing DNS lookups. */
        fun isValidIpLiteral(raw: String): Boolean {
            if (raw.isEmpty() || raw.length > 45) return false
            if (raw.any { it.isWhitespace() || it.isISOControl() || it == '%' }) return false
            return if (':' in raw) isValidIpv6(raw) else isValidIpv4(raw)
        }

        private fun isValidIpv4(raw: String): Boolean {
            val parts = raw.split('.')
            if (parts.size != 4) return false
            for (part in parts) {
                if (part.isEmpty() || part.length > 3) return false
                if (part.length > 1 && part.startsWith('0')) return false
                if (part.any { it !in '0'..'9' }) return false
                val value = part.toIntOrNull() ?: return false
                if (value !in 0..255) return false
            }
            return true
        }

        private fun isValidIpv6(raw: String): Boolean {
            if (raw.contains(":::")) return false
            val doubleColonIndex = raw.indexOf("::")
            if (doubleColonIndex >= 0 && raw.indexOf("::", doubleColonIndex + 2) >= 0) return false
            val halves = raw.split("::")
            val left = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
            val right = if (halves.size == 1 || halves[1].isEmpty()) emptyList() else halves[1].split(':')
            val allGroups = left + right
            var totalWords = 0
            for ((index, group) in allGroups.withIndex()) {
                val isLast = index == allGroups.lastIndex
                if ('.' in group) {
                    if (!isLast || !isValidIpv4(group)) return false
                    totalWords += 2
                } else {
                    if (group.isEmpty() || group.length > 4) return false
                    if (group.any { ch -> ch !in '0'..'9' && ch !in 'a'..'f' && ch !in 'A'..'F' }) {
                        return false
                    }
                    totalWords += 1
                }
            }
            return if (doubleColonIndex >= 0) totalWords < 8 else totalWords == 8
        }
    }
}

private fun appendJsonString(
    out: StringBuilder,
    value: String,
) {
    out.append('"')
    for (ch in value) {
        when (ch) {
            '"' -> out.append("\\\"")
            '\\' -> out.append("\\\\")
            '\b' -> out.append("\\b")
            '\u000c' -> out.append("\\f")
            '\n' -> out.append("\\n")
            '\r' -> out.append("\\r")
            '\t' -> out.append("\\t")
            else -> {
                if (ch.code < 0x20) {
                    out.append("\\u%04x".format(Locale.ROOT, ch.code))
                } else {
                    out.append(ch)
                }
            }
        }
    }
    out.append('"')
}

private class StrictStartConfigJsonParser(
    private val input: String,
) {
    private var pos = 0

    fun isAtEnd(): Boolean = pos == input.length

    fun parseRootObject(allowedKeys: Set<String>): LinkedHashMap<String, Any?> {
        val map = parseObject(allowedKeys)
        require(map.keys == allowedKeys) { "Start config JSON has missing keys" }
        return map
    }

    private fun parseObject(allowedKeys: Set<String>): LinkedHashMap<String, Any?> {
        expect('{')
        val map = LinkedHashMap<String, Any?>()
        if (peek() == '}') {
            pos++
            return map
        }
        while (true) {
            val key = parseString()
            require(key in allowedKeys) { "Unexpected key in start config JSON: $key" }
            require(!map.containsKey(key)) { "Duplicate key in start config JSON: $key" }
            expect(':')
            val value: Any? =
                when (key) {
                    "profiles" -> parseObjectArray(RuntimeStartProfile.ALLOWED_KEYS, RuntimeStartConfig.MAX_PROFILES)
                    "hosts" -> parseObjectArray(setOf("host", "ip"), RuntimeStartConfig.MAX_HOSTS)
                    "port" -> parseLong()
                    "applyModel" -> parseBoolean()
                    "login", "apiMode" -> parseNullableString()
                    else -> parseString()
                }
            map[key] = value
            if (peek() == '}') {
                pos++
                return map
            }
            expect(',')
        }
    }

    private fun parseObjectArray(
        allowedKeys: Set<String>,
        maxItems: Int,
    ): List<LinkedHashMap<String, Any?>> {
        expect('[')
        val list = mutableListOf<LinkedHashMap<String, Any?>>()
        if (peek() == ']') {
            pos++
            return list
        }
        while (true) {
            require(list.size < maxItems) { "Array exceeds maximum length" }
            list.add(parseObject(allowedKeys))
            if (peek() == ']') {
                pos++
                return list
            }
            expect(',')
        }
    }

    private fun parseNullableString(): String? =
        if (input.startsWith("null", pos)) {
            pos += 4
            null
        } else {
            parseString()
        }

    private fun parseString(): String {
        expect('"')
        val out = StringBuilder()
        while (pos < input.length) {
            val ch = input[pos++]
            when (ch) {
                '"' -> return out.toString()
                '\\' -> {
                    require(pos < input.length) { "Truncated escape sequence" }
                    when (val esc = input[pos++]) {
                        '"', '\\', '/' -> out.append(esc)
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000c')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            require(pos + 4 <= input.length) { "Truncated unicode escape" }
                            val hex = input.substring(pos, pos + 4)
                            pos += 4
                            require(hex.all(::isAsciiHexDigit)) { "Invalid unicode escape" }
                            val codeUnit = hex.toInt(16).toChar()
                            if (codeUnit.isHighSurrogate()) {
                                require(pos + 6 <= input.length && input[pos] == '\\' && input[pos + 1] == 'u') {
                                    "Unpaired high surrogate escape"
                                }
                                val lowHex = input.substring(pos + 2, pos + 6)
                                pos += 6
                                require(lowHex.all(::isAsciiHexDigit)) { "Invalid low surrogate escape" }
                                val lowUnit = lowHex.toInt(16).toChar()
                                require(lowUnit.isLowSurrogate()) { "Expected low surrogate" }
                                out.append(codeUnit)
                                out.append(lowUnit)
                            } else {
                                require(!codeUnit.isLowSurrogate()) { "Unpaired low surrogate escape" }
                                out.append(codeUnit)
                            }
                        }
                        else -> error("Invalid escape sequence: \\$esc")
                    }
                }
                else -> {
                    require(ch.code >= 0x20) { "Unescaped control character" }
                    if (ch.isHighSurrogate()) {
                        require(pos < input.length && input[pos].isLowSurrogate()) { "Unpaired high surrogate" }
                        out.append(ch)
                        out.append(input[pos++])
                    } else {
                        require(!ch.isLowSurrogate()) { "Unpaired low surrogate" }
                        out.append(ch)
                    }
                }
            }
        }
        error("Unterminated string")
    }

    private fun isAsciiHexDigit(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

    private fun parseLong(): Long {
        val start = pos
        if (peek() == '-') pos++
        require(pos < input.length) { "Truncated integer" }
        val first = input[pos]
        require(first in '0'..'9') { "Expected digit" }
        if (first == '0') {
            pos++
            require(pos == input.length || input[pos] !in '0'..'9') { "Leading zeros are forbidden" }
        } else {
            while (pos < input.length && input[pos] in '0'..'9') pos++
        }
        val next = if (pos < input.length) input[pos] else null
        require(next != '.' && next != 'e' && next != 'E') { "Floating-point values are forbidden" }
        val token = input.substring(start, pos)
        require(token != "-0") { "Negative zero is forbidden" }
        return token.toLongOrNull() ?: error("Integer out of range: $token")
    }

    private fun parseBoolean(): Boolean =
        when {
            input.startsWith("true", pos) -> {
                pos += 4
                true
            }
            input.startsWith("false", pos) -> {
                pos += 5
                false
            }
            else -> error("Expected boolean")
        }

    private fun expect(expected: Char) {
        require(pos < input.length && input[pos] == expected) { "Expected '$expected' at position $pos" }
        pos++
    }

    private fun peek(): Char? = if (pos < input.length) input[pos] else null
}
