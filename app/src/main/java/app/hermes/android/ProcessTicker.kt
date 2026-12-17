package app.hermes.android

/** Collapsed chat is safe to glance at. Commands, arguments and reasoning stay in the expanded rows. */
internal fun liveProcessLabel(parts: List<Part>): String? {
    val start = parts.indexOfLast { !it.isProcessPart() } + 1
    if (start >= parts.size) return null
    val tail = parts.subList(start, parts.size)
    return when (val step = tail.lastOrNull { it.isRunningProcess() }) {
        is Part.Reasoning -> "思考中"
        is Part.Tool -> "正在" + step.action().label
        else -> if (start == 0) "等待回复" else null
    }
}

internal enum class ToolAction(val label: String, val icon: AppIconName) {
    Command("执行命令", AppIconName.Terminal),
    Code("运行代码", AppIconName.Source),
    Read("读取文件", AppIconName.Doc),
    Edit("修改文件", AppIconName.Edit),
    Find("查找文件", AppIconName.Search),
    Control("操作界面", AppIconName.Pointer),
    Office("处理文档", AppIconName.Doc),
    Folder("访问文件夹", AppIconName.Library),
    Search("搜索网页", AppIconName.Search),
    Link(LinkReaderLabel, AppIconName.Browser),
    Session("查找会话", AppIconName.Search),
    Delegate("分派任务", AppIconName.Branch),
    CreateImage("生成图片", AppIconName.Photo),
    ViewImage("查看图片", AppIconName.Photo),
    Todo("整理待办", AppIconName.Check),
    Memory("整理记忆", AppIconName.Archive),
    Browser("浏览网页", AppIconName.Browser),
    Other("使用工具", AppIconName.Tool),
}

internal fun Part.Tool.action(): ToolAction =
    when (name) {
        "terminal", "process" -> ToolAction.Command
        "execute_code" -> ToolAction.Code
        "read_file", "file_read" -> ToolAction.Read
        "write_file", "patch" -> ToolAction.Edit
        "search_files" -> ToolAction.Find
        "computer_use" -> ToolAction.Control
        "phone_office" -> ToolAction.Office
        "phone_folder" -> ToolAction.Folder
        "web_search" -> ToolAction.Search
        "web_extract", LinkReaderTool -> ToolAction.Link
        "session_search" -> ToolAction.Session
        "delegate_task" -> ToolAction.Delegate
        "image_generate" -> ToolAction.CreateImage
        "vision_analyze" -> ToolAction.ViewImage
        "todo" -> ToolAction.Todo
        "memory" -> ToolAction.Memory
        else -> if (name.startsWith("browser_")) ToolAction.Browser else ToolAction.Other
    }
