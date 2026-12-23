package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

/** Hermes Agent v1.0.8, tools/set_theme_tool.py. These are desktop reply values, never Android theme packs. */
internal val desktopAccents =
    listOf(
        ServerRequestOption("mono", "黑白"),
        ServerRequestOption("green", "绿色"),
        ServerRequestOption("cyan", "青色"),
        ServerRequestOption("nous", "Nous"),
        ServerRequestOption("violet", "紫色"),
        ServerRequestOption("pink", "粉色"),
        ServerRequestOption("red", "红色"),
        ServerRequestOption("orange", "橙色"),
    )

internal val desktopModes =
    listOf(
        ServerRequestOption("system", "跟随系统"),
        ServerRequestOption("light", "浅色"),
        ServerRequestOption("dark", "深色"),
    )

internal fun setupQuestion(beat: String): String =
    when (beat) {
        "name" -> "希望 Agent 怎样称呼你？"
        "theme" -> "桌面端使用哪种配色？"
        "layout" -> "选择桌面端布局"
        "connectors" -> "哪些服务已连接？"
        "plugins" -> "哪些插件已安装？"
        "tour" -> "选择桌面端导览"
        "build" -> "选择第一项任务"
        else -> "请确认当前设置"
    }

/** Every response is scoped to one card. Choice ids must be those actually shown to the user. */
internal fun ServerRequestPrompt.SetupBeat.answer(
    selected: Set<String> = emptySet(),
    name: String = "",
    mode: String? = null,
    none: Boolean = false,
): ServerRequestReply.Result? {
    if (selected.any { id -> options.none { it.id == id } }) return null
    val answer = JSONObject()
    when (beat) {
        "name" -> answer.put("name", name.trim().takeIf(String::isNotEmpty) ?: return null)
        "layout", "tour", "build" -> answer.put(beat, selected.singleOrNull() ?: return null)
        "theme" -> {
            if (selected.size > 1 || selected.isEmpty() && mode == null) return null
            selected.singleOrNull()?.let { answer.put("accent", it) }
            if (mode != null) {
                if (desktopModes.none { it.id == mode }) return null
                answer.put("mode", mode)
            }
        }
        "connectors", "plugins" -> {
            if (selected.isEmpty() != none) return null
            val field = if (beat == "connectors") "connected" else "installed"
            answer.put(field, JSONArray(selected.toList()))
        }
        else -> return null
    }
    return ServerRequestReply.Result(JSONObject().put("answer", answer))
}

internal fun ServerRequestPrompt.Tour.readingResult(read: Boolean): ServerRequestReply.Result {
    val result = JSONObject().put("read", read).put("highlighted", false)
    if (!read) {
        result.put("error", "User skipped the instructions.")
    } else if (hasDesktopTarget) {
        result.put("error", "Text read on Android. The desktop target could not be highlighted.")
    }
    return ServerRequestReply.value(result.toString())
}
