package app.hermes.android

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes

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

internal fun localizeLiveProcessLabel(
    label: String,
    resources: Resources,
): String =
    when (label) {
        "思考中" -> resources.getString(R.string.chat_misc_process_thinking)
        "等待回复" -> resources.getString(R.string.chat_misc_process_waiting_reply)
        else ->
            ToolAction.entries
                .firstOrNull { label == "正在" + it.label }
                ?.let { resources.getString(it.activeLabelRes) }
                ?: label
    }

internal fun localizeLiveProcessLabel(
    label: String,
    context: Context,
    locale: HermesLocale,
): String = localizeLiveProcessLabel(label, context.forHermesLocale(locale).resources)

internal enum class ToolAction(
    val label: String,
    val enLabel: String,
    val enTitle: String,
    val arTitle: String,
    val icon: AppIconName,
    @StringRes val titleRes: Int,
    @StringRes val activeLabelRes: Int,
) {
    Command(
        "执行命令",
        "Running command",
        "Run command",
        "تنفيذ أمر",
        AppIconName.Terminal,
        R.string.chat_misc_tool_title_command,
        R.string.chat_misc_tool_active_command,
    ),
    Code(
        "运行代码",
        "Running code",
        "Run code",
        "تشغيل الشيفرة",
        AppIconName.Source,
        R.string.chat_misc_tool_title_code,
        R.string.chat_misc_tool_active_code,
    ),
    Read(
        "读取文件",
        "Reading file",
        "Read file",
        "قراءة ملف",
        AppIconName.Doc,
        R.string.chat_misc_tool_title_read,
        R.string.chat_misc_tool_active_read,
    ),
    Edit(
        "修改文件",
        "Editing file",
        "Edit file",
        "تعديل ملف",
        AppIconName.Edit,
        R.string.chat_misc_tool_title_edit,
        R.string.chat_misc_tool_active_edit,
    ),
    Find(
        "查找文件",
        "Finding files",
        "Find files",
        "البحث عن ملفات",
        AppIconName.Search,
        R.string.chat_misc_tool_title_find,
        R.string.chat_misc_tool_active_find,
    ),
    Control(
        "操作界面",
        "Operating screen",
        "Control screen",
        "التحكم بالشاشة",
        AppIconName.Pointer,
        R.string.chat_misc_tool_title_control,
        R.string.chat_misc_tool_active_control,
    ),
    Office(
        "处理文档",
        "Processing document",
        "Process document",
        "معالجة مستند",
        AppIconName.Doc,
        R.string.chat_misc_tool_title_office,
        R.string.chat_misc_tool_active_office,
    ),
    Folder(
        "访问文件夹",
        "Accessing folder",
        "Access folder",
        "الوصول إلى مجلد",
        AppIconName.Library,
        R.string.chat_misc_tool_title_folder,
        R.string.chat_misc_tool_active_folder,
    ),
    Search(
        "搜索网页",
        "Searching web",
        "Search the web",
        "البحث في الويب",
        AppIconName.Search,
        R.string.chat_misc_tool_title_search,
        R.string.chat_misc_tool_active_search,
    ),
    Link(
        LinkReaderLabel,
        "Reading link",
        "Read link",
        "قراءة رابط",
        AppIconName.Browser,
        R.string.chat_misc_tool_title_link,
        R.string.chat_misc_tool_active_link,
    ),
    Session(
        "查找会话",
        "Searching sessions",
        "Search chats",
        "البحث في المحادثات",
        AppIconName.Search,
        R.string.chat_misc_tool_title_session,
        R.string.chat_misc_tool_active_session,
    ),
    Delegate(
        "分派任务",
        "Delegating task",
        "Delegate task",
        "تفويض مهمة",
        AppIconName.Branch,
        R.string.chat_misc_tool_title_delegate,
        R.string.chat_misc_tool_active_delegate,
    ),
    CreateImage(
        "生成图片",
        "Generating image",
        "Generate image",
        "إنشاء صورة",
        AppIconName.Photo,
        R.string.chat_misc_tool_title_create_image,
        R.string.chat_misc_tool_active_create_image,
    ),
    ViewImage(
        "查看图片",
        "Viewing image",
        "View image",
        "عرض صورة",
        AppIconName.Photo,
        R.string.chat_misc_tool_title_view_image,
        R.string.chat_misc_tool_active_view_image,
    ),
    Todo(
        "整理待办",
        "Updating tasks",
        "Update tasks",
        "تحديث المهام",
        AppIconName.Check,
        R.string.chat_misc_tool_title_todo,
        R.string.chat_misc_tool_active_todo,
    ),
    Memory(
        "整理记忆",
        "Updating memory",
        "Update memory",
        "تحديث الذاكرة",
        AppIconName.Archive,
        R.string.chat_misc_tool_title_memory,
        R.string.chat_misc_tool_active_memory,
    ),
    Browser(
        "浏览网页",
        "Browsing web",
        "Browse the web",
        "تصفح الويب",
        AppIconName.Browser,
        R.string.chat_misc_tool_title_browser,
        R.string.chat_misc_tool_active_browser,
    ),
    Other(
        "使用工具",
        "Using tool",
        "Use tool",
        "استخدام أداة",
        AppIconName.Tool,
        R.string.chat_misc_tool_title_other,
        R.string.chat_misc_tool_active_other,
    ),
    ;

    val arLabel: String get() = "جارٍ $arTitle"

    fun title(locale: HermesLocale): String =
        when (locale) {
            HermesLocale.ZH_CN, HermesLocale.SYSTEM -> label
            HermesLocale.AR -> arTitle
            else -> enTitle
        }

    fun title(resources: Resources): String = resources.getString(titleRes)

    fun title(
        context: Context,
        locale: HermesLocale,
    ): String = title(context.forHermesLocale(locale).resources)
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
