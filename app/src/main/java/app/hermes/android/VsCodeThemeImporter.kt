package app.hermes.android

import androidx.compose.runtime.Immutable
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/** Upstream bounds from `electron/vscode-marketplace.ts` (zero JS execution, pure ZIP inspection). */
internal const val VSIX_MAX_ARCHIVE_BYTES: Long = 40L * 1024 * 1024
internal const val VSIX_MAX_ENTRY_BYTES: Int = 16 * 1024 * 1024
internal const val VSIX_MAX_THEMES: Int = 64
internal const val VSIX_MAX_TOTAL_THEME_BYTES: Long = 64L * 1024 * 1024
internal const val VSIX_MAX_ENTRIES: Int = 2048
private const val VSIX_MAX_INCLUDE_DEPTH = 4
private const val MARKETPLACE_MAX_RESPONSE_BYTES: Int = 4 * 1024 * 1024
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

/**
 * Strips JSONC comments (`//`, `/* ... */`) and trailing commas while preserving quoted strings
 * (such as `https://...` URLs inside JSON values).
 */
internal fun stripJsoncCommentsAndTrailingCommas(input: String): String {
    val noComments = StringBuilder(input.length)
    var i = 0
    var inString = false
    var escaped = false
    while (i < input.length) {
        val ch = input[i]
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
        if (ch == '/' && i + 1 < input.length && input[i + 1] == '/') {
            i += 2
            while (i < input.length && input[i] != '\n') i++
            continue
        }
        if (ch == '/' && i + 1 < input.length && input[i + 1] == '*') {
            i += 2
            while (i + 1 < input.length && !(input[i] == '*' && input[i + 1] == '/')) i++
            i = (i + 2).coerceAtMost(input.length)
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
            val raw = colors.optString(key, "")
            if (raw.isNotEmpty()) {
                parseHexArgb(raw, rgbaOrder = true)?.let { return it }
            }
        }
        return null
    }

    val explicitType = json.optString("type", "").lowercase(Locale.ROOT)
    val rawEditorBg = rawColorOf("editor.background")
    val provisionalDark =
        when {
            uiThemeHint == "vs" || uiThemeHint == "hc-light" -> false
            uiThemeHint == "vs-dark" || uiThemeHint == "hc-black" -> true
            explicitType == "light" || explicitType == "hclight" -> false
            explicitType == "dark" || explicitType == "hcdark" -> true
            rawEditorBg != null -> argbToOklch(resolveOpaqueColor(rawEditorBg, 0xFF1E1E1E.toInt())).l < 0.54
            else -> true
        }

    val fallback = HermesThemePack.Window.skin(provisionalDark)
    val bg = rawEditorBg?.let { resolveOpaqueColor(it, fallback.bgPrimary) } ?: fallback.bgPrimary
    val isDark =
        when {
            uiThemeHint == "vs" || uiThemeHint == "hc-light" -> false
            uiThemeHint == "vs-dark" || uiThemeHint == "hc-black" -> true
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
    require(rawJson.encodeToByteArray().size in 2..VSIX_MAX_ENTRY_BYTES) { "主题 JSON 体积超出限制" }
    return StrictJsonReader(stripJsoncCommentsAndTrailingCommas(rawJson)).read() as JSONObject
}

internal fun importVsCodeThemeObject(
    json: JSONObject,
    fallbackName: String,
): HermesThemePackSpec {
    val name =
        json
            .optString("name", "")
            .trim()
            .ifEmpty { fallbackName }
            .take(128)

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
): VsCodeImportResult {
    require(bytes.size.toLong() in 22L..VSIX_MAX_ARCHIVE_BYTES) { "VSIX 归档超过 40 MiB 限制或格式无效" }

    val jsonEntries = linkedMapOf<String, String>()
    var totalUncompressedBytes = 0L
    var entryCount = 0

    ZipInputStream(bytes.inputStream()).use { zip ->
        val buffer = ByteArray(8192)
        while (true) {
            val entry = zip.nextEntry ?: break
            entryCount++
            require(entryCount <= VSIX_MAX_ENTRIES) { "VSIX 压缩包条目数超过上限（最多 $VSIX_MAX_ENTRIES 项）" }
            if (entry.isDirectory) {
                zip.closeEntry()
                continue
            }
            val safePath = normalizeZipEntryPath(entry.name)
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
            val out = ByteArrayOutputStream()
            var entryBytes = 0
            while (true) {
                val n = zip.read(buffer)
                if (n < 0) break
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

    val packageRaw = requireNotNull(jsonEntries["extension/package.json"]) { "VSIX 缺少 extension/package.json" }
    val packageJson = JSONObject(stripJsoncCommentsAndTrailingCommas(packageRaw))
    val publisher = packageJson.optString("publisher", "vscode").trim().ifEmpty { "vscode" }
    val pkgName = packageJson.optString("name", "theme").trim().ifEmpty { "theme" }
    val extensionId = sourceExtensionId?.takeIf { it.isNotBlank() } ?: "$publisher.$pkgName"
    val displayName = packageJson.optString("displayName", "").trim().ifEmpty { pkgName }

    val themesArray = packageJson.optJSONObject("contributes")?.optJSONArray("themes")
    require(themesArray != null && themesArray.length() > 0) { "该扩展未声明任何配色主题" }
    require(themesArray.length() <= VSIX_MAX_THEMES) { "单个扩展的主题数量超过上限（最多 $VSIX_MAX_THEMES 套）" }

    fun loadThemeWithIncludes(
        path: String,
        visited: Set<String>,
        depth: Int,
    ): JSONObject {
        require(depth <= VSIX_MAX_INCLUDE_DEPTH && path !in visited) { "主题 include 链过深或存在循环：$path" }
        val raw = requireNotNull(jsonEntries[path]) { "找不到主题文件：$path" }
        val parsed = parseColorThemeJson(raw)
        require(!parsed.has("format") && !parsed.has("specVersion")) { HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE }
        val include = parsed.optString("include", "").trim()
        if (include.isEmpty()) return parsed
        val baseDir = path.substringBeforeLast('/', "extension")
        val parentPath = resolveRelativePath(baseDir, include)
        val parent = loadThemeWithIncludes(parentPath, visited + path, depth + 1)
        return mergeThemeJsonObjects(parent, parsed)
    }

    val variants = mutableListOf<ExtractedVsCodeThemeVariant>()
    for (i in 0 until themesArray.length()) {
        val decl = themesArray.optJSONObject(i) ?: continue
        val relPath = decl.optString("path", "").trim()
        if (relPath.isEmpty()) continue
        val resolvedPath = resolveRelativePath("extension", relPath)
        val themeJson = loadThemeWithIncludes(resolvedPath, emptySet(), 0)
        val label =
            decl
                .optString("label", "")
                .trim()
                .ifEmpty { themeJson.optString("name", "").trim() }
                .ifEmpty { "$displayName #${i + 1}" }
        val uiTheme = decl.optString("uiTheme", "").trim().takeIf { it.isNotEmpty() }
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
    http: OkHttpClient = sharedHttpClient,
    private val galleryEndpoint: HttpUrl = MARKETPLACE_GALLERY_URL.toHttpUrl(),
    private val allowLoopbackHttp: Boolean = false,
    private val services: ServiceAvailability = ServiceAvailability(),
) {
    private val gallery = ServiceTarget.phone(ServiceId.VISUALSTUDIO_GALLERY, ServiceAction.DISCOVER)

    private val safeHttp: OkHttpClient =
        http
            .newBuilder()
            .followRedirects(true)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()

    private fun isAllowedUrl(url: HttpUrl): Boolean =
        url.isHttps || (allowLoopbackHttp && (url.host == "127.0.0.1" || url.host == "localhost"))

    suspend fun searchThemes(
        query: String,
        pageSize: Int = 20,
    ): List<VsCodeMarketplaceThemeItem> =
        withContext(Dispatchers.IO) {
            require(isAllowedUrl(galleryEndpoint)) { "仅允许通过 HTTPS 访问 Marketplace" }
            val boundedSize = pageSize.coerceIn(1, 50)
            val criteria =
                JSONArray()
                    .put(JSONObject().put("filterType", 5).put("value", "Themes"))
                    .put(JSONObject().put("filterType", 8).put("value", "Microsoft.VisualStudio.Code"))
            if (query.isNotBlank()) {
                criteria.put(JSONObject().put("filterType", 10).put("value", query.trim()))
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
                                .put("sortBy", if (query.isBlank()) 4 else 0)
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

            services.requireRead(gallery, manual = true)
            safeHttp.observing(services, gallery).newCall(request).consumeRead { response ->
                if (!response.isSuccessful) throw IOException("Marketplace 请求失败（HTTP ${response.code}）")
                require(isAllowedUrl(response.request.url)) { "拒绝非 HTTPS 重定向" }
                val body =
                    response.body
                        .byteStream()
                        .boundedBytes(MARKETPLACE_MAX_RESPONSE_BYTES)
                        .decodeToString()
                parseMarketplaceResults(body)
            }
        }

    suspend fun downloadAndImport(item: VsCodeMarketplaceThemeItem): VsCodeImportResult =
        withContext(Dispatchers.IO) {
            val url = item.vsixUrl.toHttpUrl()
            require(isAllowedUrl(url)) { "仅允许通过 HTTPS 下载 VSIX 主题包" }

            val request =
                Request
                    .Builder()
                    .url(url)
                    .get()
                    .build()
            val target = ServiceTarget.phone(
                ServiceId.VISUALSTUDIO_VSIX,
                ServiceAction.DOWNLOAD,
                ServiceScope.of(item.extensionId, item.version),
            )
            services.requireRead(target, manual = true)
            safeHttp.observing(services, target).newCall(request).consumeRead { response ->
                if (response.isRedirect) throw IOException("VSIX 下载拒绝降级或跨协议重定向（HTTP ${response.code}）")
                if (!response.isSuccessful) throw IOException("VSIX 下载失败（HTTP ${response.code}）")
                require(isAllowedUrl(response.request.url)) { "拒绝非 HTTPS 重定向下载 VSIX" }
                val declaredLength = response.body.contentLength()
                if (declaredLength > VSIX_MAX_ARCHIVE_BYTES) {
                    throw IOException("VSIX 文件超过 40 MiB 限制")
                }
                val stream = response.body.byteStream()
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var readTotal = 0L
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    readTotal += n
                    if (readTotal > VSIX_MAX_ARCHIVE_BYTES) {
                        throw IOException("VSIX 文件超过 40 MiB 限制")
                    }
                    out.write(buf, 0, n)
                }
                importVsixArchive(out.toByteArray(), sourceExtensionId = item.extensionId)
            }
        }

    companion object {
        private val sharedHttpClient: OkHttpClient by lazy {
            OkHttpClient
                .Builder()
                .followRedirects(true)
                .followSslRedirects(false)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .build()
        }

        val shared: VsCodeMarketplaceClient by lazy { VsCodeMarketplaceClient(http = sharedHttpClient) }

        internal fun parseMarketplaceResults(rawJson: String): List<VsCodeMarketplaceThemeItem> {
            val root = JSONObject(rawJson)
            val extensions =
                root
                    .optJSONArray("results")
                    ?.optJSONObject(0)
                    ?.optJSONArray("extensions")
                    ?: return emptyList()
            return buildList {
                for (i in 0 until extensions.length()) {
                    val ext = extensions.optJSONObject(i) ?: continue
                    val publisher = ext.optJSONObject("publisher")?.optString("publisherName", "").orEmpty()
                    val name = ext.optString("extensionName", "")
                    if (publisher.isEmpty() || name.isEmpty()) continue
                    val versions = ext.optJSONArray("versions") ?: continue
                    val latest = versions.optJSONObject(0) ?: continue
                    val version = latest.optString("version", "")
                    val files = latest.optJSONArray("files") ?: continue
                    var vsixUrl: String? = null
                    var iconUrl: String? = null
                    for (j in 0 until files.length()) {
                        val file = files.optJSONObject(j) ?: continue
                        when (file.optString("assetType")) {
                            VSIX_ASSET_TYPE -> vsixUrl = file.optString("source").takeIf { it.isNotBlank() }
                            VSIX_ICON_ASSET_TYPE -> iconUrl = file.optString("source").takeIf { it.isNotBlank() }
                        }
                    }
                    if (vsixUrl == null) continue
                    var installs = 0L
                    var rating = 0.0
                    val stats = ext.optJSONArray("statistics")
                    if (stats != null) {
                        for (j in 0 until stats.length()) {
                            val stat = stats.optJSONObject(j) ?: continue
                            when (stat.optString("statisticName")) {
                                "install" -> installs = stat.optDouble("value", 0.0).toLong()
                                "averagerating" -> rating = stat.optDouble("value", 0.0)
                            }
                        }
                    }
                    add(
                        VsCodeMarketplaceThemeItem(
                            extensionId = "$publisher.$name",
                            publisher = publisher,
                            extensionName = name,
                            displayName = ext.optString("displayName", name).ifBlank { name },
                            description = ext.optString("shortDescription", ""),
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
