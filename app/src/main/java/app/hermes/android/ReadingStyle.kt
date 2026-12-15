package app.hermes.android

import androidx.compose.runtime.Immutable
import org.json.JSONObject
import java.security.MessageDigest
import kotlin.math.roundToInt

enum class ReadingSize(
    val label: String,
    val factor: Float,
) {
    Small("小", 0.86f),
    Compact("稍小", 0.93f),
    Standard("标准", 1f),
    Roomy("稍大", 1.12f),
    Large("大", 1.26f),
}

enum class WallKind(
    val label: String,
) {
    Plain("纯色"),
    Mist("晨雾"),
    Photo("本机图片"),
}

enum class WallArea(
    val label: String,
    val bit: Int,
) {
    Chat("私聊与群聊", 1),
    Messages("消息首页", 2),
    Workbench("工作台", 4),
    Settings("设置", 8),
}

private val readingKeys =
    setOf(
        "size",
        "wall",
        "areas",
        "blur",
        "opacity",
        "dim",
        "zoom",
        "left",
        "top",
        // Older appearance preferences include these fields. Preserve the reading and wallpaper choices.
        "wait",
        "icons",
    )
internal val wallKey = Regex("[0-9a-f]{64}")

internal fun imageDigest(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/** Pixel data and source URIs never go into this value. The key names a local, metadata-free copy. */
@Immutable
data class ReadingStyle(
    val size: ReadingSize = ReadingSize.Standard,
    val wall: WallKind = WallKind.Plain,
    val image: String = "",
    val areas: Int = WallArea.Chat.bit,
    val blur: Int = 0,
    val opacity: Int = 12,
    val dim: Int = 40,
    val zoom: Int = 100,
    val left: Int = 50,
    val top: Int = 50,
) {
    init {
        require(if (wall == WallKind.Photo) wallKey.matches(image) else image.isEmpty())
        require(areas in 1..15 && blur in 0..4 && opacity in 3..20 && dim in 0..100)
        require(zoom in 100..250 && left in 0..100 && top in 0..100)
    }

    fun shows(area: WallArea): Boolean = wall != WallKind.Plain && areas and area.bit != 0

    fun summary(): String = "字号${size.label} · ${wall.label}"

    internal fun encode(local: Boolean = false): JSONObject =
        JSONObject()
            .put("size", size.name)
            .put("wall", wall.name)
            .put("areas", areas)
            .put("blur", blur)
            .put("opacity", opacity)
            .put("dim", dim)
            .put("zoom", zoom)
            .put("left", left)
            .put("top", top)
            .apply { if (local && image.isNotEmpty()) put("image", image) }

    override fun toString(): String = "ReadingStyle(${wall.name}, ${size.name})"

    companion object {
        private inline fun <reified T : Enum<T>> option(
            name: String,
            fallback: T,
            local: Boolean,
        ): T =
            enumValues<T>().firstOrNull { it.name == name }
                ?: fallback.takeIf { local }
                ?: throw IllegalArgumentException("当前版本不支持此项外观")

        fun decode(
            obj: JSONObject,
            local: Boolean = false,
            suppliedImage: String = "",
        ): ReadingStyle {
            require(obj.keys().asSequence().all { it in readingKeys || local && it == "image" })
            val source = option(obj.get("wall") as String, WallKind.Plain, local)
            val image = if (local && obj.has("image")) obj.get("image") as String else suppliedImage
            return ReadingStyle(
                size = ReadingSize.valueOf(obj.get("size") as String),
                wall = if (source == WallKind.Photo && image.isEmpty()) WallKind.Plain else source,
                image = image,
                areas = obj.get("areas") as Int,
                blur = obj.get("blur") as Int,
                opacity = obj.get("opacity") as Int,
                dim = obj.get("dim") as Int,
                zoom = obj.get("zoom") as Int,
                left = obj.get("left") as Int,
                top = obj.get("top") as Int,
            )
        }
    }
}

internal data class WallCrop(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
)

/** Center-crop in source pixels. The chosen X and Y are fractions of the movable margins. */
internal fun wallCrop(
    width: Int,
    height: Int,
    targetWidth: Int,
    targetHeight: Int,
    style: ReadingStyle,
): WallCrop {
    require(minOf(width, height, targetWidth, targetHeight) > 0)
    val scale = minOf(width.toDouble() / targetWidth, height.toDouble() / targetHeight) * 100 / style.zoom
    val w = (scale * targetWidth).roundToInt().coerceIn(1, width)
    val h = (scale * targetHeight).roundToInt().coerceIn(1, height)
    return WallCrop(((width - w) * style.left / 100.0).roundToInt(), ((height - h) * style.top / 100.0).roundToInt(), w, h)
}

internal fun HermesAppearanceConfig.forMode(minimal: Boolean) = if (minimal) HermesAppearanceConfig(reduceMotion = true) else this
