package app.hermes.android

import androidx.compose.runtime.Immutable
import app.hermes.android.designsystem.HermesBubbleShapeStyle
import app.hermes.android.designsystem.HermesDarkBase
import app.hermes.android.designsystem.HermesDensity
import app.hermes.android.designsystem.HermesFontFamilyMode
import app.hermes.android.designsystem.HermesReadingSize
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWallpaperAreasState
import app.hermes.android.designsystem.HermesWallpaperKind
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal const val MAX_WALL_IMAGE = 6 * 1024 * 1024
private const val MAX_MANIFEST = 64 * 1024
internal const val MAX_THEME_BYTES = MAX_WALL_IMAGE + MAX_MANIFEST + 16 * 1024
private const val MANIFEST = "theme.json"
private const val PHOTO = "wallpaper.jpg"

internal enum class ThemeApplyScope(
    val tokenKey: String,
) {
    ColorOnly("color-only"),
    FullPack("full-pack"),
    ;

    companion object {
        fun fromTokenKey(raw: String?): ThemeApplyScope? = entries.firstOrNull { it.tokenKey == raw }
    }
}

internal enum class ThemeOriginKind(
    val tokenKey: String,
) {
    LocalPack("local-pack"),
    LocalVsix("local-vsix"),
    PastedJson("pasted-json"),
    Marketplace("marketplace"),
    SyncedSkin("synced-skin"),
    ;

    companion object {
        fun fromTokenKey(raw: String?): ThemeOriginKind? = entries.firstOrNull { it.tokenKey == raw }
    }
}

@Immutable
internal data class ThemeOrigin(
    val kind: ThemeOriginKind,
    val detail: String? = null,
) {
    fun label(): String =
        when (kind) {
            ThemeOriginKind.LocalPack -> "本地主题包"
            ThemeOriginKind.LocalVsix -> "本地 VSIX"
            ThemeOriginKind.PastedJson -> "粘贴 JSON"
            ThemeOriginKind.Marketplace ->
                detail?.takeIf { it.isNotBlank() }?.let { "商店 · $it" } ?: "VS Code 商店"
            ThemeOriginKind.SyncedSkin ->
                detail?.takeIf { it.isNotBlank() }?.let { "同步皮肤 · $it" } ?: "同步皮肤"
        }
}

internal class ThemeArchive(
    val pack: HermesThemePackSpec,
    val wallpaper: ByteArray?,
    val imageMissing: Boolean,
)

internal class ParsedThemeImport(
    val archives: List<ThemeArchive>,
    val scope: ThemeApplyScope,
    val origin: ThemeOrigin,
)

/** One schema for settings, the gallery and archives. Sharing a photo always requires opt-in. */
internal fun HermesThemePackSpec.toManifestJson(
    includePhoto: Boolean = false,
    local: Boolean = false,
): JSONObject {
    val omitPhoto = !includePhoto && !local && wallpaperKind == HermesWallpaperKind.Photo
    return JSONObject().apply {
        put("format", format)
        put("specVersion", specVersion)
        put("themePack", themePack.tokenKey)
        put("themeMode", themeMode.tokenKey)
        put("darkBase", darkBase.tokenKey)
        put("fontFamilyMode", fontFamilyMode.name)
        put("readingSize", readingSize.name)
        put("density", density.tokenKey)
        put("bubbleShapeStyle", bubbleShapeStyle.tokenKey)
        put("botBubbleEnabled", botBubbleEnabled)
        put("wallpaperKind", if (omitPhoto) HermesWallpaperKind.Plain.tokenKey else wallpaperKind.tokenKey)
        put(
            "wallpaperAreas",
            JSONObject()
                .put("chat", wallpaperAreas.chat)
                .put("messages", wallpaperAreas.messages)
                .put("workbench", wallpaperAreas.workbench)
                .put("settings", wallpaperAreas.settings),
        )
        put("wallpaperDimPercent", wallpaperDimPercent)
        put("wallpaperBlur", wallpaperBlur)
        put("wallpaperOpacityPercent", wallpaperOpacityPercent)
        put("wallpaperZoomPercent", wallpaperZoomPercent)
        put("wallpaperFocusLeftPercent", wallpaperFocusLeftPercent)
        put("wallpaperFocusTopPercent", wallpaperFocusTopPercent)
        if (omitPhoto) put("photoOmitted", true) else wallpaperSha256?.let { put("wallpaperSha256", it) }
        put("reduceMotion", reduceMotion)
        name?.let { put("name", it) }
        put("accent", accent.encode())
        put("tintBackground", tintBackground)
        put("source", source)
        skinEtag?.let { put("skinEtag", it) }
        customLight?.let { put("lightColors", it.toJson()) }
        customDark?.let { put("darkColors", it.toJson()) }
        if (local) installedKey?.let { put("installedKey", it) }
    }
}

/** Sort object keys so the identity depends on content, including the image digest, across devices. */
private fun canonicalThemeValue(value: Any): String =
    when (value) {
        is JSONObject ->
            value.keys().asSequence().sorted().joinToString(",", "{", "}") { key ->
                JSONObject.quote(key) + ":" + canonicalThemeValue(value.get(key))
            }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }

/** Stable deduplication key for color-only skins; ignores reading/font/motion/wallpaper/darkBase and untrusted source. */
internal fun HermesThemePackSpec.colorPaletteKey(): String {
    val canonical =
        JSONObject().apply {
            put("scope", ThemeApplyScope.ColorOnly.tokenKey)
            put("themePack", themePack.tokenKey)
            put("themeMode", themeMode.tokenKey)
            name?.let { put("name", it) }
            put("accent", accent.encode())
            put("tintBackground", tintBackground)
            skinEtag?.let { put("skinEtag", it) }
            customLight?.let { put("lightColors", it.toJson()) }
            customDark?.let { put("darkColors", it.toJson()) }
        }
    return phoneTextDigest(canonicalThemeValue(canonical))
}

internal fun HermesThemePackSpec.forInstallation(scope: ThemeApplyScope = ThemeApplyScope.FullPack): HermesThemePackSpec =
    when (scope) {
        ThemeApplyScope.FullPack -> {
            val content = canonicalThemeValue(toManifestJson(includePhoto = true))
            copy(installedKey = phoneTextDigest(content))
        }
        ThemeApplyScope.ColorOnly -> asColorOnlyPack().copy(installedKey = colorPaletteKey())
    }

private val localMetadataKeys = setOf("installedKey", "applyScope", "originKind", "originDetail")

private val manifestKeys =
    setOf(
        "format",
        "specVersion",
        "themePack",
        "themeMode",
        "darkBase",
        "fontFamilyMode",
        "readingSize",
        "density",
        "bubbleShapeStyle",
        "botBubbleEnabled",
        "wallpaperKind",
        "wallpaperAreas",
        "wallpaperDimPercent",
        "wallpaperBlur",
        "wallpaperOpacityPercent",
        "wallpaperZoomPercent",
        "wallpaperFocusLeftPercent",
        "wallpaperFocusTopPercent",
        "wallpaperSha256",
        "reduceMotion",
        "photoOmitted",
        "name",
        "accent",
        "tintBackground",
        "source",
        "skinEtag",
        "lightColors",
        "darkColors",
    )

private val areaKeys = setOf("chat", "messages", "workbench", "settings")

internal fun readThemeManifest(raw: String): JSONObject {
    require(raw.encodeToByteArray().size in 2..MAX_MANIFEST) { "主题配置体积超出限制" }
    return StrictJsonReader(raw, maxDepth = 4, maxKeys = 64, maxItems = 0).read() as JSONObject
}

private fun JSONObject.text(
    key: String,
    default: String? = null,
): String {
    val raw =
        if (has(key)) {
            get(key) as? String ?: throw IllegalArgumentException("主题字段 $key 类型无效")
        } else {
            requireNotNull(default)
        }
    return raw.trim().also { require(it.isNotEmpty() && it.length <= 128) { "主题字段 $key 内容无效" } }
}

private fun JSONObject.exactText(
    key: String,
    default: String? = null,
): String {
    val raw =
        if (has(key)) {
            get(key) as? String ?: throw IllegalArgumentException("主题字段 $key 类型无效")
        } else {
            requireNotNull(default)
        }
    require(raw.isNotEmpty() && raw.length <= 128) { "主题字段 $key 内容无效" }
    return raw
}

private fun JSONObject.flag(
    key: String,
    default: Boolean = false,
): Boolean =
    if (has(key)) {
        get(key) as? Boolean ?: throw IllegalArgumentException("主题字段 $key 类型无效")
    } else {
        default
    }

private fun JSONObject.number(
    key: String,
    default: Int,
): Int =
    if (has(key)) {
        get(key) as? Int ?: throw IllegalArgumentException("主题字段 $key 类型无效")
    } else {
        default
    }

private fun JSONObject.colors(
    key: String,
    pack: HermesThemePack,
    dark: Boolean,
): ThemeColorTokens? {
    if (!has(key)) return null
    val colors = get(key) as? JSONObject ?: throw IllegalArgumentException("主题配色格式无效")
    require(colors.length() > 0) { "主题配色不能为空" }
    require(
        colors.keys().asSequence().all { token ->
            val hex = colors.get(token) as? String ?: return@all false
            token in ThemeColorTokens.CANONICAL_KEYS && hex.length == 7 && isValidHexRgb(hex)
        },
    ) { "主题配色包含无效字段或色值" }
    return ThemeColorTokens.fromJson(colors, pack.skin(dark))
}

internal fun readThemeText(raw: String): ThemeArchive {
    val manifest = readThemeManifest(raw)
    return ThemeArchive(decodeThemeManifest(manifest), null, manifest.flag("photoOmitted"))
}

internal fun decodeThemeManifest(
    obj: JSONObject,
    local: Boolean = false,
    wallpaper: ByteArray? = null,
): HermesThemePackSpec {
    require(HermesThemePackSpec.validateFormat(obj.opt("format") as? String, obj.opt("specVersion") as? Int)) {
        HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE
    }
    require(obj.keys().asSequence().all { it in manifestKeys || (local && it in localMetadataKeys) }) { "主题包包含未受支持的字段" }
    val paletteKey = obj.exactText("themePack", "window")
    val palette =
        HermesThemePack.entries.firstOrNull { it.tokenKey == paletteKey }
            ?: throw IllegalArgumentException("主题色板不受支持")
    val themeModeKey = obj.exactText("themeMode", "system")
    val themeMode =
        HermesThemeMode.entries.firstOrNull { it.tokenKey == themeModeKey }
            ?: throw IllegalArgumentException("明暗模式不受支持")
    val darkBaseKey = obj.exactText("darkBase", "std")
    val darkBase =
        HermesDarkBase.entries.firstOrNull { it.tokenKey == darkBaseKey }
            ?: throw IllegalArgumentException("深色底色不受支持")
    val fontFamilyKey = obj.exactText("fontFamilyMode", "SystemSans")
    val fontFamilyMode =
        HermesFontFamilyMode.entries.firstOrNull { it.name == fontFamilyKey }
            ?: throw IllegalArgumentException("字体配置不受支持")
    val readingSizeKey = obj.exactText("readingSize", "Standard")
    val readingSize =
        HermesReadingSize.entries.firstOrNull { it.name == readingSizeKey }
            ?: throw IllegalArgumentException("字号配置不受支持")
    val densityKey = obj.exactText("density", "std")
    val density =
        HermesDensity.entries.firstOrNull { it.tokenKey == densityKey }
            ?: throw IllegalArgumentException("内容密度不受支持")
    val bubbleShapeKey = obj.exactText("bubbleShapeStyle", "rounded")
    val bubbleShapeStyle =
        HermesBubbleShapeStyle.entries.firstOrNull { it.tokenKey == bubbleShapeKey }
            ?: throw IllegalArgumentException("气泡形状不受支持")
    val accent =
        if (obj.has("accent")) {
            val rawAccent = obj.get("accent") as? String ?: throw IllegalArgumentException("主题强调色格式无效")
            requireNotNull(AccentSelection.parseOrNull(rawAccent)) { "主题强调色格式无效" }
        } else {
            AccentSelection.ThemeDefault
        }
    val areas =
        if (obj.has("wallpaperAreas")) {
            obj.get("wallpaperAreas") as? JSONObject ?: throw IllegalArgumentException("壁纸区域格式无效")
        } else {
            JSONObject()
        }
    require(areas.keys().asSequence().all { it in areaKeys }) { "壁纸区域包含未受支持的字段" }
    val sha = if (obj.has("wallpaperSha256")) obj.exactText("wallpaperSha256") else null
    if (!local) require(sha == wallpaper?.let(::imageDigest)) { "壁纸校验失败" }
    val wallKey = obj.exactText("wallpaperKind", "plain")
    val wall =
        HermesWallpaperKind.entries.firstOrNull { it.tokenKey == wallKey }
            ?: throw IllegalArgumentException("壁纸类型不受支持")
    require(!obj.flag("photoOmitted") || wall == HermesWallpaperKind.Plain) { "壁纸配置冲突" }
    return HermesThemePackSpec(
        themePack = palette,
        themeMode = themeMode,
        darkBase = darkBase,
        fontFamilyMode = fontFamilyMode,
        readingSize = readingSize,
        density = density,
        bubbleShapeStyle = bubbleShapeStyle,
        botBubbleEnabled = obj.flag("botBubbleEnabled"),
        wallpaperKind = wall,
        wallpaperAreas =
            HermesWallpaperAreasState(
                chat = areas.flag("chat", true),
                messages = areas.flag("messages", true),
                workbench = areas.flag("workbench"),
                settings = areas.flag("settings"),
            ),
        wallpaperDimPercent = obj.number("wallpaperDimPercent", 40),
        wallpaperBlur = obj.number("wallpaperBlur", 0),
        wallpaperOpacityPercent = obj.number("wallpaperOpacityPercent", 12),
        wallpaperZoomPercent = obj.number("wallpaperZoomPercent", 100),
        wallpaperFocusLeftPercent = obj.number("wallpaperFocusLeftPercent", 50),
        wallpaperFocusTopPercent = obj.number("wallpaperFocusTopPercent", 50),
        wallpaperSha256 = sha,
        reduceMotion = obj.flag("reduceMotion"),
        name = if (obj.has("name")) obj.text("name") else null,
        accent = accent,
        tintBackground = obj.flag("tintBackground", true),
        customLight = obj.colors("lightColors", palette, dark = false),
        customDark = obj.colors("darkColors", palette, dark = true),
        source = obj.text("source", if (local) "builtin" else "hermes-pack"),
        skinEtag = if (obj.has("skinEtag")) obj.text("skinEtag") else null,
        installedKey = if (local && obj.has("installedKey")) obj.exactText("installedKey") else null,
    )
}

/** The image is attached only after explicit opt-in. Text manifests never expose a local digest. */
internal fun writeThemePack(
    config: HermesThemePackSpec,
    picture: ByteArray?,
): ByteArray {
    if (picture != null) {
        require(picture.size in 1..MAX_WALL_IMAGE && config.wallpaperSha256 == imageDigest(picture))
    }
    val manifest = config.toManifestJson(includePhoto = picture != null).toString(2).encodeToByteArray()
    require(manifest.size <= MAX_MANIFEST)
    val output = ByteArrayOutputStream()
    ZipOutputStream(output).use { zip ->
        zip.putNextEntry(ZipEntry(MANIFEST))
        zip.write(manifest)
        zip.closeEntry()
        if (picture != null) {
            zip.putNextEntry(ZipEntry(PHOTO))
            zip.write(picture)
            zip.closeEntry()
        }
    }
    return output.toByteArray().also { require(it.size <= MAX_THEME_BYTES) }
}

internal fun InputStream.boundedBytes(limit: Int): ByteArray {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        require(n != 0 && n <= limit - bytes.size())
        bytes.write(buffer, 0, n)
    }
    return bytes.toByteArray()
}

/** Read a declarative archive in memory. No file extraction, executable code or remote references. */
internal fun readThemePack(bytes: ByteArray): ThemeArchive {
    require(bytes.size in 22..MAX_THEME_BYTES)
    val end = bytes.size - 22
    require(bytes[end] == 0x50.toByte() && bytes[end + 1] == 0x4b.toByte() && bytes[end + 2] == 5.toByte() && bytes[end + 3] == 6.toByte())
    var manifest: JSONObject? = null
    var photo: ByteArray? = null
    ZipInputStream(bytes.inputStream()).use { zip ->
        while (true) {
            val member = zip.nextEntry ?: break
            when (member.name) {
                MANIFEST -> {
                    require(manifest == null)
                    manifest = readThemeManifest(zip.boundedBytes(MAX_MANIFEST).decodeToString(throwOnInvalidSequence = true))
                }
                PHOTO -> {
                    require(photo == null)
                    photo = zip.boundedBytes(MAX_WALL_IMAGE).also { require(it.isNotEmpty()) }
                }
                else -> error(HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE)
            }
            zip.closeEntry()
        }
    }
    val obj = requireNotNull(manifest) { "缺少主题配置" }
    return ThemeArchive(decodeThemeManifest(obj, wallpaper = photo), photo, obj.flag("photoOmitted"))
}

/** Determine scope and provenance strictly from the actual local parser branch, never from manifest `source`. */
internal fun parseLocalThemeImport(
    fileName: String,
    bytes: ByteArray,
): ParsedThemeImport {
    require(bytes.isNotEmpty() && bytes.size.toLong() <= VSIX_MAX_ARCHIVE_BYTES) {
        "主题文件为空或超过 40 MiB 上限"
    }
    val lower = fileName.trim().lowercase(Locale.ROOT)
    val zip = bytes.size >= 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
    if (zip || lower.endsWith(".zip") || lower.endsWith(".hermestheme") || lower.endsWith(".vsix")) {
        val firstEntry = ZipInputStream(bytes.inputStream()).use { it.nextEntry?.name.orEmpty() }
        val extension =
            lower.endsWith(".vsix") ||
                firstEntry.startsWith("extension/") ||
                firstEntry in setOf("extension.vsixmanifest", "[Content_Types].xml", "_rels/.rels")
        if (!extension || lower.endsWith(".hermestheme")) {
            return ParsedThemeImport(
                archives = listOf(readThemePack(bytes)),
                scope = ThemeApplyScope.FullPack,
                origin = ThemeOrigin(ThemeOriginKind.LocalPack),
            )
        }
        return ParsedThemeImport(
            archives = importVsixArchive(bytes).foldedPacks.map { ThemeArchive(it, null, false) },
            scope = ThemeApplyScope.ColorOnly,
            origin = ThemeOrigin(ThemeOriginKind.LocalVsix),
        )
    }

    val raw = bytes.decodeToString(throwOnInvalidSequence = true)
    if (lower.endsWith(".yaml") || lower.endsWith(".yml")) {
        require(!raw.trimStart().startsWith("{") && !Regex("(?m)^\\s*(format|specVersion)\\s*:").containsMatchIn(raw)) {
            HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE
        }
        return ParsedThemeImport(
            archives = listOf(ThemeArchive(CanonicalSkinDocument.parseYaml(raw).toThemeSpec(), null, false)),
            scope = ThemeApplyScope.ColorOnly,
            origin = ThemeOrigin(ThemeOriginKind.LocalPack),
        )
    }
    val fallbackName =
        fileName
            .substringAfterLast('/')
            .substringBeforeLast('.')
            .trim()
            .ifBlank { "导入主题" }
    val json = parseColorThemeJson(raw)
    if (json.has("format") || json.has("specVersion")) {
        return ParsedThemeImport(
            archives = listOf(readThemeText(raw)),
            scope = ThemeApplyScope.FullPack,
            origin = ThemeOrigin(ThemeOriginKind.LocalPack),
        )
    }
    return ParsedThemeImport(
        archives = listOf(ThemeArchive(importVsCodeThemeObject(json, fallbackName), null, false)),
        scope = ThemeApplyScope.ColorOnly,
        origin = ThemeOrigin(ThemeOriginKind.LocalPack),
    )
}

/** Determine scope and provenance strictly from the pasted JSON branch, never from manifest `source`. */
internal fun parsePastedThemeImport(raw: String): ParsedThemeImport {
    val json = parseColorThemeJson(raw)
    if (json.has("format") || json.has("specVersion")) {
        return ParsedThemeImport(
            archives = listOf(readThemeText(raw)),
            scope = ThemeApplyScope.FullPack,
            origin = ThemeOrigin(ThemeOriginKind.PastedJson),
        )
    }
    return ParsedThemeImport(
        archives = listOf(ThemeArchive(importVsCodeThemeObject(json, "粘贴主题"), null, false)),
        scope = ThemeApplyScope.ColorOnly,
        origin = ThemeOrigin(ThemeOriginKind.PastedJson),
    )
}
