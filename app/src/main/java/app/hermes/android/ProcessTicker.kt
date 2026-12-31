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

internal fun localizeLiveProcessLabel(
    label: String,
    locale: HermesLocale,
): String {
    if (locale != HermesLocale.EN && locale != HermesLocale.AR) return label
    val isAr = locale == HermesLocale.AR
    return when (label) {
        "思考中" -> if (isAr) "جارٍ التفكير" else "Thinking"
        "等待回复" -> if (isAr) "بانتظار الرد" else "Waiting for reply"
        else -> {
            val matched = ToolAction.entries.firstOrNull { label == "正在" + it.label }
            if (matched != null) {
                if (isAr) matched.arLabel else matched.enLabel
            } else {
                label
            }
        }
    }
}

internal enum class ToolAction(
    val label: String,
    val enLabel: String,
    val arLabel: String,
    val icon: AppIconName,
) {
    Command("执行命令", "Running command", "جارٍ تنفيذ أمر", AppIconName.Terminal),
    Code("运行代码", "Running code", "جارٍ تشغيل الشيفرة", AppIconName.Source),
    Read("读取文件", "Reading file", "جارٍ قراءة ملف", AppIconName.Doc),
    Edit("修改文件", "Editing file", "جارٍ تعديل ملف", AppIconName.Edit),
    Find("查找文件", "Finding files", "جارٍ البحث عن ملفات", AppIconName.Search),
    Control("操作界面", "Operating screen", "جارٍ التحكم بالشاشة", AppIconName.Pointer),
    Office("处理文档", "Processing document", "جارٍ معالجة مستند", AppIconName.Doc),
    Folder("访问文件夹", "Accessing folder", "جارٍ الوصول إلى مجلد", AppIconName.Library),
    Search("搜索网页", "Searching web", "جارٍ البحث في الويب", AppIconName.Search),
    Link(LinkReaderLabel, "Reading link", "جارٍ قراءة رابط", AppIconName.Browser),
    Session("查找会话", "Searching sessions", "جارٍ البحث في المحادثات", AppIconName.Search),
    Delegate("分派任务", "Delegating task", "جارٍ تفويض مهمة", AppIconName.Branch),
    CreateImage("生成图片", "Generating image", "جارٍ إنشاء صورة", AppIconName.Photo),
    ViewImage("查看图片", "Viewing image", "جارٍ عرض صورة", AppIconName.Photo),
    Todo("整理待办", "Updating tasks", "جارٍ تحديث المهام", AppIconName.Check),
    Memory("整理记忆", "Updating memory", "جارٍ تحديث الذاكرة", AppIconName.Archive),
    Browser("浏览网页", "Browsing web", "جارٍ تصفح الويب", AppIconName.Browser),
    Other("使用工具", "Using tool", "جارٍ استخدام أداة", AppIconName.Tool),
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
