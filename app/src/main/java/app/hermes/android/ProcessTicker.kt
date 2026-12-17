package app.hermes.android

/** Collapsed chat is safe to glance at. Commands, arguments and reasoning stay in the expanded rows. */
internal fun liveProcessLabel(parts: List<Part>): String? {
    val start = parts.indexOfLast { !it.isProcessPart() } + 1
    if (start >= parts.size) return null
    val tail = parts.subList(start, parts.size)
    return when (val step = tail.lastOrNull { it.isRunningProcess() }) {
        is Part.Reasoning -> "思考中"
        is Part.Tool -> when (step.name) {
            "terminal", "execute_code", "process" -> "正在执行命令"
            "read_file", "file_read" -> "正在读取文件"
            "write_file", "patch" -> "正在修改文件"
            "search_files" -> "正在查找文件"
            "web_search" -> "正在搜索网页"
            "web_extract", LinkReaderTool -> "正在读取链接"
            "session_search" -> "正在查找会话"
            "delegate_task" -> "正在分派任务"
            "image_generate" -> "正在生成图片"
            "vision_analyze" -> "正在查看图片"
            else -> if (step.name.startsWith("browser_")) "正在浏览网页" else "正在使用工具"
        }
        else -> if (start == 0) "等待回复" else null
    }
}
