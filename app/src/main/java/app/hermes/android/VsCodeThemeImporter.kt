package app.hermes.android

import android.content.res.Resources
import androidx.compose.runtime.Immutable
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.CharacterCodingException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/** Upstream bounds from `electron/vscode-marketplace.ts` (zero JS execution, pure ZIP inspection). */
internal const val VSIX_MAX_ARCHIVE_BYTES: Long = 40L * 1024 * 1024
internal const val VSIX_MAX_ENTRY_BYTES: Int = 16 * 1024 * 1024
internal const val VSIX_MAX_THEMES: Int = 64
internal const val VSIX_MAX_TOTAL_THEME_BYTES: Long = 64L * 1024 * 1024
internal const val VSIX_MAX_ENTRIES: Int = 2048
private const val VSIX_MAX_INCLUDE_DEPTH = 4
private const val MARKETPLACE_MAX_RESPONSE_BYTES: Int = 4 * 1024 * 1024
private const val MARKETPLACE_MAX_QUERY_CHARS = 128
private const val MARKETPLACE_MAX_RESULTS = 100
private const val THEME_MAX_NAME_CHARS = 128
private const val MARKETPLACE_MAX_DESCRIPTION_CHARS = 280
private const val MARKETPLACE_MAX_VERSION_CHARS = 64
private const val MARKETPLACE_MAX_PUBLISHER_CHARS = 64
private const val VSIX_ASSET_TYPE = "Microsoft.VisualStudio.Services.VSIXPackage"
private const val VSIX_ICON_ASSET_TYPE = "Microsoft.VisualStudio.Services.Icons.Default"
private const val MARKETPLACE_GALLERY_URL = "https://marketplace.visualstudio.com/_apis/public/gallery/extensionquery"
private const val MARKETPLACE_ACCEPT = "application/json;api-version=7.1-preview.1"

@Immutable
internal data class VsCodeMarketplaceThemeItem(
    val extensionId: String,
    val publisher: String,
    val extensionName: String,
    val displayName: String,
    val description: String,
    val version: String,
    val installCount: Long,
    val averageRating: Double,
    val vsixUrl: String,
    val iconUrl: String?,
)

@Immutable
internal data class ExtractedVsCodeThemeVariant(
    val label: String,
    val isDark: Boolean,
    val tokens: ThemeColorTokens,
)

@Immutable
internal data class VsCodeImportResult(
    val extensionId: String,
    val displayName: String,
    val foldedPacks: List<HermesThemePackSpec>,
    val variants: List<ExtractedVsCodeThemeVariant>,
)

internal class VsCodeMarketplaceException(
    val issue: ServiceIssue,
    message: String,
    val retryAtMs: Long? = null,
    val httpCode: Int? = null,
    val retryable: Boolean = issue !in NON_RETRYABLE_ISSUES,
    cause: Throwable? = null,
) : IOException(message, cause) {
    private companion object {
        val NON_RETRYABLE_ISSUES =
            setOf(
                ServiceIssue.AUTHENTICATION,
                ServiceIssue.PERMISSION,
                ServiceIssue.UNSUPPORTED,
                ServiceIssue.REJECTED,
            )
    }
}

private fun sanitizeSingleLine(
    raw: String?,
    maxChars: Int,
): String {
    if (raw.isNullOrEmpty() || maxChars <= 0) return ""
    val collapsed =
        buildString(raw.length) {
            var lastWasSpace = true
            for (ch in raw) {
                val normalized =
                    if (ch.isWhitespace() || Character.isISOControl(ch) || ch == '\uFEFF') ' ' else ch
                if (normalized == ' ') {
                    if (!lastWasSpace) {
                        append(' ')
                        lastWasSpace = true
                    }
                } else {
                    append(normalized)
                    lastWasSpace = false
                }
            }
        }.trimEnd()
    if (collapsed.length <= maxChars) return collapsed
    var end = maxChars
    if (end > 0 && Character.isHighSurrogate(collapsed[end - 1])) end--
    return collapsed.substring(0, end).trimEnd()
}

private fun sanitizeThemeDisplayName(
    raw: String?,
    fallback: String,
): String =
    sanitizeSingleLine(raw, THEME_MAX_NAME_CHARS)
        .ifEmpty { sanitizeSingleLine(fallback, THEME_MAX_NAME_CHARS) }
        .ifEmpty { "VS Code 主题" }

private fun InputStream.readBoundedWithCancel(
    limit: Int,
    isCancelled: () -> Boolean,
    onExceeded: () -> Throwable,
): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        if (isCancelled()) throw CancellationException("已取消读取")
        val n = read(buffer)
        if (n < 0) break
        if (n == 0) continue
        if (n > limit - out.size()) throw onExceeded()
        out.write(buffer, 0, n)
    }
    if (isCancelled()) throw CancellationException("已取消读取")
    return out.toByteArray()
}

private fun formatRetryWaitHint(
    retryAtMs: Long?,
    retryAfterMs: Long?,
    resources: Resources? = null,
): String? =
    resources?.let { serverRetryHint(it, retryAtMs) }
        ?: retryAfterMs
            ?.takeIf { it > 0L }
            ?.let { delayMs ->
                val seconds = ((delayMs + 999L) / 1_000L).coerceAtLeast(1L)
                when {
                    seconds >= 3600L -> "约 ${(seconds + 3599L) / 3600L} 小时后重试"
                    seconds >= 60L -> "约 ${(seconds + 59L) / 60L} 分钟后重试"
                    else -> "约 $seconds 秒后重试"
                }
            }

private fun marketplaceHttpException(
    action: String,
    code: Int,
    retryAtMs: Long?,
    retryAfterMs: Long?,
    resources: Resources? = null,
): VsCodeMarketplaceException {
    val issue = httpIssue(code)
    val hint = formatRetryWaitHint(retryAtMs, retryAfterMs, resources)
    val message =
        when (issue) {
            ServiceIssue.RATE_LIMITED ->
                "VS Code Marketplace ${action}请求过于频繁（HTTP $code）。${hint ?: "请稍后重试"}。"
            ServiceIssue.AUTHENTICATION ->
                "VS Code Marketplace 拒绝访问（HTTP $code），请检查网络或代理设置。"
            ServiceIssue.PERMISSION ->
                "VS Code Marketplace 无权限访问该资源（HTTP $code）。"
            ServiceIssue.UNSUPPORTED ->
                "该主题或接口在 VS Code Marketplace 已不可用（HTTP $code）。"
            ServiceIssue.TIMEOUT ->
                "连接 VS Code Marketplace ${action}超时（HTTP $code），请稍后重试。"
            ServiceIssue.SERVER ->
                "VS Code Marketplace 服务暂时不可用（HTTP $code）。${hint ?: "请稍后重试"}。"
            ServiceIssue.REJECTED ->
                "VS Code Marketplace 未接受本次${action}请求（HTTP $code）。"
            else ->
                "VS Code Marketplace ${action}失败（HTTP $code）。"
        }
    return VsCodeMarketplaceException(
        issue = issue,
        message = message,
        retryAtMs = retryAtMs,
        httpCode = code,
    )
}

/**
 * Strips JSONC comments (`//`, `/* ... */`) and trailing commas while preserving quoted strings
 * (such as `https://...` URLs inside JSON values).
 */
internal fun stripJsoncCommentsAndTrailingCommas(input: String): String {
    val source = if (input.startsWith('\uFEFF')) input.substring(1) else input
    val noComments = StringBuilder(source.length)
    var i = 0
    var inString = false
    var escaped = false
    while (i < source.length) {
        val ch = source[i]
        if (inString) {
            noComments.append(ch)
            if (escaped) {
                escaped = false
            } else if (ch == '\\') {
                escaped = true
            } else if (ch == '"') {
                inString = false
            }
            i++
            continue
        }
        if (ch == '"') {
            inString = true
            noComments.append(ch)
            i++
            continue
        }
        if (ch == '/' && i + 1 < source.length && source[i + 1] == '/') {
            i += 2
            while (i < source.length && source[i] != '\n') i++
            continue
        }
        if (ch == '/' && i + 1 < source.length && source[i + 1] == '*') {
            i += 2
            while (i + 1 < source.length && !(source[i] == '*' && source[i + 1] == '/')) i++
            i = (i + 2).coerceAtMost(source.length)
            continue
        }
        noComments.append(ch)
        i++
    }

    val cleaned = StringBuilder(noComments.length)
    val text = noComments.toString()
    i = 0
    inString = false
    escaped = false
    while (i < text.length) {
        val ch = text[i]
        if (inString) {
            cleaned.append(ch)
            if (escaped) {
                escaped = false
            } else if (ch == '\\') {
                escaped = true
            } else if (ch == '"') {
                inString = false
            }
            i++
            continue
        }
        if (ch == '"') {
            inString = true
            cleaned.append(ch)
            i++
            continue
        }
        if (ch == ',') {
            var lookahead = i + 1
            while (lookahead < text.length && text[lookahead].isWhitespace()) lookahead++
            if (lookahead < text.length && (text[lookahead] == '}' || text[lookahead] == ']')) {
                i++
                continue
            }
        }
        cleaned.append(ch)
        i++
    }
    return cleaned.toString()
}

private fun normalizeZipEntryPath(raw: String): String {
    require('\u0000' !in raw && !raw.startsWith("/") && !raw.startsWith("\\") && !Regex("^[a-zA-Z]:").containsMatchIn(raw)) {
        "不安全的压缩包路径：$raw"
    }
    val normalized = raw.replace('\\', '/')
    val segments = mutableListOf<String>()
    for (part in normalized.split('/')) {
        when (part) {
            "", "." -> Unit
            ".." -> throw IllegalArgumentException("检测到路径穿越：$raw")
            else -> segments.add(part)
        }
    }
    require(segments.isNotEmpty()) { "空的压缩包路径" }
    return segments.joinToString("/")
}

private fun resolveRelativePath(
    baseDir: String,
    relative: String,
): String {
    require(
        '\u0000' !in relative && !relative.startsWith("/") && !relative.startsWith("\\") && !Regex("^[a-zA-Z]:").containsMatchIn(relative),
    ) {
        "非法的主题引用路径：$relative"
    }
    val combined = if (baseDir.isEmpty()) relative else "$baseDir/$relative"
    val parts = mutableListOf<String>()
    for (segment in combined.replace('\\', '/').split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> {
                require(parts.size > 1) { "主题引用越出 extension 目录：$relative" }
                parts.removeAt(parts.lastIndex)
            }
            else -> parts.add(segment)
        }
    }
    val resolved = parts.joinToString("/")
    require(resolved.startsWith("extension/")) { "主题文件必须位于 extension/ 目录内：$resolved" }
    return resolved
}

private fun resolveOpaqueColor(
    argb: Int,
    backdropArgb: Int,
): Int {
    val alpha = (argb ushr 24) and 0xFF
    return if (alpha < 0xFF) {
        compositeOverOpaque(argb, backdropArgb, alpha / 255.0)
    } else {
        argb
    }
}

private fun parseVsCodeColorObject(
    json: JSONObject,
    uiThemeHint: String?,
): Pair<Boolean, ThemeColorTokens> {
    require(!json.has("format") && !json.has("specVersion")) { HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE }
    val colors = json.optJSONObject("colors") ?: JSONObject()
    require(
        colors.keys().asSequence().any { key ->
            '.' in key && parseHexArgb(colors.optString(key, ""), rgbaOrder = true) != null
        } ||
            (json.optJSONArray("tokenColors")?.length() ?: 0) > 0,
    ) { "未找到 VS Code 主题颜色" }

    fun rawColorOf(vararg keys: String): Int? {
        for (key in keys) {
            val raw = colors.opt(key) as? String ?: continue
            if (raw.isNotEmpty()) {
                parseHexArgb(raw, rgbaOrder = true)?.let { return it }
            }
        }
        return null
    }

    val normalizedHint = uiThemeHint?.trim()?.lowercase(Locale.ROOT)
    val explicitType = (json.opt("type") as? String).orEmpty().trim().lowercase(Locale.ROOT)
    val rawEditorBg = rawColorOf("editor.background")
    val provisionalDark =
        when {
            normalizedHint == "vs" || normalizedHint == "hc-light" -> false
            normalizedHint == "vs-dark" || normalizedHint == "hc-black" -> true
            explicitType == "light" || explicitType == "hclight" -> false
            explicitType == "dark" || explicitType == "hcdark" -> true
            rawEditorBg != null -> argbToOklch(resolveOpaqueColor(rawEditorBg, 0xFF1E1E1E.toInt())).l < 0.54
            else -> true
        }

    val fallback = HermesThemePack.Window.skin(provisionalDark)
    val bg = rawEditorBg?.let { resolveOpaqueColor(it, fallback.bgPrimary) } ?: fallback.bgPrimary
    val isDark =
        when {
            normalizedHint == "vs" || normalizedHint == "hc-light" -> false
            normalizedHint == "vs-dark" || normalizedHint == "hc-black" -> true
            explicitType == "light" || explicitType == "hclight" -> false
            explicitType == "dark" || explicitType == "hcdark" -> true
            else -> argbToOklch(bg).l < 0.54
        }

    fun colorOf(
        backdrop: Int,
        vararg keys: String,
    ): Int? = rawColorOf(*keys)?.let { resolveOpaqueColor(it, backdrop) }

    val surface = colorOf(bg, "sideBar.background", "panel.background", "activityBar.background") ?: fallback.bgSecondary
    val elevated = colorOf(bg, "editorWidget.background", "dropdown.background", "input.background") ?: fallback.bgElevated
    val text = colorOf(bg, "editor.foreground", "foreground") ?: fallback.textPrimary
    val textMuted = colorOf(bg, "descriptionForeground", "tab.inactiveForeground", "editorLineNumber.foreground") ?: fallback.textMuted
    val border = colorOf(bg, "panel.border", "sideBar.border", "editorGroup.border", "contrastBorder") ?: fallback.borderDefault
    val accent =
        colorOf(bg, "button.background", "focusBorder", "textLink.foreground", "activityBarBadge.background") ?: fallback.accentPrimary
    val secondary = colorOf(bg, "textLink.activeForeground", "badge.background", "terminal.ansiMagenta") ?: fallback.accentSecondary
    val success = colorOf(bg, "gitDecoration.addedResourceForeground", "terminal.ansiGreen") ?: fallback.statusSuccess
    val warning = colorOf(bg, "editorWarning.foreground", "terminal.ansiYellow") ?: fallback.statusWarning
    val error = colorOf(bg, "editorError.foreground", "errorForeground", "terminal.ansiRed") ?: fallback.statusError
    val info = colorOf(bg, "editorInfo.foreground", "terminal.ansiBlue") ?: fallback.statusInfo

    val syntaxMap = extractTokenColors(json.optJSONArray("tokenColors"), backdropArgb = bg)
    require(syntaxMap.isNotEmpty() || colors.keys().asSequence().any { rawColorOf(it) != null }) {
        "未找到有效的 VS Code 主题颜色"
    }

    val derived =
        deriveThemeTokens(
            isDark = isDark,
            bg = bg,
            surface = surface,
            elevated = elevated,
            text = text,
            textMuted = textMuted,
            border = border,
            accent = accent,
            secondary = secondary,
            success = success,
            warning = warning,
            error = error,
            info = info,
            syntaxKeyword = syntaxMap["keyword"] ?: accent,
            syntaxString = syntaxMap["string"] ?: success,
            syntaxNumber = syntaxMap["number"] ?: warning,
            syntaxFunction = syntaxMap["function"] ?: info,
            syntaxType = syntaxMap["type"] ?: secondary,
            syntaxComment = syntaxMap["comment"] ?: textMuted,
        )
    return isDark to derived
}

private fun extractTokenColors(
    tokenColors: JSONArray?,
    backdropArgb: Int,
): Map<String, Int> {
    if (tokenColors == null) return emptyMap()
    val result = mutableMapOf<String, Int>()
    for (i in 0 until tokenColors.length()) {
        val rule = tokenColors.optJSONObject(i) ?: continue
        val fgRaw = rule.optJSONObject("settings")?.optString("foreground", "") ?: continue
        val fg = parseHexArgb(fgRaw, rgbaOrder = true)?.let { resolveOpaqueColor(it, backdropArgb) } ?: continue
        val scopes = mutableListOf<String>()
        when (val rawScope = rule.opt("scope")) {
            is String -> scopes.addAll(rawScope.split(',').map { it.trim().lowercase(Locale.ROOT) })
            is JSONArray -> {
                for (j in 0 until rawScope.length()) {
                    rawScope
                        .optString(j, "")
                        .trim()
                        .lowercase(Locale.ROOT)
                        .takeIf { it.isNotEmpty() }
                        ?.let(scopes::add)
                }
            }
        }
        for (scope in scopes) {
            if ("comment" in scope && "comment" !in result) result["comment"] = fg
            if (("keyword" in scope || "storage" in scope) && "keyword" !in result) result["keyword"] = fg
            if ("string" in scope && "string" !in result) result["string"] = fg
            if (("constant.numeric" in scope || "number" in scope) && "number" !in result) result["number"] = fg
            if (("entity.name.function" in scope || "support.function" in scope) && "function" !in result) result["function"] = fg
            if (("entity.name.type" in scope || "entity.name.class" in scope) && "type" !in result) result["type"] = fg
        }
    }
    return result
}

private fun mergeThemeJsonObjects(
    parent: JSONObject,
    child: JSONObject,
): JSONObject {
    val merged = JSONObject(parent.toString())
    val mergedColors = JSONObject((parent.optJSONObject("colors") ?: JSONObject()).toString())
    child.optJSONObject("colors")?.let { childColors ->
        for (key in childColors.keys()) {
            mergedColors.put(key, childColors.get(key))
        }
    }
    merged.put("colors", mergedColors)
    val mergedTokens = JSONArray()
    parent.optJSONArray("tokenColors")?.let { arr ->
        for (i in 0 until arr.length()) mergedTokens.put(arr.get(i))
    }
    child.optJSONArray("tokenColors")?.let { arr ->
        for (i in 0 until arr.length()) mergedTokens.put(arr.get(i))
    }
    merged.put("tokenColors", mergedTokens)
    if (child.has("type")) merged.put("type", child.get("type"))
    if (child.has("name")) merged.put("name", child.get("name"))
    return merged
}

/**
 * Imports a raw pasted VS Code color theme JSON (supports JSONC comments and trailing commas)
 * into a unified [HermesThemePackSpec].
 */
internal fun importRawVsCodeThemeJson(
    rawJson: String,
    fallbackName: String = "VS Code 主题",
): HermesThemePackSpec = importVsCodeThemeObject(parseColorThemeJson(rawJson), fallbackName)

internal fun parseColorThemeJson(rawJson: String): JSONObject {
    val trimmed = rawJson.trimStart('\uFEFF')
    val byteSize = trimmed.encodeToByteArray().size
    require(byteSize >= 2 && trimmed.isNotBlank()) { "主题 JSON 内容为空或格式无效" }
    require(byteSize <= VSIX_MAX_ENTRY_BYTES) { "主题 JSON 体积超出限制（最大 16 MiB）" }
    val parsed =
        try {
            StrictJsonReader(stripJsoncCommentsAndTrailingCommas(trimmed)).read()
        } catch (error: JSONException) {
            throw IllegalArgumentException("主题 JSON 格式无效：${error.message ?: "无法解析"}", error)
        } catch (error: RuntimeException) {
            throw IllegalArgumentException("主题 JSON 格式无效：${error.message ?: "无法解析"}", error)
        }
    return parsed as? JSONObject ?: throw IllegalArgumentException("主题 JSON 顶层必须是对象")
}

internal fun importVsCodeThemeObject(
    json: JSONObject,
    fallbackName: String,
): HermesThemePackSpec {
    val name = sanitizeThemeDisplayName(json.opt("name") as? String, fallback = fallbackName)

    val (isDark, tokens) = parseVsCodeColorObject(json, uiThemeHint = null)
    return HermesThemePackSpec(
        name = name,
        themeMode = if (isDark) HermesThemeMode.Dark else HermesThemeMode.Light,
        customLight = if (isDark) null else tokens,
        customDark = if (isDark) tokens else null,
        source = "vscode-json",
    )
}

/**
 * Pure-ZIP `.vsix` importer (ZERO JS execution). Enforces all upstream bounds:
 * - Archive `<= 40 MiB`
 * - Single entry `<= 16 MiB`
 * - Theme count `<= 64`
 * - Total decompressed JSON bytes `<= 64 MiB`
 * - Strict zip-slip & zip-bomb protection
 * - Folds light and dark variants into unified [HermesThemePackSpec] packs.
 */
internal fun importVsixArchive(
    bytes: ByteArray,
    sourceExtensionId: String? = null,
): VsCodeImportResult = importVsixArchive(bytes, sourceExtensionId, checkActive = {})

internal fun importVsixArchive(
    bytes: ByteArray,
    sourceExtensionId: String? = null,
    checkActive: () -> Unit,
): VsCodeImportResult {
    checkActive()
    require(bytes.size.toLong() in 22L..VSIX_MAX_ARCHIVE_BYTES) { "VSIX 归档超过 40 MiB 限制或格式无效" }
    val isZipMagic =
        bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            (
                (bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()) ||
                    (bytes[2] == 0x05.toByte() && bytes[3] == 0x06.toByte())
            )
    require(isZipMagic) { "文件不是有效的 .vsix 压缩包" }

    val jsonEntries = linkedMapOf<String, String>()
    var totalUncompressedBytes = 0L
    var entryCount = 0

    try {
        ZipInputStream(bytes.inputStream()).use { zip ->
            val buffer = ByteArray(8192)
            while (true) {
                checkActive()
                val entry = zip.nextEntry ?: break
                entryCount++
                require(entryCount <= VSIX_MAX_ENTRIES) { "VSIX 压缩包条目数超过上限（最多 $VSIX_MAX_ENTRIES 项）" }
                val safePath = normalizeZipEntryPath(entry.name)
                if (entry.isDirectory) {
                    zip.closeEntry()
                    continue
                }
                val lower = safePath.lowercase(Locale.ROOT)
                if (lower.endsWith(".json") || lower.endsWith(".jsonc")) {
                    require(safePath.startsWith("extension/")) { HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE }
                }
                val isRelevantJson =
                    safePath == "extension/package.json" ||
                        (safePath.startsWith("extension/") && (lower.endsWith(".json") || lower.endsWith(".jsonc")))
                if (!isRelevantJson) {
                    zip.closeEntry()
                    continue
                }
                require(safePath !in jsonEntries) { "VSIX 压缩包包含重复文件：$safePath" }
                val out = ByteArrayOutputStream()
                var entryBytes = 0
                while (true) {
                    checkActive()
                    val n = zip.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    entryBytes += n
                    totalUncompressedBytes += n
                    require(entryBytes <= VSIX_MAX_ENTRY_BYTES) { "单个主题文件超过 16 MiB 限制：$safePath" }
                    require(totalUncompressedBytes <= VSIX_MAX_TOTAL_THEME_BYTES) { "主题解压总大小超过 64 MiB 限制" }
                    out.write(buffer, 0, n)
                }
                jsonEntries[safePath] = out.toByteArray().decodeToString(throwOnInvalidSequence = true)
                zip.closeEntry()
            }
        }
    } catch (error: ZipException) {
        throw IllegalArgumentException("VSIX 压缩包已损坏或格式无效", error)
    } catch (error: CharacterCodingException) {
        throw IllegalArgumentException("VSIX 内的主题文件不是有效的 UTF-8 编码", error)
    }

    checkActive()
    val packageRaw = requireNotNull(jsonEntries["extension/package.json"]) { "VSIX 缺少 extension/package.json" }
    val packageJson =
        try {
            JSONObject(stripJsoncCommentsAndTrailingCommas(packageRaw))
        } catch (error: JSONException) {
            throw IllegalArgumentException("VSIX 中的 package.json 格式无效", error)
        }
    val publisher =
        sanitizeSingleLine(packageJson.opt("publisher") as? String, MARKETPLACE_MAX_PUBLISHER_CHARS)
            .ifEmpty { "vscode" }
    val pkgName =
        sanitizeSingleLine(packageJson.opt("name") as? String, THEME_MAX_NAME_CHARS)
            .ifEmpty { "theme" }
    val extensionId = sourceExtensionId?.trim()?.takeIf { it.isNotEmpty() } ?: "$publisher.$pkgName"
    val displayName = sanitizeThemeDisplayName(packageJson.opt("displayName") as? String, fallback = pkgName)
    val fallbackPrefix = sanitizeSingleLine(displayName, THEME_MAX_NAME_CHARS - 8).ifEmpty { "VS Code 主题" }

    val themesArray = packageJson.optJSONObject("contributes")?.optJSONArray("themes")
    require(themesArray != null && themesArray.length() > 0) { "该扩展未声明任何配色主题" }
    require(themesArray.length() <= VSIX_MAX_THEMES) { "单个扩展的主题数量超过上限（最多 $VSIX_MAX_THEMES 套）" }

    val parsedCache = mutableMapOf<String, JSONObject>()

    fun loadThemeWithIncludes(
        path: String,
        visited: Set<String>,
        depth: Int,
    ): JSONObject {
        checkActive()
        require(depth <= VSIX_MAX_INCLUDE_DEPTH && path !in visited) { "主题 include 链过深或存在循环：$path" }
        val parsed =
            parsedCache.getOrPut(path) {
                val raw = requireNotNull(jsonEntries[path]) { "找不到主题文件：$path" }
                parseColorThemeJson(raw).also {
                    require(!it.has("format") && !it.has("specVersion")) { HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE }
                }
            }
        if (!parsed.has("include")) return parsed
        val rawInclude = parsed.opt("include") as? String ?: throw IllegalArgumentException("非法的主题 include 引用：$path")
        val include = rawInclude.trim()
        if (include.isEmpty()) return parsed
        val baseDir = path.substringBeforeLast('/', "extension")
        val parentPath = resolveRelativePath(baseDir, include)
        val parent = loadThemeWithIncludes(parentPath, visited + path, depth + 1)
        return mergeThemeJsonObjects(parent, parsed)
    }

    val variants = mutableListOf<ExtractedVsCodeThemeVariant>()
    for (i in 0 until themesArray.length()) {
        checkActive()
        val decl = themesArray.optJSONObject(i) ?: continue
        val relPath = (decl.opt("path") as? String)?.trim().orEmpty()
        if (relPath.isEmpty()) continue
        val resolvedPath = resolveRelativePath("extension", relPath)
        val themeJson = loadThemeWithIncludes(resolvedPath, emptySet(), 0)
        val rawLabel =
            (decl.opt("label") as? String)?.takeIf { sanitizeSingleLine(it, THEME_MAX_NAME_CHARS).isNotEmpty() }
                ?: (themeJson.opt("name") as? String)
        val label = sanitizeThemeDisplayName(rawLabel, fallback = "$fallbackPrefix #${i + 1}")
        val uiTheme = (decl.opt("uiTheme") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val (isDark, tokens) = parseVsCodeColorObject(themeJson, uiThemeHint = uiTheme)
        variants.add(ExtractedVsCodeThemeVariant(label = label, isDark = isDark, tokens = tokens))
    }
    require(variants.isNotEmpty()) { "未能解析出有效的 VS Code 主题配色" }

    val foldedPacks = foldVsCodeVariantsIntoPacks(displayName, variants)
    return VsCodeImportResult(
        extensionId = extensionId,
        displayName = displayName,
        foldedPacks = foldedPacks,
        variants = variants,
    )
}

/**
 * Folds light and dark variants from one VS Code extension into cohesive dual-mode [HermesThemePackSpec] packs.
 */
private fun foldVsCodeVariantsIntoPacks(
    displayName: String,
    variants: List<ExtractedVsCodeThemeVariant>,
): List<HermesThemePackSpec> {
    val lights = variants.filter { !it.isDark }
    val darks = variants.filter { it.isDark }

    if (lights.isNotEmpty() && darks.isNotEmpty()) {
        val primary =
            HermesThemePackSpec(
                name = displayName,
                themeMode = HermesThemeMode.System,
                customLight = lights.first().tokens,
                customDark = darks.first().tokens,
                source = "vscode-marketplace",
            )
        if (lights.size == 1 && darks.size == 1) return listOf(primary)
        val extra = mutableListOf(primary)
        for (variant in variants) {
            extra.add(
                HermesThemePackSpec(
                    name = variant.label,
                    themeMode = if (variant.isDark) HermesThemeMode.Dark else HermesThemeMode.Light,
                    customLight = if (variant.isDark) lights.first().tokens else variant.tokens,
                    customDark = if (variant.isDark) variant.tokens else darks.first().tokens,
                    source = "vscode-marketplace",
                ),
            )
        }
        return extra.distinct()
    }

    return variants.map { variant ->
        HermesThemePackSpec(
            name = variant.label,
            themeMode = if (variant.isDark) HermesThemeMode.Dark else HermesThemeMode.Light,
            customLight = if (variant.isDark) null else variant.tokens,
            customDark = if (variant.isDark) variant.tokens else null,
            source = "vscode-marketplace",
        )
    }
}

/**
 * Official VS Code Marketplace gallery query + bounded `.vsix` downloader.
 */
internal class VsCodeMarketplaceClient(
    private val http: OkHttpClient = sharedHttpClient,
    private val galleryEndpoint: HttpUrl = MARKETPLACE_GALLERY_URL.toHttpUrl(),
    private val allowLoopbackHttp: Boolean = false,
    internal val services: ServiceAvailability = ServiceAvailability(),
    private val resources: (() -> Resources)? = null,
) {
    internal val galleryTarget: ServiceTarget = ServiceTarget.phone(ServiceId.VISUALSTUDIO_GALLERY, ServiceAction.DISCOVER)

    private val baseSafeHttp: OkHttpClient =
        http
            .newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .followRedirects(true)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()

    private val galleryHttp: OkHttpClient =
        baseSafeHttp.newBuilder().callTimeout(30, TimeUnit.SECONDS).build()

    private val downloadHttp: OkHttpClient =
        baseSafeHttp.newBuilder().callTimeout(120, TimeUnit.SECONDS).build()

    internal fun downloadTarget(item: VsCodeMarketplaceThemeItem): ServiceTarget =
        ServiceTarget.phone(
            ServiceId.VISUALSTUDIO_VSIX,
            ServiceAction.DOWNLOAD,
            ServiceScope.of(item.extensionId, item.version),
        )

    internal fun withServices(services: ServiceAvailability): VsCodeMarketplaceClient =
        if (this.services === services) {
            this
        } else {
            VsCodeMarketplaceClient(
                http = http,
                galleryEndpoint = galleryEndpoint,
                allowLoopbackHttp = allowLoopbackHttp,
                services = services,
                resources = resources,
            )
        }

    private fun isAllowedUrl(url: HttpUrl): Boolean {
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
        return url.isHttps || (allowLoopbackHttp && (url.host == "127.0.0.1" || url.host == "localhost"))
    }

    suspend fun searchThemes(
        query: String,
        pageSize: Int = 20,
        manual: Boolean = true,
    ): List<VsCodeMarketplaceThemeItem> =
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            require(isAllowedUrl(galleryEndpoint)) { "仅允许通过 HTTPS 访问 Marketplace" }
            val cleanQuery = sanitizeSingleLine(query, MARKETPLACE_MAX_QUERY_CHARS)
            val boundedSize = pageSize.coerceIn(1, 50)
            val criteria =
                JSONArray()
                    .put(JSONObject().put("filterType", 5).put("value", "Themes"))
                    .put(JSONObject().put("filterType", 8).put("value", "Microsoft.VisualStudio.Code"))
            if (cleanQuery.isNotEmpty()) {
                criteria.put(JSONObject().put("filterType", 10).put("value", cleanQuery))
            }
            val payload =
                JSONObject()
                    .put(
                        "filters",
                        JSONArray().put(
                            JSONObject()
                                .put("criteria", criteria)
                                .put("pageNumber", 1)
                                .put("pageSize", boundedSize)
                                .put("sortBy", if (cleanQuery.isEmpty()) 4 else 0)
                                .put("sortOrder", 0),
                        ),
                    ).put("assetTypes", JSONArray().put(VSIX_ASSET_TYPE).put(VSIX_ICON_ASSET_TYPE))
                    .put("flags", 914)

            val request =
                Request
                    .Builder()
                    .url(galleryEndpoint)
                    .header("Accept", MARKETPLACE_ACCEPT)
                    .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()

            services.requireRead(galleryTarget, manual = manual)
            val call = galleryHttp.observing(services, galleryTarget).newCall(request)
            var receivedHeaders = false
            val body =
                try {
                    call.consumeRead { response ->
                        receivedHeaders = true
                        if (call.isCanceled()) throw CancellationException("已取消搜索")
                        if (response.isRedirect) {
                            throw VsCodeMarketplaceException(
                                issue = ServiceIssue.INVALID_RESPONSE,
                                message = "Marketplace 搜索拒绝降级或跨协议重定向（HTTP ${response.code}）。",
                                httpCode = response.code,
                                retryable = false,
                            )
                        }
                        if (!response.isSuccessful) {
                            val retryAfterMs =
                                if (response.code == 429 || response.code == 503) {
                                    retryAfterMillis(response.header("Retry-After"), response.header("Date"))
                                } else {
                                    null
                                }
                            throw marketplaceHttpException(
                                action = "搜索",
                                code = response.code,
                                retryAtMs = services.state(galleryTarget).retryAtMs,
                                retryAfterMs = retryAfterMs,
                                resources = resources?.invoke(),
                            )
                        }
                        if (!isAllowedUrl(response.request.url)) {
                            throw VsCodeMarketplaceException(
                                issue = ServiceIssue.TLS,
                                message = "拒绝非 HTTPS 重定向访问 Marketplace。",
                                retryable = false,
                            )
                        }
                        response.body
                            .byteStream()
                            .readBoundedWithCancel(
                                limit = MARKETPLACE_MAX_RESPONSE_BYTES,
                                isCancelled = { call.isCanceled() || !services.isCurrent(galleryTarget) },
                                onExceeded = {
                                    VsCodeMarketplaceException(
                                        issue = ServiceIssue.INVALID_RESPONSE,
                                        message = "Marketplace 响应超过 4 MiB 限制，请缩小搜索范围后重试。",
                                        retryable = false,
                                    )
                                },
                            ).decodeToString()
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: VsCodeMarketplaceException) {
                    throw error
                } catch (error: IOException) {
                    currentCoroutineContext().ensureActive()
                    val issue = transportIssue(error, opened = receivedHeaders) ?: ServiceIssue.CONNECTION
                    throw VsCodeMarketplaceException(
                        issue = issue,
                        message = resources?.invoke()?.let { connectionProblem(it, issue) } ?: issue.name,
                        retryAtMs = services.state(galleryTarget).retryAtMs,
                        cause = error,
                    )
                }
            currentCoroutineContext().ensureActive()
            if (!services.isCurrent(galleryTarget)) throw CancellationException("读取范围已变化")
            val items = withContext(Dispatchers.Default) { parseMarketplaceResults(body) }
            currentCoroutineContext().ensureActive()
            if (!services.isCurrent(galleryTarget)) throw CancellationException("读取范围已变化")
            items
        }

    suspend fun downloadAndImport(
        item: VsCodeMarketplaceThemeItem,
        manual: Boolean = true,
    ): VsCodeImportResult =
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val url = item.vsixUrl.trim().toHttpUrlOrNull() ?: throw IllegalArgumentException("主题包下载地址无效")
            require(isAllowedUrl(url)) { "仅允许通过 HTTPS 下载 VSIX 主题包" }

            val request =
                Request
                    .Builder()
                    .url(url)
                    .get()
                    .build()
            val target = downloadTarget(item)
            services.requireRead(target, manual = manual)
            val call = downloadHttp.observing(services, target).newCall(request)
            var receivedHeaders = false
            val archiveBytes =
                try {
                    call.consumeRead { response ->
                        receivedHeaders = true
                        if (call.isCanceled()) throw CancellationException("已取消下载")
                        if (response.isRedirect) {
                            throw VsCodeMarketplaceException(
                                issue = ServiceIssue.INVALID_RESPONSE,
                                message = "VSIX 下载拒绝降级或跨协议重定向（HTTP ${response.code}）。",
                                httpCode = response.code,
                                retryable = false,
                            )
                        }
                        if (!response.isSuccessful) {
                            val retryAfterMs =
                                if (response.code == 429 || response.code == 503) {
                                    retryAfterMillis(response.header("Retry-After"), response.header("Date"))
                                } else {
                                    null
                                }
                            throw marketplaceHttpException(
                                action = "下载",
                                code = response.code,
                                retryAtMs = services.state(target).retryAtMs,
                                retryAfterMs = retryAfterMs,
                                resources = resources?.invoke(),
                            )
                        }
                        if (!isAllowedUrl(response.request.url)) {
                            throw VsCodeMarketplaceException(
                                issue = ServiceIssue.TLS,
                                message = "拒绝非 HTTPS 重定向下载 VSIX。",
                                retryable = false,
                            )
                        }
                        val declaredLength = response.body.contentLength()
                        if (declaredLength > VSIX_MAX_ARCHIVE_BYTES) {
                            throw VsCodeMarketplaceException(
                                issue = ServiceIssue.REJECTED,
                                message = "VSIX 文件超过 40 MiB 限制，无法导入。",
                                retryable = false,
                            )
                        }
                        response.body
                            .byteStream()
                            .readBoundedWithCancel(
                                limit = VSIX_MAX_ARCHIVE_BYTES.toInt(),
                                isCancelled = { call.isCanceled() || !services.isCurrent(target) },
                                onExceeded = {
                                    VsCodeMarketplaceException(
                                        issue = ServiceIssue.REJECTED,
                                        message = "VSIX 文件超过 40 MiB 限制，无法导入。",
                                        retryable = false,
                                    )
                                },
                            )
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: VsCodeMarketplaceException) {
                    throw error
                } catch (error: IOException) {
                    currentCoroutineContext().ensureActive()
                    val issue = transportIssue(error, opened = receivedHeaders) ?: ServiceIssue.CONNECTION
                    throw VsCodeMarketplaceException(
                        issue = issue,
                        message = resources?.invoke()?.let { connectionProblem(it, issue) } ?: issue.name,
                        retryAtMs = services.state(target).retryAtMs,
                        cause = error,
                    )
                }
            currentCoroutineContext().ensureActive()
            if (!services.isCurrent(target)) throw CancellationException("读取范围已变化")
            val result =
                withContext(Dispatchers.Default) {
                    val parseContext = currentCoroutineContext()
                    importVsixArchive(archiveBytes, sourceExtensionId = item.extensionId) {
                        parseContext.ensureActive()
                    }
                }
            currentCoroutineContext().ensureActive()
            if (!services.isCurrent(target)) throw CancellationException("读取范围已变化")
            result
        }

    companion object {
        private val sharedHttpClient: OkHttpClient by lazy {
            OkHttpClient
                .Builder()
                .cookieJar(CookieJar.NO_COOKIES)
                .authenticator(Authenticator.NONE)
                .proxyAuthenticator(Authenticator.NONE)
                .followRedirects(true)
                .followSslRedirects(false)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .build()
        }

        val shared: VsCodeMarketplaceClient by lazy { VsCodeMarketplaceClient(http = sharedHttpClient) }

        internal fun parseMarketplaceResults(rawJson: String): List<VsCodeMarketplaceThemeItem> {
            val root =
                try {
                    JSONObject(rawJson)
                } catch (error: JSONException) {
                    throw VsCodeMarketplaceException(
                        issue = ServiceIssue.INVALID_RESPONSE,
                        message = "Marketplace 返回的数据格式无法识别，请稍后重试。",
                        cause = error,
                    )
                }
            val extensions =
                root
                    .optJSONArray("results")
                    ?.optJSONObject(0)
                    ?.optJSONArray("extensions")
                    ?: return emptyList()
            return buildList {
                val seenIds = mutableSetOf<String>()
                for (i in 0 until extensions.length()) {
                    if (size >= MARKETPLACE_MAX_RESULTS) break
                    val ext = extensions.optJSONObject(i) ?: continue
                    val publisher =
                        sanitizeSingleLine(
                            ext.optJSONObject("publisher")?.opt("publisherName") as? String,
                            MARKETPLACE_MAX_PUBLISHER_CHARS,
                        )
                    val name = sanitizeSingleLine(ext.opt("extensionName") as? String, THEME_MAX_NAME_CHARS)
                    if (publisher.isEmpty() || name.isEmpty()) continue
                    val extensionId = "$publisher.$name"
                    if (!seenIds.add(extensionId)) continue
                    val versions = ext.optJSONArray("versions") ?: continue
                    var version = ""
                    var vsixUrl: String? = null
                    var iconUrl: String? = null
                    for (v in 0 until versions.length()) {
                        val candidate = versions.optJSONObject(v) ?: continue
                        val files = candidate.optJSONArray("files") ?: continue
                        var candidateVsix: String? = null
                        var candidateIcon: String? = null
                        for (j in 0 until files.length()) {
                            val file = files.optJSONObject(j) ?: continue
                            when (file.opt("assetType") as? String) {
                                VSIX_ASSET_TYPE -> {
                                    val parsed = (file.opt("source") as? String)?.trim()?.toHttpUrlOrNull()
                                    if (parsed != null && parsed.username.isEmpty() && parsed.password.isEmpty()) {
                                        candidateVsix = parsed.toString()
                                    }
                                }
                                VSIX_ICON_ASSET_TYPE -> {
                                    val parsed = (file.opt("source") as? String)?.trim()?.toHttpUrlOrNull()
                                    if (parsed != null && parsed.isHttps && parsed.username.isEmpty() && parsed.password.isEmpty()) {
                                        candidateIcon = parsed.toString()
                                    }
                                }
                            }
                        }
                        if (candidateVsix != null) {
                            version = sanitizeSingleLine(candidate.opt("version") as? String, MARKETPLACE_MAX_VERSION_CHARS)
                            vsixUrl = candidateVsix
                            iconUrl = candidateIcon
                            break
                        }
                    }
                    if (vsixUrl == null) continue
                    var installs = 0L
                    var rating = 0.0
                    val stats = ext.optJSONArray("statistics")
                    if (stats != null) {
                        for (j in 0 until stats.length()) {
                            val stat = stats.optJSONObject(j) ?: continue
                            val value = stat.optDouble("value", Double.NaN)
                            if (!value.isFinite() || value < 0.0) continue
                            when (stat.opt("statisticName") as? String) {
                                "install" -> installs = value.toLong()
                                "averagerating" -> rating = value.coerceIn(0.0, 5.0)
                            }
                        }
                    }
                    add(
                        VsCodeMarketplaceThemeItem(
                            extensionId = extensionId,
                            publisher = publisher,
                            extensionName = name,
                            displayName = sanitizeThemeDisplayName(ext.opt("displayName") as? String, fallback = name),
                            description = sanitizeSingleLine(ext.opt("shortDescription") as? String, MARKETPLACE_MAX_DESCRIPTION_CHARS),
                            version = version,
                            installCount = installs,
                            averageRating = rating,
                            vsixUrl = vsixUrl,
                            iconUrl = iconUrl,
                        ),
                    )
                }
            }
        }
    }
}
