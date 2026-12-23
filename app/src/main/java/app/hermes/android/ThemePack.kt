package app.hermes.android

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
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal const val MAX_WALL_IMAGE = 6 * 1024 * 1024
private const val MAX_MANIFEST = 64 * 1024
internal const val MAX_THEME_BYTES = MAX_WALL_IMAGE + MAX_MANIFEST + 16 * 1024
private const val MANIFEST = "theme.json"
private const val PHOTO = "wallpaper.jpg"

internal class ThemeArchive(
    val pack: HermesThemePackSpec,
    val wallpaper: ByteArray?,
    val imageMissing: Boolean,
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

internal fun HermesThemePackSpec.forInstallation(): HermesThemePackSpec {
    val content = canonicalThemeValue(toManifestJson(includePhoto = true))
    return copy(installedKey = phoneTextDigest(content))
}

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
    val raw = if (has(key)) get(key) as String else requireNotNull(default)
    return raw.trim().also { require(it.isNotEmpty() && it.length <= 128) }
}

private fun JSONObject.flag(
    key: String,
    default: Boolean = false,
): Boolean = if (has(key)) get(key) as Boolean else default

private fun JSONObject.number(
    key: String,
    default: Int,
): Int = if (has(key)) get(key) as Int else default

private fun JSONObject.colors(
    key: String,
    pack: HermesThemePack,
    dark: Boolean,
): ThemeColorTokens? {
    if (!has(key)) return null
    val colors = getJSONObject(key)
    require(colors.length() > 0)
    require(colors.keys().asSequence().all { it in ThemeColorTokens.CANONICAL_KEYS && isValidHexRgb(colors.get(it) as String) })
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
    require(obj.keys().asSequence().all { it in manifestKeys || local && it == "installedKey" }) { "主题包包含未受支持的字段" }
    val palette = HermesThemePack.entries.first { it.tokenKey == obj.text("themePack", "window") }
    val accent = obj.text("accent", "default")
    val areas = if (obj.has("wallpaperAreas")) obj.getJSONObject("wallpaperAreas") else JSONObject()
    require(areas.keys().asSequence().all { it in areaKeys })
    val sha = if (obj.has("wallpaperSha256")) obj.text("wallpaperSha256") else null
    if (!local) require(sha == wallpaper?.let(::imageDigest)) { "壁纸校验失败" }
    val wall = HermesWallpaperKind.entries.first { it.tokenKey == obj.text("wallpaperKind", "plain") }
    require(!obj.flag("photoOmitted") || wall == HermesWallpaperKind.Plain)
    return HermesThemePackSpec(
        themePack = palette,
        themeMode = HermesThemeMode.entries.first { it.tokenKey == obj.text("themeMode", "system") },
        darkBase = HermesDarkBase.entries.first { it.tokenKey == obj.text("darkBase", "std") },
        fontFamilyMode = HermesFontFamilyMode.valueOf(obj.text("fontFamilyMode", "SystemSans")),
        readingSize = HermesReadingSize.valueOf(obj.text("readingSize", "Standard")),
        density = HermesDensity.entries.first { it.tokenKey == obj.text("density", "std") },
        bubbleShapeStyle = HermesBubbleShapeStyle.entries.first { it.tokenKey == obj.text("bubbleShapeStyle", "rounded") },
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
        accent = AccentSelection.decode(accent).also { require(it.encode().equals(accent, ignoreCase = true)) },
        tintBackground = obj.flag("tintBackground", true),
        customLight = obj.colors("lightColors", palette, dark = false),
        customDark = obj.colors("darkColors", palette, dark = true),
        source = obj.text("source", "builtin"),
        skinEtag = if (obj.has("skinEtag")) obj.text("skinEtag") else null,
        installedKey = if (local && obj.has("installedKey")) obj.text("installedKey") else null,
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
