package app.hermes.android

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private const val MAX_PROFILE_HTTP_BYTES: Long = 2L * 1024L * 1024L
private const val MAX_ARCHIVE_DOWNLOAD_BYTES: Long = 32L * 1024L * 1024L
private const val MAX_TAR_ENTRY_BYTES: Int = 16 * 1024 * 1024
internal const val MAX_TAR_TOTAL_BYTES: Long = 64L * 1024L * 1024L
internal const val MAX_TAR_ENTRIES: Int = 4096
private const val TAR_BLOCK_SIZE: Int = 512

internal const val DISTRIBUTION_MANIFEST_FILENAME: String = "distribution.yaml"
internal const val DESKTOP_OVERLAY_FILENAME: String = "desktop.json"

internal val DEFAULT_EXPORT_EXCLUDE_ROOT_NAMES: Set<String> =
    setOf(
        "auth.json",
        ".env",
        "state.db",
        "state.db-wal",
        "state.db-shm",
        "hermes_state.db",
        "response_store.db",
        "response_store.db-wal",
        "response_store.db-shm",
        "gateway.pid",
        "gateway_state.json",
        "processes.json",
        "gateway-connections.json",
        "gateway-connection-tokens.json",
        "hermes-agent",
        ".worktrees",
        "profiles",
        "bin",
        "node_modules",
        ".hermes-runtime",
        "config.yaml.lock",
        "logs",
    )

internal val PERSONAL_DATA_ROOT_NAMES: Set<String> =
    setOf("memories", "sessions", "plans", "workspace", "home", "backups", "cache", "local")

internal val DEFAULT_DISTRIBUTION_OWNED_PATHS: List<String> =
    listOf("SOUL.md", "config.yaml", "mcp.json", "skills", "cron", DISTRIBUTION_MANIFEST_FILENAME)

private val gatewayConnectionStoreRegex = Regex("^gateway-connections?(?:-tokens)?\\.json(?:\\..+)?$", RegexOption.IGNORE_CASE)
private val stateDbRegex = Regex("^(?:state|response_store|hermes_state)\\.db(?:[-.].+)?$", RegexOption.IGNORE_CASE)
private val exportScrubSuffixes: Set<String> =
    setOf(
        ".md",
        ".txt",
        ".yaml",
        ".yml",
        ".json",
        ".jsonl",
        ".toml",
        ".ini",
        ".cfg",
        ".conf",
        ".py",
        ".sh",
        ".bash",
        ".zsh",
        ".js",
        ".ts",
        ".tsx",
        ".jsx",
        ".css",
        ".html",
        ".xml",
        ".csv",
    )
private val exportScrubNames: Set<String> = setOf(".cursorrules")

private val secretTokenPatterns: List<Regex> =
    listOf(
        Regex("""sk-ant-[A-Za-z0-9_-]{12,}"""),
        Regex("""sk-or-v1-[A-Za-z0-9_-]{16,}"""),
        Regex("""sk-[A-Za-z0-9_-]{20,}"""),
        Regex("""(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}"""),
        Regex("""xox[baprs]-[A-Za-z0-9-]{10,}"""),
        Regex("""AIza[0-9A-Za-z_-]{30,}"""),
        Regex("""AKIA[0-9A-Z]{16}"""),
        Regex("""glpat-[A-Za-z0-9_-]{16,}"""),
        Regex("""hf_[A-Za-z0-9]{20,}"""),
        Regex("""\b\d{8,12}:[A-Za-z0-9_-]{30,}\b"""),
        Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]{12,}"""),
        Regex("""[A-Za-z][A-Za-z0-9+.-]*://[^\s/@:]+:[^\s/@]+@[^\s'"`<>]+"""),
    )

private val secretAssignmentLineRegex =
    Regex(
        """(?m)^([ \t]*(?:["']?[A-Za-z0-9_.-]*(?:api[_-]?key|secret|token|password|passwd|private[_-]?key|access[_-]?key|auth[_-]?header)["']?)[ \t]*[:=][ \t]*)(["']?)([^#\r\n"']+)(\2)([ \t]*(?:#.*)?)$""",
        RegexOption.IGNORE_CASE,
    )

private val versionOpRegex = Regex("""^\s*(>=|<=|==|!=|>|<)\s*(.+?)\s*$""")

internal enum class AgentExportFormat(
    val label: String,
) {
    PROFILE_ARCHIVE_TAR_GZ("Profile 归档"),
    DISTRIBUTION_YAML_BUNDLE("可分享分发包"),
}

@Immutable
internal data class AgentExportSelection(
    val format: AgentExportFormat = AgentExportFormat.PROFILE_ARCHIVE_TAR_GZ,
    val includePersona: Boolean = true,
    val includeConfig: Boolean = true,
    val includeMcp: Boolean = true,
    val includeSkills: Boolean = true,
    val includeCron: Boolean = true,
    val includeDesktopOverlay: Boolean = true,
    // Strictly explicit opt-in: personal memory, user profile, and sessions default to false.
    val includePersonalMemory: Boolean = false,
    val includeUserProfile: Boolean = false,
    val includeSessions: Boolean = false,
    val excludedMcpServers: Set<String> = emptySet(),
)

@Immutable
internal data class DistributionEnvRequirement(
    val name: String,
    val description: String = "",
    val required: Boolean = true,
    val defaultValue: String? = null,
)

@Immutable
internal data class DistributionManifest(
    val name: String,
    val version: String = "0.1.0",
    val description: String = "",
    val hermesRequires: String = "",
    val author: String = "",
    val license: String = "",
    val envRequires: List<DistributionEnvRequirement> = emptyList(),
    val distributionOwned: List<String> = DEFAULT_DISTRIBUTION_OWNED_PATHS,
    val source: String = "",
    val installedAt: String = "",
)

@Immutable
internal data class DesktopAppearanceOverlay(
    val theme: String? = null,
    val accentColor: String? = null,
    val layout: String? = null,
    val avatarEmoji: String? = null,
    val extraJson: String? = null,
) {
    fun toJsonString(): String {
        val obj = extraJson?.takeIf(String::isNotBlank)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        theme?.takeIf(String::isNotBlank)?.let { obj.put("theme", it) }
        accentColor?.takeIf(String::isNotBlank)?.let { obj.put("accent_color", it) }
        layout?.takeIf(String::isNotBlank)?.let { obj.put("layout", it) }
        avatarEmoji?.takeIf(String::isNotBlank)?.let { obj.put("avatar_emoji", it) }
        return obj.toString(2)
    }
}

@Immutable
internal data class AgentProfileEntry(
    val name: String,
    val isDefault: Boolean,
    val model: String?,
    val provider: String?,
    val hasEnv: Boolean,
    val skillCount: Int,
    val gatewayRunning: Boolean,
    val description: String,
    val descriptionAuto: Boolean,
    val displayName: String,
    val botTitle: String,
    val uiPreferences: BotProfileUiPreferences,
    val distributionName: String?,
    val distributionVersion: String?,
    val distributionSource: String?,
    val hasAlias: Boolean,
) {
    val label: String get() = botTitle.ifBlank { uiPreferences.title.ifBlank { displayName.ifBlank { name } } }
}

@Immutable
internal data class UnfinishedProfileDelete(
    val name: String,
    val message: String,
)

@Immutable
internal data class AgentProfileListSnapshot(
    val profiles: List<AgentProfileEntry>,
    val unfinishedDeletes: List<UnfinishedProfileDelete> = emptyList(),
)

@Immutable
internal data class ProfileRenameResult(
    val name: String,
    val displayName: String? = null,
)

@Immutable
internal data class ProfileDeleteResult(
    val ok: Boolean,
    val identitySettled: Boolean = true,
    val settlementPending: Boolean = false,
    val retryCommand: String? = null,
)

@Immutable
internal data class ProfileSoulDocument(
    val content: String,
    val exists: Boolean,
)

@Immutable
internal data class ProfileDescribeAutoResult(
    val ok: Boolean,
    val reason: String? = null,
    val description: String = "",
    val descriptionAuto: Boolean = false,
)

@Immutable
internal data class ProfileActiveState(
    val active: String,
    val current: String,
)

@Immutable
internal data class VersionCheckResult(
    val compatible: Boolean,
    val requiredSpec: String,
    val currentVersion: String,
    val message: String? = null,
)

@Immutable
internal data class EnvDependencyStatus(
    val requirement: DistributionEnvRequirement,
    val satisfied: Boolean,
)

@Immutable
internal data class ScrubReport(
    val includedFiles: List<String>,
    val excludedFiles: List<String>,
    val scrubbedFiles: List<String>,
    val secretsScrubbedCount: Int,
)

internal data class ScrubbedArchiveResult(
    val archiveBytes: ByteArray,
    val report: ScrubReport,
)

internal data class DistributionBundleExport(
    val manifestYaml: String,
    val envTemplate: String,
    val desktopOverlayJson: String?,
    val archiveBytes: ByteArray,
    val report: ScrubReport,
)

@Immutable
internal data class AgentImportPreview(
    val format: AgentExportFormat,
    val inferredName: String,
    val targetName: String,
    val nameConflict: Boolean,
    val reservedNameRejected: Boolean,
    val symlinkRejected: Boolean,
    val multiRootRejected: Boolean = false,
    val unsafePathsRejected: List<String>,
    val manifest: DistributionManifest?,
    val desktopOverlay: DesktopAppearanceOverlay?,
    val containsPersonalMemory: Boolean,
    val containsUserProfile: Boolean,
    val containsSessions: Boolean,
    val containsCronJobs: Boolean,
    val includedEntries: List<String>,
    val scrubbedOrBlockedEntries: List<String>,
    val versionCheck: VersionCheckResult,
    val envDependencies: List<EnvDependencyStatus>,
    val warnings: List<String>,
) {
    val missingRequiredEnvVars: List<String>
        get() = envDependencies.filter { it.requirement.required && !it.satisfied }.map { it.requirement.name }

    val canImport: Boolean
        get() =
            !nameConflict &&
                !reservedNameRejected &&
                includedEntries.isNotEmpty() &&
                scrubbedOrBlockedEntries.isEmpty() &&
                !symlinkRejected &&
                !multiRootRejected &&
                unsafePathsRejected.isEmpty() &&
                versionCheck.compatible &&
                nativeProfileName.matches(targetName)
}

@Immutable
internal data class ProfileImportOutcome(
    val name: String,
    val desktopOverlay: DesktopAppearanceOverlay? = null,
)

@Immutable
internal data class PostImportVerification(
    val profileName: String,
    val verified: Boolean,
    val profilePresent: Boolean,
    val soulReadable: Boolean,
    val desktopOverlay: DesktopAppearanceOverlay?,
    val missingRequiredEnvVars: List<String>,
    val issues: List<String>,
)

internal object AgentExportScrubber {
    fun shouldScrubFile(relativePath: String): Boolean {
        val clean = relativePath.trim().trimStart('/')
        val fileName = clean.substringAfterLast('/')
        val lowerName = fileName.lowercase()
        if (fileName in exportScrubNames) return true
        if (lowerName.endsWith(".env.example") || lowerName.startsWith("config.yaml.")) return true
        val dot = lowerName.lastIndexOf('.')
        if (dot <= 0) return false
        return lowerName.substring(dot) in exportScrubSuffixes
    }

    fun isMandatorySecretOrRuntimePath(parts: List<String>): Boolean {
        if (parts.isEmpty()) return true
        val first = parts.first()
        val firstLower = first.lowercase()
        if (firstLower in DEFAULT_EXPORT_EXCLUDE_ROOT_NAMES || privateProfilePath(parts)) return true
        if (gatewayConnectionStoreRegex.matches(first) || stateDbRegex.matches(first)) return true
        // Never allow auth.json, .env, or runtime logs at any nested depth.
        for (segment in parts) {
            val lower = segment.lowercase()
            if (lower == ".env" ||
                lower == "auth.json" ||
                lower == "logs" ||
                lower.endsWith(".key") ||
                lower == "credentials.json"
            ) {
                return true
            }
            if (gatewayConnectionStoreRegex.matches(segment) || stateDbRegex.matches(segment)) {
                return true
            }
        }
        if (parts.last().lowercase().endsWith(".log")) return true
        // Under cron/, only cron/jobs.json is shareable; all sibling runtime state is excluded.
        if (first == "cron" && parts.size >= 2 && parts[1] != "jobs.json") return true
        // Under skills/, dot-bookkeeping files (.hub, .usage.json, locks) are runtime-owned.
        if (first == "skills" && parts.size == 2 && parts[1].startsWith(".")) return true
        return false
    }

    fun isAllowedBySelection(
        parts: List<String>,
        selection: AgentExportSelection,
    ): Boolean {
        if (isMandatorySecretOrRuntimePath(parts)) return false
        val first = parts.first()
        val rel = parts.joinToString("/")
        if (first != first.lowercase() && first.lowercase() in PERSONAL_DATA_ROOT_NAMES) return false
        return when {
            first == "SOUL.md" -> selection.includePersona
            first == "config.yaml" -> selection.includeConfig
            first == "mcp.json" -> selection.includeMcp
            first == "skills" -> selection.includeSkills
            first == "cron" -> selection.includeCron && (parts.size == 1 || parts[1] == "jobs.json")
            first == DESKTOP_OVERLAY_FILENAME -> selection.includeDesktopOverlay
            first == DISTRIBUTION_MANIFEST_FILENAME -> true
            first == ".env.template" || first == ".env.EXAMPLE" -> true
            rel.equals("memories/MEMORY.md", ignoreCase = true) || first == "MEMORY.md" -> selection.includePersonalMemory
            rel.equals("memories/USER.md", ignoreCase = true) || first == "USER.md" -> selection.includeUserProfile
            first == "memories" -> selection.includePersonalMemory
            first == "sessions" -> selection.includeSessions
            first in PERSONAL_DATA_ROOT_NAMES -> false
            selection.format == AgentExportFormat.DISTRIBUTION_YAML_BUNDLE -> true
            else -> true
        }
    }

    /** Masks every `{"encoding": ..., "value": "<non-empty>"}` secret envelope to `"***"`. */
    fun maskSecretEnvelopesJson(text: String): Pair<String, Int> {
        val trimmed = text.trim()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return text to 0
        val parsed =
            try {
                StrictJsonReader(trimmed).read()
            } catch (_: Exception) {
                return text to 0
            }
        var count = 0

        fun walk(node: Any?): Any? =
            when (node) {
                is JSONArray -> {
                    val out = JSONArray()
                    for (i in 0 until node.length()) {
                        out.put(walk(node.opt(i)))
                    }
                    out
                }
                is JSONObject -> {
                    val keys = node.keys().asSequence().toSet()
                    val rawVal = node.opt("value")
                    if (keys == setOf("encoding", "value") && rawVal is String && rawVal.isNotEmpty() && rawVal != "***") {
                        count++
                        JSONObject().put("encoding", node.opt("encoding")).put("value", "***")
                    } else {
                        val out = JSONObject()
                        for (key in keys) {
                            val item = node.opt(key)
                            if (item is String &&
                                sensitiveProfileField(key) &&
                                item.isNotBlank() &&
                                item != "***" &&
                                !item.startsWith("$") &&
                                !item.startsWith("<")
                            ) {
                                count++
                                out.put(key, "***")
                            } else {
                                out.put(key, walk(item))
                            }
                        }
                        out
                    }
                }
                else -> node
            }

        val masked = walk(parsed)
        if (count == 0) return text to 0
        val rendered =
            when (masked) {
                is JSONObject -> masked.toString(2)
                is JSONArray -> masked.toString(2)
                else -> text
            }
        return rendered to count
    }

    /** Scrubs secret envelopes, API tokens, bearer headers, URL credentials, and key=value secrets. */
    fun redactSecretsText(text: String): Pair<String, Int> {
        var total = 0
        val (envelopeMasked, envelopeCount) = maskSecretEnvelopesJson(text)
        total += envelopeCount
        var current = envelopeMasked
        for (pattern in secretTokenPatterns) {
            current =
                pattern.replace(current) { match ->
                    total++
                    if (match.value.startsWith("Bearer ", ignoreCase = true)) "Bearer ***" else "***"
                }
        }
        current =
            secretAssignmentLineRegex.replace(current) { match ->
                val prefix = match.groupValues[1]
                val quote = match.groupValues[2]
                val rawValue = match.groupValues[3].trim()
                val trailingComment = match.groupValues[5]
                val safePlaceholder =
                    rawValue.isEmpty() ||
                        rawValue == "***" ||
                        rawValue == "null" ||
                        rawValue == "true" ||
                        rawValue == "false" ||
                        rawValue.startsWith("\${") ||
                        rawValue.startsWith("$") ||
                        rawValue.startsWith("<")
                if (safePlaceholder) {
                    match.value
                } else {
                    total++
                    "$prefix$quote***$quote$trailingComment"
                }
            }
        return current to total
    }
}

internal data class TarArchiveEntry(
    val path: String,
    val typeFlag: Byte,
    val bytes: ByteArray,
)

internal object TarGzCodec {
    private const val TYPE_FILE: Byte = '0'.code.toByte()
    private const val TYPE_ALT_FILE: Byte = 0
    private const val TYPE_HARDLINK: Byte = '1'.code.toByte()
    private const val TYPE_SYMLINK: Byte = '2'.code.toByte()
    private const val TYPE_DIR: Byte = '5'.code.toByte()
    private const val TYPE_PAX_EXT: Byte = 'x'.code.toByte()
    private const val TYPE_PAX_GLOBAL: Byte = 'g'.code.toByte()
    private const val TYPE_GNU_LONGNAME: Byte = 'L'.code.toByte()

    fun isLink(typeFlag: Byte): Boolean = typeFlag == TYPE_SYMLINK || typeFlag == TYPE_HARDLINK

    fun isDirectory(typeFlag: Byte): Boolean = typeFlag == TYPE_DIR

    fun isRegularFile(typeFlag: Byte): Boolean = typeFlag == TYPE_FILE || typeFlag == TYPE_ALT_FILE

    fun readTarGz(
        gzipBytes: ByteArray,
        maxEntries: Int = MAX_TAR_ENTRIES,
        maxTotalBytes: Long = MAX_TAR_TOTAL_BYTES,
    ): List<TarArchiveEntry> {
        val entries = mutableListOf<TarArchiveEntry>()
        var totalDecompressedBytes = 0L
        GZIPInputStream(ByteArrayInputStream(gzipBytes)).use { gzip ->
            val header = ByteArray(TAR_BLOCK_SIZE)
            var nextPathOverride: String? = null
            var headerCount = 0
            while (true) {
                if (readFully(gzip, header) < TAR_BLOCK_SIZE) throw IOException("Incomplete archive")
                if (header.all { it == 0.toByte() }) {
                    if (nextPathOverride != null) throw IOException("Dangling archive path")
                    var trailing = 0
                    while (true) {
                        val read = readFully(gzip, header)
                        if (read == 0) break
                        if (read != TAR_BLOCK_SIZE || header.any { it != 0.toByte() }) throw IOException("Invalid archive tail")
                        trailing++
                        if (trailing > 2048) throw IOException("Excessive archive padding")
                    }
                    if (trailing == 0) throw IOException("Incomplete archive footer")
                    break
                }
                if (++headerCount > maxEntries * 3) throw IOException("Excessive archive metadata")
                val checksum = parseOctalLong(header, 148, 8)
                val actual = header.indices.sumOf { if (it in 148..155) 32L else (header[it].toInt() and 255).toLong() }
                if (checksum != actual) throw IOException("Invalid archive checksum")
                val name = if (nextPathOverride == null) readCString(header, 0, 100) else ""
                val prefix = readCString(header, 345, 155)
                val rawPath =
                    nextPathOverride ?: if (prefix.isNotEmpty()) "$prefix/$name" else name
                nextPathOverride = null
                val size = parseOctalLong(header, 124, 12)
                if (size < 0 || size > MAX_TAR_ENTRY_BYTES) {
                    throw IOException("Tar entry exceeds size limit: $rawPath")
                }
                totalDecompressedBytes += size
                if (totalDecompressedBytes > maxTotalBytes) {
                    throw IOException("Tar archive exceeds decompressed byte limit ($maxTotalBytes bytes)")
                }
                val typeFlag = header[156]
                val payload = ByteArray(size.toInt())
                if (size > 0 && readFully(gzip, payload) < size) {
                    throw IOException("Truncated tar payload for $rawPath")
                }
                val pad = ((TAR_BLOCK_SIZE - (size % TAR_BLOCK_SIZE)) % TAR_BLOCK_SIZE).toInt()
                if (pad > 0) {
                    val skipBuf = ByteArray(pad)
                    if (readFully(gzip, skipBuf) < pad) throw IOException("Incomplete archive padding")
                }
                when (typeFlag) {
                    TYPE_GNU_LONGNAME -> {
                        if (size !in 2..4097 || payload.last() != 0.toByte()) throw IOException("Invalid archive path")
                        nextPathOverride = payload.decodeToString(0, payload.lastIndex, throwOnInvalidSequence = true)
                    }
                    TYPE_PAX_EXT -> nextPathOverride = parsePaxPath(payload)
                    TYPE_PAX_GLOBAL -> throw IOException("Unsupported global metadata")
                    else -> {
                        if (entries.size >= maxEntries) {
                            throw IOException("Tar archive exceeds entry count limit ($maxEntries)")
                        }
                        entries.add(TarArchiveEntry(path = rawPath, typeFlag = typeFlag, bytes = payload))
                    }
                }
            }
        }
        return entries
    }

    fun writeTarGz(entries: List<TarArchiveEntry>): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { gzip ->
            for (entry in entries) {
                val pathBytes = entry.path.encodeToByteArray()
                if (pathBytes.size > 100) {
                    writeHeader(gzip, "././@LongLink", pathBytes.size.toLong() + 1L, TYPE_GNU_LONGNAME)
                    val longPayload = pathBytes + byteArrayOf(0)
                    gzip.write(longPayload)
                    writePadding(gzip, longPayload.size.toLong())
                }
                val isDir = isDirectory(entry.typeFlag)
                val payload = if (isDir) ByteArray(0) else entry.bytes
                writeHeader(gzip, entry.path.take(100), payload.size.toLong(), entry.typeFlag)
                if (payload.isNotEmpty()) {
                    gzip.write(payload)
                    writePadding(gzip, payload.size.toLong())
                }
            }
            gzip.write(ByteArray(TAR_BLOCK_SIZE * 2))
        }
        return out.toByteArray()
    }

    private fun writeHeader(
        out: GZIPOutputStream,
        name: String,
        size: Long,
        typeFlag: Byte,
    ) {
        val header = ByteArray(TAR_BLOCK_SIZE)
        writeAscii(header, 0, 100, name)
        writeOctal(header, 100, 8, if (typeFlag == TYPE_DIR) 0x1EDL else 0x1A4L) // 0755 or 0644
        writeOctal(header, 108, 8, 0L)
        writeOctal(header, 116, 8, 0L)
        writeOctal(header, 124, 12, size)
        writeOctal(header, 136, 12, System.currentTimeMillis() / 1000L)
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        header[156] = typeFlag
        writeAscii(header, 257, 6, "ustar\u0000")
        writeAscii(header, 263, 2, "00")
        var checksum = 0
        for (b in header) checksum += (b.toInt() and 0xFF)
        writeOctal(header, 148, 8, checksum.toLong())
        out.write(header)
    }

    private fun writePadding(
        out: GZIPOutputStream,
        size: Long,
    ) {
        val rem = (size % TAR_BLOCK_SIZE).toInt()
        if (rem != 0) out.write(ByteArray(TAR_BLOCK_SIZE - rem))
    }

    private fun writeAscii(
        buf: ByteArray,
        offset: Int,
        len: Int,
        value: String,
    ) {
        val bytes = value.encodeToByteArray()
        val count = minOf(bytes.size, len)
        bytes.copyInto(buf, destinationOffset = offset, startIndex = 0, endIndex = count)
    }

    private fun writeOctal(
        buf: ByteArray,
        offset: Int,
        len: Int,
        value: Long,
    ) {
        val octal = value.toString(8).padStart(len - 1, '0').takeLast(len - 1)
        writeAscii(buf, offset, len - 1, octal)
        buf[offset + len - 1] = 0
    }

    private fun readFully(
        input: GZIPInputStream,
        target: ByteArray,
    ): Int {
        var total = 0
        while (total < target.size) {
            val n = input.read(target, total, target.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun readCString(
        buf: ByteArray,
        offset: Int,
        length: Int,
    ): String {
        var end = offset
        val limit = minOf(offset + length, buf.size)
        while (end < limit && buf[end] != 0.toByte()) end++
        return buf.decodeToString(offset, end, throwOnInvalidSequence = true)
    }

    private fun parseOctalLong(
        buf: ByteArray,
        offset: Int,
        length: Int,
    ): Long {
        val text = readCString(buf, offset, length).trim()
        if (text.isEmpty()) return 0L
        return text.toLongOrNull(8) ?: throw IOException("Invalid tar octal field")
    }

    private fun parsePaxPath(bytes: ByteArray): String? {
        if (bytes.size !in 1..65536) throw IOException("Invalid metadata")
        var position = 0
        var path: String? = null
        while (position < bytes.size) {
            val space =
                (position until minOf(position + 8, bytes.size)).firstOrNull { bytes[it] == ' '.code.toByte() }
                    ?: throw IOException("Invalid metadata length")
            val length = bytes.decodeToString(position, space).toIntOrNull() ?: throw IOException("Invalid metadata length")
            val end = position + length
            if (end <= space + 2 || end > bytes.size || bytes[end - 1] != '\n'.code.toByte()) throw IOException("Invalid metadata length")
            val row = bytes.decodeToString(space + 1, end - 1, throwOnInvalidSequence = true)
            when (row.substringBefore('=')) {
                "path" -> {
                    if (path != null || '=' !in row) throw IOException("Duplicate metadata path")
                    path = row.substringAfter('=')
                }
                "mtime", "atime", "ctime", "uid", "gid", "uname", "gname" -> Unit
                else -> throw IOException("Unsupported archive metadata")
            }
            position = end
        }
        return path
    }
}

internal fun parseSemverTriple(version: String): Triple<Int, Int, Int>? {
    val clean =
        version
            .trim()
            .removePrefix("v")
            .substringBefore('-')
            .substringBefore('+')
    if (clean.isEmpty()) return null
    val parts = clean.split('.')
    if (parts.isEmpty() || parts.size > 3) return null
    val nums = parts.map { it.toIntOrNull() ?: return null }
    return Triple(nums.getOrElse(0) { 0 }, nums.getOrElse(1) { 0 }, nums.getOrElse(2) { 0 })
}

internal fun compareSemver(
    a: Triple<Int, Int, Int>,
    b: Triple<Int, Int, Int>,
): Int =
    when {
        a.first != b.first -> a.first.compareTo(b.first)
        a.second != b.second -> a.second.compareTo(b.second)
        else -> a.third.compareTo(b.third)
    }

internal fun checkHermesVersionRequirement(
    spec: String,
    currentVersion: String,
): VersionCheckResult {
    val trimmed = spec.trim()
    if (trimmed.isEmpty()) {
        return VersionCheckResult(compatible = true, requiredSpec = "", currentVersion = currentVersion)
    }
    val match = versionOpRegex.matchEntire(trimmed)
    val op = match?.groupValues?.get(1) ?: ">="
    val targetRaw = match?.groupValues?.get(2) ?: trimmed
    val current = parseSemverTriple(currentVersion)
    val target = parseSemverTriple(targetRaw)
    if (current == null || target == null) {
        return VersionCheckResult(
            compatible = false,
            requiredSpec = trimmed,
            currentVersion = currentVersion,
            message = "无法解析版本约束：$trimmed（当前版本 $currentVersion）",
        )
    }
    val cmp = compareSemver(current, target)
    val ok =
        when (op) {
            ">=" -> cmp >= 0
            "<=" -> cmp <= 0
            "==" -> cmp == 0
            "!=" -> cmp != 0
            ">" -> cmp > 0
            "<" -> cmp < 0
            else -> false
        }
    return VersionCheckResult(
        compatible = ok,
        requiredSpec = trimmed,
        currentVersion = currentVersion,
        message = if (ok) null else "此分发包需要 Hermes $op$targetRaw，当前版本为 $currentVersion",
    )
}

/** Parses upstream `distribution.yaml` (`hermes_cli/profile_distribution.py::DistributionManifest`). */
internal fun renderDistributionYaml(manifest: DistributionManifest): String {
    manifest.validateMobileManifest()

    fun quote(value: String): String {
        val needsQuote =
            value.isEmpty() ||
                value.any { it in ":#{}[]&*!|>'\"%@`\n\r" } ||
                value.startsWith(" ") ||
                value.endsWith(" ")
        return if (needsQuote) "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\"" else value
    }

    return buildString {
        appendLine("name: ${quote(manifest.name)}")
        appendLine("version: ${quote(manifest.version.ifBlank { "0.1.0" })}")
        if (manifest.description.isNotBlank()) appendLine("description: ${quote(manifest.description)}")
        if (manifest.hermesRequires.isNotBlank()) appendLine("hermes_requires: ${quote(manifest.hermesRequires)}")
        if (manifest.author.isNotBlank()) appendLine("author: ${quote(manifest.author)}")
        if (manifest.license.isNotBlank()) appendLine("license: ${quote(manifest.license)}")
        if (manifest.envRequires.isNotEmpty()) {
            appendLine("env_requires:")
            for (req in manifest.envRequires) {
                appendLine("  - name: ${quote(req.name)}")
                if (req.description.isNotBlank()) appendLine("    description: ${quote(req.description)}")
                if (!req.required) appendLine("    required: false")
                if (req.defaultValue != null) appendLine("    default: ${quote(req.defaultValue)}")
            }
        }
        if (manifest.distributionOwned.isNotEmpty()) {
            appendLine("distribution_owned:")
            for (owned in manifest.distributionOwned) {
                appendLine("  - ${quote(owned)}")
            }
        }
        if (manifest.source.isNotBlank()) appendLine("source: ${quote(manifest.source)}")
        if (manifest.installedAt.isNotBlank()) appendLine("installed_at: ${quote(manifest.installedAt)}")
    }
}

internal fun renderDistributionEnvTemplate(manifest: DistributionManifest): String =
    buildString {
        appendLine("# Environment variables required by this Hermes distribution.")
        appendLine("# Copy to `.env` and fill in your own values before running.")
        appendLine()
        for (req in manifest.envRequires) {
            if (req.description.isNotBlank()) appendLine("# ${req.description}")
            val defaultVal = req.defaultValue ?: ""
            if (req.required) {
                appendLine("# (required)")
                appendLine("${req.name}=$defaultVal")
            } else {
                appendLine("# (optional)")
                appendLine("# ${req.name}=$defaultVal")
            }
            appendLine()
        }
    }.trimEnd() + "\n"

internal fun parseDesktopOverlayJson(raw: JSONObject?): DesktopAppearanceOverlay? {
    if (raw == null) return null
    return DesktopAppearanceOverlay(
        theme = (raw.opt("theme") as? String)?.trim()?.takeIf(String::isNotEmpty),
        accentColor = normalizeAgentAccentColor(raw.opt("accent_color") as? String ?: raw.opt("accentColor") as? String),
        layout = (raw.opt("layout") as? String)?.trim()?.takeIf(String::isNotEmpty),
        avatarEmoji = (raw.opt("avatar_emoji") as? String)?.trim()?.takeIf(String::isNotEmpty),
        extraJson = raw.toString(),
    )
}

internal fun scrubProfileArchive(
    tarGzBytes: ByteArray,
    selection: AgentExportSelection,
    extraRootFiles: Map<String, String> = emptyMap(),
    fallbackRootName: String = "agent",
): ScrubbedArchiveResult {
    val rawEntries = TarGzCodec.readTarGz(tarGzBytes)
    val included = mutableListOf<String>()
    val excluded = mutableListOf<String>()
    val scrubbed = mutableListOf<String>()
    var secretsCount = 0
    val outputEntries = mutableListOf<TarArchiveEntry>()

    // Only recognize a shared root container directory when every normalized entry lives under one
    // common top-level directory (never treat a flat root file like `SOUL.md` as a root prefix).
    val normalizedAll =
        rawEntries.mapNotNull { entry ->
            if (TarGzCodec.isLink(entry.typeFlag)) {
                null
            } else {
                normalizeTarPath(entry.path)?.let { it to entry }
            }
        }
    val hasFlatRootFile =
        normalizedAll.any { (clean, entry) ->
            val segs = clean.split('/').filter(String::isNotEmpty)
            segs.size == 1 && !TarGzCodec.isDirectory(entry.typeFlag)
        }
    val distinctFirstSegments =
        normalizedAll
            .mapNotNull { (clean, _) -> clean.split('/').firstOrNull(String::isNotEmpty) }
            .distinct()
    val detectedRootPrefix: String? =
        if (!hasFlatRootFile && distinctFirstSegments.size == 1) distinctFirstSegments.single() else null
    val outputRoot = detectedRootPrefix ?: fallbackRootName.trim().takeIf { nativeProfileName.matches(it) } ?: "agent"

    for (entry in rawEntries) {
        val clean = normalizeTarPath(entry.path)
        if (clean == null) {
            excluded.add(entry.path)
            continue
        }
        if (!TarGzCodec.isRegularFile(entry.typeFlag) && !TarGzCodec.isDirectory(entry.typeFlag)) {
            excluded.add(clean)
            continue
        }
        val segments = clean.split('/').filter(String::isNotEmpty)
        if (segments.isEmpty()) continue
        val relativeParts =
            if (detectedRootPrefix != null) {
                if (segments.size == 1 && TarGzCodec.isDirectory(entry.typeFlag)) {
                    outputEntries.add(entry.copy(path = "$outputRoot/"))
                    continue
                }
                segments.drop(1)
            } else {
                segments
            }
        if (relativeParts.isEmpty()) continue
        val relPath = relativeParts.joinToString("/")
        if (!AgentExportScrubber.isAllowedBySelection(relativeParts, selection)) {
            excluded.add(relPath)
            continue
        }
        val normalizedOutPath = "$outputRoot/$relPath"
        if (TarGzCodec.isDirectory(entry.typeFlag)) {
            outputEntries.add(entry.copy(path = normalizedOutPath.trimEnd('/') + "/"))
            continue
        }
        var finalBytes = entry.bytes
        if (TarGzCodec.isRegularFile(entry.typeFlag) && AgentExportScrubber.shouldScrubFile(relPath)) {
            val decoded =
                try {
                    Charsets.UTF_8
                        .newDecoder()
                        .decode(ByteBuffer.wrap(entry.bytes))
                        .toString()
                } catch (_: CharacterCodingException) {
                    null
                }
            if (decoded == null) {
                excluded.add(relPath)
                continue
            } else {
                val sectionFiltered =
                    when {
                        isConfigYamlPath(relPath) && !selection.includeMcp ->
                            stripYamlTopLevelSection(decoded, "mcp_servers")
                        isConfigYamlPath(relPath) && selection.excludedMcpServers.isNotEmpty() ->
                            stripYamlSubSectionEntries(decoded, "mcp_servers", selection.excludedMcpServers)
                        relPath.equals("mcp.json", ignoreCase = true) &&
                            selection.includeMcp &&
                            selection.excludedMcpServers.isNotEmpty() ->
                            stripMcpJsonServers(decoded, selection.excludedMcpServers)
                        else -> decoded
                    }
                val (cleanText, count) = AgentExportScrubber.redactSecretsText(sectionFiltered)
                if (count > 0 || cleanText != decoded) {
                    finalBytes = cleanText.encodeToByteArray()
                    scrubbed.add(relPath)
                    secretsCount += count
                }
            }
        }
        included.add(relPath)
        outputEntries.add(entry.copy(path = normalizedOutPath, bytes = finalBytes))
    }

    for ((fileName, rawContent) in extraRootFiles) {
        val safeName = fileName.trim().trimStart('/')
        if (safeName.isEmpty() || ".." in safeName || '/' in safeName) continue
        if (AgentExportScrubber.isMandatorySecretOrRuntimePath(listOf(safeName))) continue
        val (cleanText, count) = AgentExportScrubber.redactSecretsText(rawContent)
        if (count > 0) {
            scrubbed.add(safeName)
            secretsCount += count
        }
        val fullPath = "$outputRoot/$safeName"
        outputEntries.removeAll { it.path == fullPath }
        outputEntries.add(TarArchiveEntry(fullPath, '0'.code.toByte(), cleanText.encodeToByteArray()))
        if (safeName !in included) included.add(safeName)
    }

    return ScrubbedArchiveResult(
        archiveBytes = TarGzCodec.writeTarGz(outputEntries),
        report = ScrubReport(included, excluded, scrubbed, secretsCount),
    )
}

internal fun inspectTarGzForImport(
    tarGzBytes: ByteArray,
    existingProfiles: Set<String>,
    targetNameOverride: String? = null,
    currentHermesVersion: String = "",
    availableEnvKeys: Set<String> = emptySet(),
): AgentImportPreview {
    val entries = TarGzCodec.readTarGz(tarGzBytes)
    val unsafePaths = mutableListOf<String>()
    var symlinkFound = false
    val containerRoots = LinkedHashSet<String>()
    var hasFlatRootFiles = false
    val parsedEntries = mutableListOf<Pair<List<String>, TarArchiveEntry>>()
    val normalizedPaths = mutableSetOf<String>()
    val regularFiles = mutableSetOf<String>()
    val parents = mutableSetOf<String>()

    for (entry in entries) {
        if (TarGzCodec.isLink(entry.typeFlag)) {
            symlinkFound = true
            continue
        }
        val normalized = normalizeTarPath(entry.path)
        if (normalized == null ||
            !normalizedPaths.add(normalized.lowercase()) ||
            (!TarGzCodec.isRegularFile(entry.typeFlag) && !TarGzCodec.isDirectory(entry.typeFlag)) ||
            (TarGzCodec.isDirectory(entry.typeFlag) && entry.bytes.isNotEmpty())
        ) {
            unsafePaths.add(entry.path)
            continue
        }
        val parts = normalized.split('/').filter(String::isNotEmpty)
        if (parts.isEmpty()) continue
        val folded = normalized.lowercase()
        for (index in 1 until parts.size) parents.add(parts.take(index).joinToString("/").lowercase())
        if (TarGzCodec.isRegularFile(entry.typeFlag)) regularFiles.add(folded)
        if (parts.size == 1 && !TarGzCodec.isDirectory(entry.typeFlag)) {
            hasFlatRootFiles = true
        } else {
            containerRoots.add(parts.first())
        }
        parsedEntries.add(parts to entry)
    }

    val singleContainerRoot = !hasFlatRootFiles && containerRoots.size == 1
    unsafePaths.addAll(regularFiles.intersect(parents))
    val multiRootRejected = !singleContainerRoot
    val included = mutableListOf<String>()
    val blocked = mutableListOf<String>()
    if (symlinkFound) {
        entries.filter { TarGzCodec.isLink(it.typeFlag) }.forEach { blocked.add(it.path) }
    }
    var manifestText: String? = null
    var desktopText: String? = null
    var hasPersonalMemory = false
    var hasUserProfile = false
    var hasSessions = false
    var hasCron = false

    for ((parts, entry) in parsedEntries) {
        val relParts =
            if (singleContainerRoot) {
                if (parts.size == 1) continue
                parts.drop(1)
            } else {
                parts
            }
        if (relParts.isEmpty()) continue
        val relPath = relParts.joinToString("/")
        if (AgentExportScrubber.isMandatorySecretOrRuntimePath(relParts)) {
            blocked.add(relPath)
            continue
        }
        if (TarGzCodec.isDirectory(entry.typeFlag)) continue
        included.add(relPath)
        when {
            relPath == DISTRIBUTION_MANIFEST_FILENAME -> manifestText = entry.bytes.decodeToString(throwOnInvalidSequence = true)
            relPath == DESKTOP_OVERLAY_FILENAME -> desktopText = entry.bytes.decodeToString()
            relPath.equals("memories/MEMORY.md", ignoreCase = true) || relPath == "MEMORY.md" -> hasPersonalMemory = true
            relPath.equals("memories/USER.md", ignoreCase = true) || relPath == "USER.md" -> hasUserProfile = true
            relParts.first() == "sessions" -> hasSessions = true
            relPath == "cron/jobs.json" -> hasCron = true
        }
    }

    val manifest = manifestText?.let(::parseDistributionYaml)
    val desktopOverlay =
        desktopText?.let { raw ->
            runCatching { parseDesktopOverlayJson(StrictJsonReader(raw).read() as? JSONObject) }.getOrNull()
        }
    val inferredName = manifest?.name ?: containerRoots.firstOrNull().orEmpty()
    val targetName = (targetNameOverride?.trim()?.takeIf(String::isNotEmpty) ?: inferredName).lowercase()
    val reservedRejected = targetName == "default" || targetName in setOf("current", "all") || !nativeProfileName.matches(targetName)
    val versionCheck = checkHermesVersionRequirement(manifest?.hermesRequires.orEmpty(), currentHermesVersion)
    val envDeps =
        manifest?.envRequires.orEmpty().map { req ->
            EnvDependencyStatus(req, satisfied = req.name in availableEnvKeys || req.defaultValue != null)
        }
    val warnings =
        buildList {
            if (multiRootRejected) {
                add("归档包含多个顶层目录或混杂根级文件（${containerRoots.joinToString(", ")}），官方要求单一顶层目录")
            }
            if (symlinkFound) add("检测到符号链接或硬链接，已按安全策略拒绝导入")
            if (unsafePaths.isNotEmpty()) add("检测到不安全路径（绝对路径或路径穿越），已拒绝导入")
            if (reservedRejected) add("不能导入为保留或无效名称「$targetName」（禁止覆盖 default）")
            if (targetName in existingProfiles) add("同名 Bot 已存在。请更换导入名称。")
            if (blocked.isNotEmpty()) add("已自动拦截 ${blocked.size} 项敏感或运行态文件（如 auth.json / .env / 数据库）")
            if (hasCron) add("包含定时任务。导入后可能运行，请先核对内容。")
            if (hasPersonalMemory || hasUserProfile || hasSessions) add("该归档包含个人数据（记忆/画像/会话），导入前请确认来源可信")
            if (!versionCheck.compatible) versionCheck.message?.let(::add)
        }
    return AgentImportPreview(
        format = if (manifest != null) AgentExportFormat.DISTRIBUTION_YAML_BUNDLE else AgentExportFormat.PROFILE_ARCHIVE_TAR_GZ,
        inferredName = inferredName,
        targetName = targetName,
        nameConflict = targetName in existingProfiles,
        reservedNameRejected = reservedRejected,
        symlinkRejected = symlinkFound,
        multiRootRejected = multiRootRejected,
        unsafePathsRejected = unsafePaths,
        manifest = manifest,
        desktopOverlay = desktopOverlay,
        containsPersonalMemory = hasPersonalMemory,
        containsUserProfile = hasUserProfile,
        containsSessions = hasSessions,
        containsCronJobs = hasCron,
        includedEntries = included,
        scrubbedOrBlockedEntries = blocked,
        versionCheck = versionCheck,
        envDependencies = envDeps,
        warnings = warnings,
    )
}

internal fun inspectDistributionYamlForImport(
    yamlText: String,
    bundledFiles: Map<String, String> = emptyMap(),
    existingProfiles: Set<String>,
    targetNameOverride: String? = null,
    currentHermesVersion: String = "",
    availableEnvKeys: Set<String> = emptySet(),
): AgentImportPreview {
    val manifest = parseDistributionYaml(yamlText)
    val targetName = (targetNameOverride?.trim()?.takeIf(String::isNotEmpty) ?: manifest.name).lowercase()
    val reservedRejected = targetName == "default" || targetName in setOf("current", "all") || !nativeProfileName.matches(targetName)
    val versionCheck = checkHermesVersionRequirement(manifest.hermesRequires, currentHermesVersion)
    val envDeps =
        manifest.envRequires.map { req ->
            EnvDependencyStatus(req, satisfied = req.name in availableEnvKeys || req.defaultValue != null)
        }
    val included = mutableListOf(DISTRIBUTION_MANIFEST_FILENAME)
    val blocked = mutableListOf<String>()
    val unsafePaths = mutableListOf<String>()
    var desktopOverlay: DesktopAppearanceOverlay? = null
    var hasCron = false
    for ((rawPath, content) in bundledFiles) {
        val clean = normalizeTarPath(rawPath)
        if (clean == null) {
            unsafePaths.add(rawPath)
            continue
        }
        val parts = clean.split('/').filter(String::isNotEmpty)
        if (AgentExportScrubber.isMandatorySecretOrRuntimePath(parts) || parts.firstOrNull() in PERSONAL_DATA_ROOT_NAMES) {
            blocked.add(clean)
            continue
        }
        if (clean !in included) included.add(clean)
        if (clean == DESKTOP_OVERLAY_FILENAME) {
            desktopOverlay = runCatching { parseDesktopOverlayJson(StrictJsonReader(content).read() as? JSONObject) }.getOrNull()
        }
        if (clean == "cron/jobs.json") hasCron = true
    }
    val warnings =
        buildList {
            if (reservedRejected) add("不能导入为保留或无效名称「$targetName」（禁止覆盖 default）")
            if (targetName in existingProfiles) add("此名称已被使用。请选择其他 Bot ID。")
            if (unsafePaths.isNotEmpty()) add("检测到不安全路径，已拒绝导入")
            if (blocked.isNotEmpty()) add("分发包规范已拦截 ${blocked.size} 项私密或个人目录文件")
            if (hasCron) add("包含定时任务。导入后可能运行，请先核对内容。")
            if (!versionCheck.compatible) versionCheck.message?.let(::add)
        }
    return AgentImportPreview(
        format = AgentExportFormat.DISTRIBUTION_YAML_BUNDLE,
        inferredName = manifest.name,
        targetName = targetName,
        nameConflict = targetName in existingProfiles,
        reservedNameRejected = reservedRejected,
        symlinkRejected = false,
        unsafePathsRejected = unsafePaths,
        manifest = manifest,
        desktopOverlay = desktopOverlay,
        containsPersonalMemory = false,
        containsUserProfile = false,
        containsSessions = false,
        containsCronJobs = hasCron,
        includedEntries = included,
        scrubbedOrBlockedEntries = blocked,
        versionCheck = versionCheck,
        envDependencies = envDeps,
        warnings = warnings,
    )
}

internal fun normalizeTarPath(raw: String): String? {
    if (raw.length !in 1..4096 ||
        raw.count { it == '/' } > 64 ||
        raw.any { it.isISOControl() || it.category == CharCategory.FORMAT } ||
        '\\' in raw
    ) {
        return null
    }
    val trimmed = raw.trimEnd('/')
    if (trimmed.isEmpty() || trimmed.startsWith('/') || trimmed != trimmed.trim()) return null
    if (Regex("^[A-Za-z]:").containsMatchIn(trimmed)) return null
    val parts = trimmed.split('/')
    val clean = mutableListOf<String>()
    for (part in parts) {
        when (part) {
            "", ".", ".." -> return null
            else -> {
                if (part.endsWith('.') || part != part.trim() || ':' in part) return null
                clean.add(part)
            }
        }
    }
    return clean.joinToString("/").takeIf(String::isNotEmpty)
}

internal fun interface AgentRosterReader {
    suspend fun read(
        fetch: suspend () -> AgentProfileListSnapshot,
        verify: () -> Unit,
    ): AgentProfileListSnapshot
}

/**
 * Full REST client for Hermes `v1.0.8` Agent Lifecycle (`/api/profiles/{name}`) and Official Distribution
 * Export/Import (`.tar.gz` Profile Archive + `distribution.yaml` shareable bundle).
 */
internal class AgentDistributionClient(
    private val origin: HttpUrl,
    client: OkHttpClient,
    private val rosterReader: AgentRosterReader? = null,
    private val beforeWrite: () -> Unit = {},
) {
    init {
        val loopback = origin.host in setOf("127.0.0.1", "localhost", "::1")
        require((origin.isHttps || loopback) && origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
        require(origin.username.isEmpty() && origin.password.isEmpty())
    }

    private val http =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()

    val serverLabel: String get() = origin.toString().trimEnd('/')

    /** Reuse the authenticated transport, including service observations, for one original profile grant. */
    fun guarded(allowed: DeliveryPermission): AgentDistributionClient =
        AgentDistributionClient(origin, http, rosterReader) {
            beforeWrite()
            if (!allowed()) throw AgentArchiveProblem(CHANGED_ROUTE_OWNER)
        }

    internal fun observing(reader: AgentRosterReader) = AgentDistributionClient(origin, http, reader, beforeWrite)

    private suspend fun checkOwner() {
        currentCoroutineContext().ensureActive()
        beforeWrite()
    }

    private fun requireProfileName(name: String): String {
        val clean = name.trim()
        if (!nativeProfileName.matches(clean)) {
            throw ApiException("无效的 Agent ID：$clean", 400)
        }
        return clean
    }

    private fun profileUrl(
        name: String,
        vararg suffix: String,
    ): HttpUrl {
        val clean = requireProfileName(name)
        val builder =
            requireNotNull(origin.resolve("/api/profiles"))
                .newBuilder()
                .addPathSegment(clean)
        for (segment in suffix) {
            builder.addPathSegment(segment)
        }
        return builder.build()
    }

    suspend fun listProfiles(): AgentProfileListSnapshot =
        rosterReader?.read(::fetchProfiles, beforeWrite) ?: fetchProfiles().also { checkOwner() }

    private suspend fun fetchProfiles(): AgentProfileListSnapshot {
        val url = requireNotNull(origin.resolve("/api/profiles"))
        // The account must see an authoritative removal even if this page lost its
        // own grant while waiting. The reader rechecks the caller before returning.
        val json =
            executeJson(url, method = "GET", roster = true) as? JSONObject
                ?: throw ApiException("Agent 列表格式无效", 502)
        val rows = json.optJSONArray("profiles") ?: throw ApiException("无法核对 Bot 列表", 502)
        val profiles =
            buildList {
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: throw ApiException("无法核对 Bot 列表", 502)
                    val name =
                        (row.opt("name") as? String)?.takeIf(nativeProfileName::matches)
                            ?: throw ApiException("无法核对 Bot 身份", 502)
                    val uiMeta = row.optJSONObject("ui_meta")
                    val botsMeta = uiMeta?.optJSONObject("hermes-bots")?.toString()
                    val displayName = (row.opt("display_name") as? String).orEmpty()
                    val botTitle = (row.opt("bot_title") as? String).orEmpty()
                    add(
                        AgentProfileEntry(
                            name = name,
                            isDefault = row.optBoolean("is_default", name == "default"),
                            model = (row.opt("model") as? String)?.takeIf(String::isNotBlank),
                            provider = (row.opt("provider") as? String)?.takeIf(String::isNotBlank),
                            hasEnv = row.optBoolean("has_env", false),
                            skillCount = row.optInt("skill_count", 0).coerceAtLeast(0),
                            gatewayRunning = row.optBoolean("gateway_running", false),
                            description = (row.opt("description") as? String).orEmpty(),
                            descriptionAuto = row.optBoolean("description_auto", false),
                            displayName = displayName,
                            botTitle = botTitle,
                            uiPreferences = parseBotUiPreferencesJson(botsMeta, fallbackTitle = botTitle),
                            distributionName = (row.opt("distribution_name") as? String)?.takeIf(String::isNotBlank),
                            distributionVersion = (row.opt("distribution_version") as? String)?.takeIf(String::isNotBlank),
                            distributionSource = (row.opt("distribution_source") as? String)?.takeIf(String::isNotBlank),
                            hasAlias = row.optBoolean("has_alias", false),
                        ),
                    )
                }
            }
        if (profiles.distinctBy { it.name }.size != profiles.size) throw ApiException("Bot 列表不明确", 502)
        val unfinishedArr = json.optJSONArray("unfinished_deletes") ?: JSONArray()
        val unfinished =
            buildList {
                for (i in 0 until unfinishedArr.length()) {
                    val row = unfinishedArr.optJSONObject(i) ?: continue
                    val name = (row.opt("name") as? String)?.trim()?.takeIf(String::isNotEmpty) ?: continue
                    val message = sanitizeFreeTextHostPaths((row.opt("message") as? String).orEmpty())
                    add(UnfinishedProfileDelete(name = name, message = message))
                }
            }
        return AgentProfileListSnapshot(profiles = profiles, unfinishedDeletes = unfinished)
    }

    suspend fun getActiveProfile(): ProfileActiveState {
        val url = requireNotNull(origin.resolve("/api/profiles/active"))
        val json = executeJson(url, method = "GET") as? JSONObject ?: throw ApiException("活跃 Agent 状态格式无效", 502)
        return ProfileActiveState(
            active = (json.opt("active") as? String)?.takeIf(String::isNotBlank) ?: "default",
            current = (json.opt("current") as? String)?.takeIf(String::isNotBlank) ?: "default",
        )
    }

    suspend fun setActiveProfile(name: String): String {
        val clean = requireProfileName(name)
        val url = requireNotNull(origin.resolve("/api/profiles/active"))
        val json = executeJson(url, method = "POST", body = JSONObject().put("name", clean)) as? JSONObject
        return (json?.opt("active") as? String)?.takeIf(String::isNotBlank) ?: clean
    }

    suspend fun renameProfile(
        name: String,
        newName: String,
        submission: BotIdentitySubmission? = null,
    ): ProfileRenameResult {
        val cleanName = requireProfileName(name)
        val cleanNew = newName.trim()
        if (cleanNew.isEmpty()) throw ApiException("请输入新的名称", 400)
        if (cleanName != "default" &&
            (
                !nativeProfileName.matches(cleanNew.lowercase()) ||
                    cleanNew.lowercase() in setOf("default", "all", "current", cleanName)
            )
        ) {
            throw ApiException("新 ID 需为 1-64 位小写字母、数字、连字符或下划线，以字母或数字开头", 400)
        }
        val json =
            executeJson(
                profileUrl(cleanName),
                method = "PATCH",
                body = JSONObject().put("new_name", cleanNew),
                submission = submission,
            ) as? JSONObject ?: throw ApiException("重命名回执无效", 502)
        val expected = if (cleanName == "default") "default" else cleanNew.lowercase()
        if (json.opt("ok") != true ||
            json.opt("name") != expected ||
            cleanName == "default" &&
            json.opt("display_name") != cleanNew
        ) {
            throw ApiException("重命名结果未确认", 502, maybeAccepted = true)
        }
        return ProfileRenameResult(
            name = expected,
            displayName = (json.opt("display_name") as? String)?.takeIf(String::isNotBlank),
        )
    }

    suspend fun deleteProfile(
        name: String,
        submission: BotIdentitySubmission? = null,
    ): ProfileDeleteResult {
        val clean = requireProfileName(name)
        if (clean == "default") throw ApiException("默认 Agent（default）不可删除", 400)
        val json =
            executeJson(profileUrl(clean), method = "DELETE", submission = submission) as? JSONObject
                ?: throw ApiException("删除回执无效", 502)
        if (json.opt("ok") != true) throw ApiException("删除结果未确认", 502, maybeAccepted = true)
        return ProfileDeleteResult(
            ok = true,
            identitySettled = json.opt("identity_settled") != false,
            settlementPending = json.opt("identity_settled") == false || json.opt("settlement_pending") == true,
            retryCommand = (json.opt("retry_command") as? String)?.takeIf(String::isNotBlank),
        )
    }

    suspend fun getSoul(name: String): ProfileSoulDocument {
        val json = executeJson(profileUrl(name, "soul"), method = "GET") as? JSONObject ?: throw ApiException("无法读取 SOUL.md", 502)
        return ProfileSoulDocument(
            content = (json.opt("content") as? String).orEmpty(),
            exists = json.optBoolean("exists", false),
        )
    }

    suspend fun updateSoul(
        name: String,
        content: String,
    ) {
        val json =
            executeJson(
                profileUrl(name, "soul"),
                method = "PUT",
                body = JSONObject().put("content", content),
            ) as? JSONObject
        if (json?.opt("ok") != true) throw ApiException("保存 SOUL.md 失败", 502)
    }

    suspend fun updateDescription(
        name: String,
        description: String,
    ): String {
        val json =
            executeJson(
                profileUrl(name, "description"),
                method = "PUT",
                body = JSONObject().put("description", description.trim()),
            ) as? JSONObject ?: throw ApiException("保存简介失败", 502)
        if (json.opt("ok") != true) throw ApiException("保存简介失败", 502)
        return (json.opt("description") as? String).orEmpty()
    }

    suspend fun updateModel(
        name: String,
        provider: String,
        model: String,
    ) {
        val cleanProvider = provider.trim()
        val cleanModel = model.trim()
        if (cleanProvider.isEmpty() || cleanModel.isEmpty()) {
            throw ApiException("请填写完整的服务商与模型名称", 400)
        }
        val json =
            executeJson(
                profileUrl(name, "model"),
                method = "PUT",
                body = JSONObject().put("provider", cleanProvider).put("model", cleanModel),
            ) as? JSONObject
        if (json?.opt("ok") != true) throw ApiException("保存默认模型失败", 502)
    }

    suspend fun describeAuto(
        name: String,
        overwrite: Boolean = false,
    ): ProfileDescribeAutoResult {
        val json =
            executeJson(
                profileUrl(name, "describe-auto"),
                method = "POST",
                body = JSONObject().put("overwrite", overwrite),
            ) as? JSONObject ?: throw ApiException("自动生成简介失败", 502)
        return ProfileDescribeAutoResult(
            ok = json.optBoolean("ok", false),
            reason = (json.opt("reason") as? String)?.takeIf(String::isNotBlank),
            description = (json.opt("description") as? String).orEmpty(),
            descriptionAuto = json.optBoolean("description_auto", false),
        )
    }

    suspend fun getDesktopOverlay(name: String): DesktopAppearanceOverlay? {
        val json = executeJson(profileUrl(name, "desktop-overlay"), method = "GET") as? JSONObject ?: return null
        if (!json.optBoolean("exists", false)) return null
        return parseDesktopOverlayJson(json.optJSONObject("desktop"))
    }

    /** Triggers server-side export (`POST /api/profiles/{name}/export`), returning sanitized archive path handle. */
    suspend fun exportProfileToServer(
        name: String,
        output: String = "",
        extraFiles: Map<String, String> = emptyMap(),
    ): String {
        val body = JSONObject()
        if (output.isNotBlank()) body.put("output", output.trim())
        if (extraFiles.isNotEmpty()) {
            val extras = JSONObject()
            for ((k, v) in extraFiles) {
                if (AgentExportScrubber.isMandatorySecretOrRuntimePath(listOf(k))) continue
                val (cleanText, _) = AgentExportScrubber.redactSecretsText(v)
                extras.put(k, cleanText)
            }
            body.put("extra_files", extras)
        }
        val json =
            executeJson(profileUrl(name, "export"), method = "POST", body = body) as? JSONObject
                ?: throw ApiException("导出回执格式无效", 502)
        if (json.opt("ok") != true) throw ApiException("导出 Agent 失败", 502)
        return (json.opt("archive") as? String)?.takeIf(String::isNotBlank) ?: throw ApiException("导出结果缺少归档路径", 502)
    }

    /**
     * Downloads official `.tar.gz` archive via `POST /api/profiles/{name}/export/download` and applies
     * client-side defense-in-depth secret scrubbing (`auth.json`/`.env`/`***`) + explicit personal-data filtering.
     */
    suspend fun downloadProfileArchive(
        name: String,
        selection: AgentExportSelection = AgentExportSelection(),
        desktopOverlay: DesktopAppearanceOverlay? = null,
        extraFiles: Map<String, String> = emptyMap(),
    ): ScrubbedArchiveResult {
        val requestExtras = LinkedHashMap<String, String>()
        if (selection.includeDesktopOverlay && desktopOverlay != null) {
            requestExtras[DESKTOP_OVERLAY_FILENAME] = desktopOverlay.toJsonString()
        }
        for ((k, v) in extraFiles) {
            if (!AgentExportScrubber.isMandatorySecretOrRuntimePath(listOf(k))) {
                requestExtras[k] = AgentExportScrubber.redactSecretsText(v).first
            }
        }
        val body = JSONObject()
        if (requestExtras.isNotEmpty()) {
            val extrasObj = JSONObject()
            requestExtras.forEach { (k, v) -> extrasObj.put(k, v) }
            body.put("extra_files", extrasObj)
        }
        val rawBytes = executeBinary(profileUrl(name, "export", "download"), body)
        val result =
            withContext(Dispatchers.Default) {
                scrubProfileArchive(rawBytes, selection, extraRootFiles = requestExtras, fallbackRootName = name)
            }
        checkOwner()
        return result
    }

    /**
     * Builds a shareable `distribution.yaml` bundle (strictly excluding personal memories/sessions
     * unless explicitly enabled in a `.tar.gz` archive; distribution bundle always enforces shareable scope).
     */
    suspend fun exportDistributionBundle(
        name: String,
        manifest: DistributionManifest,
        selection: AgentExportSelection = AgentExportSelection(format = AgentExportFormat.DISTRIBUTION_YAML_BUNDLE),
        desktopOverlay: DesktopAppearanceOverlay? = null,
    ): DistributionBundleExport {
        val shareableSelection =
            selection.copy(
                format = AgentExportFormat.DISTRIBUTION_YAML_BUNDLE,
                includePersonalMemory = false,
                includeUserProfile = false,
                includeSessions = false,
            )
        val manifestYaml = renderDistributionYaml(manifest)
        val envTemplate = renderDistributionEnvTemplate(manifest)
        val extras =
            buildMap {
                put(DISTRIBUTION_MANIFEST_FILENAME, manifestYaml)
                if (manifest.envRequires.isNotEmpty()) put(".env.template", envTemplate)
                if (shareableSelection.includeDesktopOverlay && desktopOverlay != null) {
                    put(DESKTOP_OVERLAY_FILENAME, desktopOverlay.toJsonString())
                }
            }
        val scrubbed = downloadProfileArchive(name, shareableSelection, desktopOverlay = desktopOverlay, extraFiles = extras)
        return DistributionBundleExport(
            manifestYaml = manifestYaml,
            envTemplate = envTemplate,
            desktopOverlayJson = desktopOverlay?.takeIf { shareableSelection.includeDesktopOverlay }?.toJsonString(),
            archiveBytes = scrubbed.archiveBytes,
            report = scrubbed.report,
        )
    }

    suspend fun hermesVersion(): String {
        val response = executeJson(requireNotNull(origin.resolve("/api/health")), "GET") as? JSONObject
        return (response?.opt("version") as? String)?.takeIf { parseSemverTriple(it) != null }.orEmpty()
    }

    suspend fun readAgentFile(
        profile: String,
        path: String,
    ): ByteArray {
        val clean = path.trim()
        if (clean.isBlank() ||
            clean.any(Char::isISOControl) ||
            clean.length > 4096 ||
            !(clean.endsWith(".tar.gz", true) || clean.endsWith(".tgz", true) || clean.endsWith(".yaml", true))
        ) {
            throw AgentArchiveProblem("请输入可访问的 .tar.gz 或 YAML 文件路径。")
        }
        val url =
            requireNotNull(origin.resolve("/api/fs/download"))
                .newBuilder()
                .addQueryParameter("profile", requireProfileName(profile))
                .addQueryParameter("path", clean)
                .build()
        return executeBinary(url, null)
    }

    suspend fun importReviewed(
        profile: String,
        plan: ReviewedAgentArchive,
        personal: Boolean,
        actions: Boolean,
        onUploaded: () -> Unit = {},
        onImporting: () -> Unit = {},
    ): PostImportVerification {
        val preview = plan.preview
        val name = preview.targetName
        checkOwner()
        if (!plan.ready || profile != plan.profile || !nativeProfileName.matches(name)) throw AgentArchiveProblem("请重新检查归档。")
        val fresh = listProfiles()
        if (fresh.profiles.none { it.name == profile } ||
            fresh.profiles.any { it.name == name } ||
            fresh.unfinishedDeletes.any { it.name == name }
        ) {
            throw AgentArchiveProblem("此名称不可用或来源 Bot 已变化。请刷新列表并更换名称。")
        }
        val spec = preview.manifest?.hermesRequires.orEmpty()
        if (spec.isNotEmpty() && !checkHermesVersionRequirement(spec, hermesVersion()).compatible) {
            throw AgentArchiveProblem("当前 Hermes 版本与清单要求不符。请重新检查。")
        }
        val contents = plan.consume(profile, personal, actions)
        val fileName = "bot-$name.tar.gz"
        val body =
            MultipartBody
                .Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", fileName, OneShotRequestBody(contents, "application/gzip".toMediaType()))
                .build()
        val url =
            requireNotNull(origin.resolve("/api/chat/file-upload"))
                .newBuilder()
                .addQueryParameter("profile", requireProfileName(profile))
                .build()
        val uploaded =
            executeJson(url, "POST", multipart = body) as? JSONObject
                ?: throw AgentArchiveProblem("未能确认上传。请检查服务器上的文件。")
        val path = acceptedAgentUpload(uploaded, profile, fileName, contents.size)
        checkOwner()
        onUploaded()
        checkOwner()
        onImporting()
        return importAndVerifyProfile(
            archivePath = path,
            overrideName = name,
            expectSoul = "SOUL.md" in preview.includedEntries,
            requiredEnvVars = preview.manifest?.envRequires.orEmpty(),
        )
    }

    suspend fun importProfileArchive(
        archivePath: String,
        overrideName: String? = null,
    ): ProfileImportOutcome {
        val cleanArchive = archivePath.trim()
        if (cleanArchive.isEmpty()) throw ApiException("请提供待导入的归档路径", 400)
        val cleanOverride = overrideName?.trim()?.takeIf(String::isNotEmpty)
        if (cleanOverride != null) {
            if (cleanOverride.equals("default", ignoreCase = true)) {
                throw ApiException("禁止导入并覆盖默认 Agent（default）", 400)
            }
            requireProfileName(cleanOverride.lowercase())
        }
        val body =
            JSONObject().put("archive", cleanArchive).apply {
                if (cleanOverride != null) put("name", cleanOverride.lowercase())
            }
        val url = requireNotNull(origin.resolve("/api/profiles/import"))
        val json = executeJson(url, method = "POST", body = body) as? JSONObject ?: throw ApiException("导入回执格式无效", 502)
        if (json.opt("ok") != true) throw ApiException("导入 Agent 失败", 502)
        val importedName = (json.opt("name") as? String)?.trim()?.takeIf(String::isNotEmpty) ?: throw ApiException("导入结果缺少 Agent 名称", 502)
        if (!nativeProfileName.matches(importedName) || cleanOverride != null && importedName != cleanOverride.lowercase()) {
            throw ApiException("导入回执与选择不符", 502, maybeAccepted = true)
        }
        return ProfileImportOutcome(
            name = importedName,
            desktopOverlay = parseDesktopOverlayJson(json.optJSONObject("desktop")),
        )
    }

    /** Verifies an imported Agent is registered, readable, and checks required env dependencies. */
    suspend fun verifyImportedProfile(
        name: String,
        expectSoul: Boolean = false,
        requiredEnvVars: List<DistributionEnvRequirement> = emptyList(),
        availableEnvKeys: Set<String> = emptySet(),
    ): PostImportVerification {
        val clean = requireProfileName(name)
        val issues = mutableListOf<String>()

        suspend fun <T> optionalRead(block: suspend () -> T): T? =
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                checkOwner()
                if (failure is ApiException && failure.httpCode in setOf(401, 403)) throw failure
                null
            }
        val listed = optionalRead { listProfiles() }
        val entry = listed?.profiles?.firstOrNull { it.name == clean }
        val profilePresent = entry != null
        if (!profilePresent) issues.add("Agent「$clean」未出现在服务器名单中")

        val soulResult = if (profilePresent) optionalRead { getSoul(clean) } else null
        val soulReadable = soulResult != null && (!expectSoul || soulResult.exists)
        if (!soulReadable) {
            issues.add(if (expectSoul) "未能读取导入的 SOUL.md 角色设定" else "无法访问该 Agent 的配置目录")
        }

        val overlay = if (profilePresent) optionalRead { getDesktopOverlay(clean) } else null
        checkOwner()
        val missingEnv =
            requiredEnvVars
                .filter { it.required && it.name !in availableEnvKeys && it.defaultValue == null }
                .map { it.name }
        if (missingEnv.isNotEmpty()) {
            issues.add("请在目标实例核对所需变量 · ${missingEnv.joinToString(", ")}")
        }
        return PostImportVerification(
            profileName = clean,
            verified = profilePresent && soulReadable && missingEnv.isEmpty(),
            profilePresent = profilePresent,
            soulReadable = soulReadable,
            desktopOverlay = overlay,
            missingRequiredEnvVars = missingEnv,
            issues = issues,
        )
    }

    suspend fun importAndVerifyProfile(
        archivePath: String,
        overrideName: String? = null,
        expectSoul: Boolean = false,
        requiredEnvVars: List<DistributionEnvRequirement> = emptyList(),
        availableEnvKeys: Set<String> = emptySet(),
    ): PostImportVerification {
        val outcome = importProfileArchive(archivePath, overrideName)
        val verification = verifyImportedProfile(outcome.name, expectSoul, requiredEnvVars, availableEnvKeys)
        return if (verification.desktopOverlay == null && outcome.desktopOverlay != null) {
            verification.copy(desktopOverlay = outcome.desktopOverlay)
        } else {
            verification
        }
    }

    private suspend fun executeJson(
        url: HttpUrl,
        method: String,
        body: JSONObject? = null,
        multipart: MultipartBody? = null,
        submission: BotIdentitySubmission? = null,
        roster: Boolean = false,
    ): Any {
        val write = method != "GET"
        val requestBody =
            multipart
                ?: if (write && (body != null || method in setOf("POST", "PUT", "PATCH"))) {
                    OneShotRequestBody((body?.toString() ?: "{}").encodeToByteArray(), "application/json".toMediaType())
                } else {
                    null
                }
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .method(method, requestBody)
                .tag(NativeWriteGuard::class.java, NativeWriteGuard(beforeWrite))
                .build()
        checkOwner()
        val transport =
            if (submission == null) {
                http
            } else {
                http
                    .newBuilder()
                    .addNetworkInterceptor { chain ->
                        // Downstream of the native send guards. A second guard failure
                        // cannot undo a previous attempt on this same call.
                        submission.reachedNetwork = true
                        chain.proceed(chain.request())
                    }.build()
            }
        submission?.outcome = BotIdentityOutcome.Awaiting
        val reply: Any =
            try {
                transport.newCall(request).awaitResponse(
                    onFailure = { error ->
                        if (error is AuthRefreshBackoffException) {
                            if (submission != null && !submission.reachedNetwork) {
                                submission.outcome = BotIdentityOutcome.NotSent
                            }
                            error
                        } else {
                            ApiException("网络或服务暂不可用", retryable = !write, maybeAccepted = write)
                        }
                    },
                    onGuardAborted = { aborted ->
                        if (submission != null && !submission.reachedNetwork) {
                            submission.outcome = BotIdentityOutcome.NotSent
                        }
                        aborted.originalCause
                    },
                ) { res ->
                    try {
                        if (!res.isSuccessful) {
                            if (submission != null && method == "PATCH" && res.code == 400) {
                                val error =
                                    runCatching {
                                        val bytes = res.peekBody(2049L).bytes()
                                        require(bytes.size <= 2048)
                                        StrictJsonReader(
                                            bytes.decodeToString(throwOnInvalidSequence = true),
                                        ).read() as? JSONObject
                                    }.getOrNull()
                                val detail = error?.takeIf { it.length() == 1 }?.opt("detail") as? String
                                if (detail != null && submission.refusedMove(detail)) {
                                    submission.outcome = BotIdentityOutcome.Rejected
                                }
                            }
                            val retryAfter =
                                if (res.code == 429 || res.code == 503) {
                                    dateAdjustedRetryAfterHeader(res.header("Retry-After"), res.header("Date"))
                                } else {
                                    null
                                }
                            throw ApiException(
                                httpMessage(res.code),
                                httpCode = res.code,
                                retryable = res.code == 429 || (!write && res.code in 500..599 && res.code != 501),
                                maybeAccepted =
                                    submission?.outcome == BotIdentityOutcome.Awaiting ||
                                        write &&
                                        (res.code == 408 || (res.code in 500..599 && res.code != 501)),
                                retryAfterHeader = retryAfter,
                            )
                        }
                        val source = res.body.source()
                        if (res.body.contentLength() > MAX_PROFILE_HTTP_BYTES ||
                            source.request(MAX_PROFILE_HTTP_BYTES + 1)
                        ) {
                            throw ApiException(
                                "服务器返回数据超出大小限制",
                                503,
                                retryable = !write,
                                maybeAccepted = write,
                            )
                        }
                        val raw =
                            Charsets.UTF_8
                                .newDecoder()
                                .decode(ByteBuffer.wrap(source.readByteArray()))
                                .toString()
                        if (raw.isBlank()) JSONObject() else StrictJsonReader(raw).read()
                    } catch (error: Exception) {
                        when (error) {
                            is ApiException -> throw error
                            is JSONException,
                            is IllegalArgumentException,
                            is CharacterCodingException,
                            ->
                                throw ApiException(
                                    "服务器返回数据格式无效",
                                    502,
                                    retryable = !write,
                                    maybeAccepted = write,
                                )
                            is IOException ->
                                throw ApiException(
                                    "读取服务器响应失败",
                                    503,
                                    retryable = !write,
                                    maybeAccepted = write,
                                )
                            else -> throw error
                        }
                    }
                }
            } catch (deferred: ServiceReadDeferred) {
                if (submission != null && !submission.reachedNetwork) {
                    submission.outcome = BotIdentityOutcome.NotSent
                }
                throw deferred
            }
        if (!roster) checkOwner()
        return reply
    }

    private suspend fun executeBinary(
        url: HttpUrl,
        body: JSONObject?,
    ): ByteArray {
        val write = body != null
        val requestBody = body?.let { OneShotRequestBody(it.toString().encodeToByteArray(), "application/json".toMediaType()) }
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/gzip, application/octet-stream")
                .header("Cache-Control", "no-store")
                .apply { if (requestBody == null) get() else post(requestBody) }
                .tag(NativeWriteGuard::class.java, NativeWriteGuard(beforeWrite))
                .build()
        checkOwner()
        val bytes =
            http.newCall(request).awaitResponse(
                onFailure = { error ->
                    if (error is AuthRefreshBackoffException) {
                        error
                    } else {
                        ApiException(
                            "下载导出归档失败，请稍后重试",
                            retryable = !write,
                            maybeAccepted = write,
                        )
                    }
                },
            ) { res ->
                if (!res.isSuccessful) {
                    val retryAfter =
                        if (res.code == 429 || res.code == 503) {
                            dateAdjustedRetryAfterHeader(res.header("Retry-After"), res.header("Date"))
                        } else {
                            null
                        }
                    throw ApiException(
                        httpMessage(res.code),
                        httpCode = res.code,
                        retryable = res.code == 429 || (!write && res.code in 500..599 && res.code != 501),
                        maybeAccepted = write && (res.code == 408 || (res.code in 500..599 && res.code != 501)),
                        retryAfterHeader = retryAfter,
                    )
                }
                try {
                    val source = res.body.source()
                    if (res.body.contentLength() > MAX_ARCHIVE_DOWNLOAD_BYTES ||
                        source.request(MAX_ARCHIVE_DOWNLOAD_BYTES + 1)
                    ) {
                        throw ApiException("导出归档超过 32 MiB 限制", 413, maybeAccepted = write)
                    }
                    source.readByteArray()
                } catch (error: ApiException) {
                    throw error
                } catch (_: IOException) {
                    throw ApiException(
                        "下载导出归档失败，请稍后重试",
                        503,
                        retryable = !write,
                        maybeAccepted = write,
                    )
                }
            }
        checkOwner()
        return bytes
    }
}

private fun yamlTopLevelKeyMatch(
    line: String,
    key: String,
): String? {
    if (line.isEmpty() || line[0] == ' ' || line[0] == '\t' || line[0] == '#') return null
    val escaped = Regex.escape(key)
    val match = Regex("""^(?:["']?)$escaped(?:["']?)[ \t]*:(.*)$""").matchEntire(line) ?: return null
    return match.groupValues[1]
}

private fun yamlFlowDelta(value: String): Int {
    var depth = 0
    var quote: Char? = null
    var escaped = false
    for (ch in value) {
        if (quote != null) {
            if (escaped) {
                escaped = false
            } else if (ch == '\\' && quote == '"') {
                escaped = true
            } else if (ch == quote) {
                quote = null
            }
            continue
        }
        when (ch) {
            '#' -> break
            '\'', '"' -> quote = ch
            '{', '[' -> depth++
            '}', ']' -> depth--
        }
    }
    return depth
}

private fun isConfigYamlPath(relPath: String): Boolean {
    val fileName = relPath.substringAfterLast('/').lowercase()
    return fileName == "config.yaml" || fileName.startsWith("config.yaml.")
}

private fun yamlLineIndent(line: String): Int {
    var count = 0
    while (count < line.length && (line[count] == ' ' || line[count] == '\t')) count++
    return count
}

private fun yamlChildKeyName(
    line: String,
    expectedIndent: Int,
): String? {
    val trimmed = line.trimStart(' ', '\t')
    if (trimmed.isEmpty() || trimmed.startsWith('#') || yamlLineIndent(line) != expectedIndent) return null
    val parsed = parseYamlKeyAt(trimmed, 0) ?: return null
    return parsed.first
}

/** Parses a plain, single-quoted, or double-quoted YAML mapping key followed by `:`. Returns (key, indexAfterColon). */
private fun parseYamlKeyAt(
    text: String,
    start: Int,
): Pair<String, Int>? {
    var i = start
    while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i++
    if (i >= text.length) return null
    val key: String
    when (text[i]) {
        '"' -> {
            val sb = StringBuilder()
            i++
            var closed = false
            while (i < text.length) {
                val ch = text[i++]
                if (ch == '\\') {
                    if (i >= text.length) return null
                    val esc = text[i++]
                    sb.append(
                        when (esc) {
                            'n' -> '\n'
                            'r' -> '\r'
                            't' -> '\t'
                            '"' -> '"'
                            '\\' -> '\\'
                            else -> esc
                        },
                    )
                } else if (ch == '"') {
                    closed = true
                    break
                } else {
                    sb.append(ch)
                }
            }
            if (!closed) return null
            key = sb.toString()
        }
        '\'' -> {
            val sb = StringBuilder()
            i++
            var closed = false
            while (i < text.length) {
                val ch = text[i++]
                if (ch == '\'') {
                    if (i < text.length && text[i] == '\'') {
                        sb.append('\'')
                        i++
                    } else {
                        closed = true
                        break
                    }
                } else {
                    sb.append(ch)
                }
            }
            if (!closed) return null
            key = sb.toString()
        }
        else -> {
            val colon = text.indexOf(':', i)
            if (colon <= i) return null
            key = text.substring(i, colon).trim()
            if (key.isEmpty()) return null
            i = colon
        }
    }
    while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i++
    if (i >= text.length || text[i] != ':') return null
    return key to (i + 1)
}

private fun isYamlSequenceLine(trimmed: String): Boolean = trimmed == "-" || trimmed.startsWith("- ") || trimmed.startsWith("-\t")

private fun hasYamlDirectivePrefix(rhsTrimmed: String): Boolean =
    rhsTrimmed.startsWith("&") || rhsTrimmed.startsWith("*") || rhsTrimmed.startsWith("!")

/** Deterministically removes a top-level YAML mapping/flow/sequence section without touching sibling keys or unrelated comments. */
internal fun stripYamlTopLevelSection(
    yaml: String,
    key: String,
): String {
    val newline = if (yaml.contains("\r\n")) "\r\n" else "\n"
    val hadTrailingNewline = yaml.endsWith("\n")
    val lines = yaml.replace("\r\n", "\n").split('\n').toMutableList()
    if (hadTrailingNewline && lines.isNotEmpty() && lines.last().isEmpty()) {
        lines.removeAt(lines.lastIndex)
    }
    val out = mutableListOf<String>()
    var i = 0
    var removed = false
    while (i < lines.size) {
        val line = lines[i]
        val rhs = yamlTopLevelKeyMatch(line, key)
        if (rhs == null) {
            out.add(line)
            i++
            continue
        }
        removed = true
        var flowDepth = yamlFlowDelta(rhs)
        i++
        while (flowDepth > 0 && i < lines.size) {
            flowDepth += yamlFlowDelta(lines[i])
            i++
        }
        val pendingTrivia = mutableListOf<String>()
        var hitSibling = false
        while (i < lines.size) {
            val next = lines[i]
            val trimmed = next.trim()
            when {
                trimmed.isEmpty() -> {
                    pendingTrivia.add(next)
                    i++
                }
                next[0] == ' ' || next[0] == '\t' || isYamlSequenceLine(trimmed) -> {
                    pendingTrivia.clear()
                    i++
                }
                trimmed.startsWith("#") -> {
                    pendingTrivia.add(next)
                    i++
                }
                else -> {
                    hitSibling = true
                    break
                }
            }
        }
        val commentLines = pendingTrivia.filter { it.trim().startsWith("#") }
        val hadBlank = pendingTrivia.any { it.trim().isEmpty() }
        if (hitSibling && out.isNotEmpty() && hadBlank) out.add("")
        out.addAll(commentLines)
    }
    if (!removed) return yaml
    val joined = out.joinToString(newline)
    return if (hadTrailingNewline && joined.isNotEmpty()) joined + newline else joined
}

private fun stripYamlFlowMapEntries(
    flowText: String,
    excludedNames: Set<String>,
): Pair<String, Boolean> {
    val trimmed = flowText.trim()
    if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
        throw ApiException("无法安全剔除指定的 MCP 配置，请取消勾选 MCP 或检查 config.yaml 格式", 422)
    }
    val inner = trimmed.substring(1, trimmed.length - 1)
    if (inner.trim().isEmpty()) return "{}" to false
    val parts = mutableListOf<String>()
    var depth = 0
    var quote: Char? = null
    var escaped = false
    var segStart = 0
    for (idx in inner.indices) {
        val ch = inner[idx]
        if (quote != null) {
            if (escaped) {
                escaped = false
            } else if (ch == '\\' && quote == '"') {
                escaped = true
            } else if (ch == '\'' && quote == '\'' && idx + 1 < inner.length && inner[idx + 1] == '\'') {
                escaped = true
            } else if (ch == quote) {
                quote = null
            }
            continue
        }
        when (ch) {
            '\'', '"' -> quote = ch
            '{', '[' -> depth++
            '}', ']' -> {
                depth--
                if (depth < 0) {
                    throw ApiException("无法安全剔除指定的 MCP 配置，请取消勾选 MCP 或检查 config.yaml 格式", 422)
                }
            }
            ',' ->
                if (depth == 0) {
                    parts.add(inner.substring(segStart, idx))
                    segStart = idx + 1
                }
        }
    }
    if (quote != null || depth != 0) {
        throw ApiException("无法安全剔除指定的 MCP 配置，请取消勾选 MCP 或检查 config.yaml 格式", 422)
    }
    parts.add(inner.substring(segStart))
    val kept = mutableListOf<String>()
    var changed = false
    for (part in parts) {
        val entry = part.trim()
        if (entry.isEmpty()) continue
        val parsed =
            parseYamlKeyAt(entry, 0)
                ?: throw ApiException("无法安全剔除指定的 MCP 配置，请取消勾选 MCP 或检查 config.yaml 格式", 422)
        val entryKey = parsed.first
        val entryVal = entry.substring(parsed.second).trim()
        if (entryKey == "<<" || hasYamlDirectivePrefix(entryVal)) {
            throw ApiException("无法安全剔除含 YAML 锚点或引用的 MCP 配置，请取消勾选 MCP", 422)
        }
        if (entryKey in excludedNames) {
            changed = true
        } else {
            kept.add(entry)
        }
    }
    return if (!changed) {
        trimmed to false
    } else if (kept.isEmpty()) {
        "{}" to true
    } else {
        "{${kept.joinToString(", ")}}" to true
    }
}

/** Deterministically removes selected child entries from a top-level YAML block or flow mapping; fails closed on unsafe forms. */
internal fun stripYamlSubSectionEntries(
    yaml: String,
    parentKey: String,
    excludedNames: Set<String>,
): String {
    if (excludedNames.isEmpty()) return yaml
    val newline = if (yaml.contains("\r\n")) "\r\n" else "\n"
    val hadTrailingNewline = yaml.endsWith("\n")
    val lines = yaml.replace("\r\n", "\n").split('\n').toMutableList()
    if (hadTrailingNewline && lines.isNotEmpty() && lines.last().isEmpty()) {
        lines.removeAt(lines.lastIndex)
    }
    val out = mutableListOf<String>()
    var i = 0
    var changed = false
    while (i < lines.size) {
        val line = lines[i]
        val rhs = yamlTopLevelKeyMatch(line, parentKey)
        if (rhs == null) {
            out.add(line)
            i++
            continue
        }
        val rhsTrimmed = rhs.trim()
        if (rhsTrimmed.isNotEmpty() && !rhsTrimmed.startsWith("#")) {
            if (hasYamlDirectivePrefix(rhsTrimmed)) {
                throw ApiException("无法安全剔除含 YAML 锚点或标签的 MCP 配置，请取消勾选 MCP", 422)
            }
            if (rhsTrimmed.startsWith("{")) {
                val flowBuilder = StringBuilder(rhsTrimmed)
                var depth = yamlFlowDelta(rhsTrimmed)
                i++
                while (depth > 0 && i < lines.size) {
                    flowBuilder.append(' ').append(lines[i].trim())
                    depth += yamlFlowDelta(lines[i])
                    i++
                }
                if (depth != 0) {
                    throw ApiException("无法安全剔除指定的 MCP 配置，请取消勾选 MCP 或检查 config.yaml 格式", 422)
                }
                val (strippedFlow, flowChanged) = stripYamlFlowMapEntries(flowBuilder.toString(), excludedNames)
                if (flowChanged) changed = true
                out.add("$parentKey: $strippedFlow")
                continue
            }
            throw ApiException("无法安全剔除指定的 MCP 配置，请取消勾选 MCP 或检查 config.yaml 格式", 422)
        }
        val sectionLines = mutableListOf<String>()
        i++
        while (i < lines.size) {
            val next = lines[i]
            val trimmed = next.trim()
            if (trimmed.isEmpty() || next[0] == ' ' || next[0] == '\t' || trimmed.startsWith("#") || isYamlSequenceLine(trimmed)) {
                sectionLines.add(next)
                i++
            } else {
                break
            }
        }
        val childIndent =
            sectionLines
                .firstOrNull { it.trim().isNotEmpty() && !it.trim().startsWith("#") }
                ?.let(::yamlLineIndent)
        if (childIndent == null) {
            out.add(line)
            out.addAll(sectionLines)
            continue
        }
        if (childIndent == 0) {
            throw ApiException("无法安全剔除指定的 MCP 配置，请取消勾选 MCP 或检查 config.yaml 格式", 422)
        }
        val keptLines = mutableListOf<String>()
        var j = 0
        var skipping = false
        while (j < sectionLines.size) {
            val secLine = sectionLines[j]
            val trimmed = secLine.trim()
            val indent = yamlLineIndent(secLine)
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                if (!skipping) keptLines.add(secLine)
                j++
                continue
            }
            if (indent <= childIndent) {
                val childName = yamlChildKeyName(secLine, childIndent)
                if (childName == null || childName == "<<") {
                    throw ApiException("无法安全剔除指定的 MCP 配置，请取消勾选 MCP 或检查 config.yaml 格式", 422)
                }
                if (childName in excludedNames) {
                    skipping = true
                    changed = true
                    j++
                    continue
                }
                skipping = false
            }
            if (!skipping) keptLines.add(secLine)
            j++
        }
        val hasRemainingChild = keptLines.any { it.trim().isNotEmpty() && !it.trim().startsWith("#") }
        out.add(line)
        if (hasRemainingChild) {
            out.addAll(keptLines)
        } else if (changed) {
            out[out.lastIndex] = "$parentKey: {}"
        }
    }
    if (!changed) return yaml
    val joined = out.joinToString(newline)
    return if (hadTrailingNewline && joined.isNotEmpty()) joined + newline else joined
}

internal fun stripMcpJsonServers(
    jsonText: String,
    excludedNames: Set<String>,
): String {
    if (excludedNames.isEmpty()) return jsonText
    val parsed =
        try {
            StrictJsonReader(jsonText.trim()).read() as? JSONObject
        } catch (_: Exception) {
            null
        } ?: throw ApiException("无法安全解析 mcp.json 以剔除指定 MCP 服务，已中止导出", 422)
    var changed = false
    for (containerKey in listOf("mcpServers", "mcp_servers")) {
        if (!parsed.has(containerKey) || parsed.isNull(containerKey)) continue
        val servers =
            parsed.optJSONObject(containerKey)
                ?: throw ApiException("无法安全解析 mcp.json 以剔除指定 MCP 服务，已中止导出", 422)
        for (name in excludedNames) {
            if (servers.has(name)) {
                servers.remove(name)
                changed = true
            }
        }
    }
    return if (changed) parsed.toString(2) else jsonText
}
