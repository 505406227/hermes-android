package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

internal const val MAX_AVATAR_SLIDES = 12
internal const val AVATAR_SLIDE_MILLIS = 3_000L

internal enum class AvatarPlayback(
    val label: String,
) {
    Static("始终静止"),
    Working("工作时播放"),
    Always("始终播放"),
}

private val imageName = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.png")

/** Private filenames only. A single animated file has a separate, cheap first frame for idle and reduced motion. */
internal data class AvatarSettings(
    val still: String? = null,
    val motion: List<String> = emptyList(),
    val playback: AvatarPlayback = AvatarPlayback.Working,
) {
    val clip: String? get() = motion.singleOrNull()
    val cover: String? get() = motion.firstOrNull()?.substringBeforeLast('.')?.plus(".png")
    val idleImage: String? get() = still ?: cover
    val files: Set<String> get() = motion.toSet() + listOfNotNull(still, cover)

    init {
        require(still == null || imageName.matches(still))
        require(motion.size <= MAX_AVATAR_SLIDES)
        if (motion.size == 1) {
            require(motion.single().substringAfterLast('.') in setOf("gif", "webp") && imageName.matches(requireNotNull(cover)))
        } else {
            require(motion.all(imageName::matches))
        }
    }

    fun shouldPlay(
        working: Boolean,
        visible: Boolean,
        foreground: Boolean,
        reduced: Boolean,
    ): Boolean =
        motion.isNotEmpty() &&
            visible &&
            foreground &&
            !reduced &&
            when (playback) {
                AvatarPlayback.Static -> false
                AvatarPlayback.Working -> working
                AvatarPlayback.Always -> true
            }

    fun encode(): String =
        JSONObject()
            .put("still", still)
            .put("motion", JSONArray(motion))
            .put("playback", playback.name)
            .toString()

    companion object {
        fun decode(raw: String): AvatarSettings? =
            runCatching {
                val json = JSONObject(raw)
                val items = json.getJSONArray("motion")
                require(items.length() <= MAX_AVATAR_SLIDES)
                AvatarSettings(
                    still = if (json.has("still")) json.getString("still") else null,
                    motion = List(items.length()) { items.getString(it) },
                    playback = AvatarPlayback.valueOf(json.getString("playback")),
                )
            }.getOrNull()
    }
}
