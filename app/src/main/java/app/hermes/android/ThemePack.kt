package app.hermes.android

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal const val MAX_WALL_IMAGE = 6 * 1024 * 1024
internal const val MAX_THEME_BYTES = MAX_WALL_IMAGE + 64 * 1024
private const val MANIFEST = "theme.json"
private const val PHOTO = "wallpaper.jpg"
private const val FORMAT = "hermes-mobile-theme"
private val themeKeys = setOf("format", "version", "color", "brightness", "reduceMotion", "reading", "sha256")

internal class ThemePreview(
    val config: HermesAppearanceConfig,
    val picture: ByteArray?,
    val imageMissing: Boolean,
)

internal fun HermesAppearanceConfig.manifest(local: Boolean = false): JSONObject =
    JSONObject()
        .put("format", FORMAT)
        .put("version", 1)
        .put("color", colorSource.name)
        .put("brightness", themeMode.name)
        .put("reduceMotion", reduceMotion)
        .put("reading", reading.encode(local))

internal fun decodeAppearance(
    value: String,
    local: Boolean = false,
    picture: ByteArray? = null,
): ThemePreview {
    require(value.length in 1..16_384)
    val obj = StrictJsonReader(value, maxDepth = 3, maxKeys = 20, maxItems = 0).read() as JSONObject
    require(obj.get("format") == FORMAT && obj.get("version") == 1)
    require(obj.keys().asSequence().all { it in themeKeys })
    val sha = picture?.let(::imageDigest)
    require(if (sha != null) obj.get("sha256") == sha else !obj.has("sha256"))
    val reading = obj.getJSONObject("reading")
    val config =
        HermesAppearanceConfig(
            colorSource = HermesColorSource.valueOf(obj.get("color") as String),
            themeMode = HermesThemeMode.valueOf(obj.get("brightness") as String),
            reduceMotion = obj.get("reduceMotion") as Boolean,
            reading = ReadingStyle.decode(reading, local, sha.orEmpty()),
        )
    return ThemePreview(config, picture, reading.get("wall") == WallKind.Photo.name && config.reading.wall != WallKind.Photo)
}

/** Only the explicitly selected local wallpaper may be included. Never serialize a file name or launcher operation. */
internal fun writeThemePack(
    config: HermesAppearanceConfig,
    picture: ByteArray?,
): ByteArray {
    val data = config.manifest()
    if (picture != null) {
        require(picture.size in 1..MAX_WALL_IMAGE && config.reading.image == imageDigest(picture))
        data.put("sha256", config.reading.image)
    }
    val output = ByteArrayOutputStream()
    ZipOutputStream(output).use { zip ->
        zip.putNextEntry(ZipEntry(MANIFEST))
        zip.write(data.toString(2).encodeToByteArray())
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

/** Read a two-entry declarative archive in memory. No file extraction, executable code or remote references. */
internal fun readThemePack(bytes: ByteArray): ThemePreview {
    require(bytes.size in 22..MAX_THEME_BYTES)
    val end = bytes.size - 22
    require(bytes[end] == 0x50.toByte() && bytes[end + 1] == 0x4b.toByte() && bytes[end + 2] == 5.toByte() && bytes[end + 3] == 6.toByte())
    var raw: String? = null
    var photo: ByteArray? = null
    ZipInputStream(bytes.inputStream()).use { zip ->
        while (true) {
            val member = zip.nextEntry ?: break
            when (member.name) {
                MANIFEST -> {
                    require(raw == null)
                    raw = zip.boundedBytes(16_384).decodeToString(throwOnInvalidSequence = true)
                }
                PHOTO -> {
                    require(photo == null)
                    photo = zip.boundedBytes(MAX_WALL_IMAGE).also { require(it.isNotEmpty()) }
                }
                else -> error("不支持的主题内容")
            }
            zip.closeEntry()
        }
    }
    return decodeAppearance(requireNotNull(raw), picture = photo)
}
