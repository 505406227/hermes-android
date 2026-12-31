package app.hermes.android

/** Display text only. A locale change must not invalidate a running search or change its scope. */
internal class SessionSidebarLabels(
    private val locale: HermesLocale,
) {
    private fun text(
        zh: String,
        en: String,
        ar: String,
    ): String =
        when (locale) {
            HermesLocale.ZH_CN, HermesLocale.SYSTEM -> zh
            HermesLocale.AR -> ar
            else -> en
        }

    private fun number(count: Int): String = if (locale.isRtl) "\u2066$count\u2069" else count.toString()

    val tabs =
        listOf(
            text("私聊", "Private", "خاص"),
            text("群聊", "Groups", "مجموعات"),
            text("项目", "Projects", "مشاريع"),
        )

    val emptyGroups = text("暂无群聊会话", "No group chats yet", "لا توجد محادثات جماعية بعد")
    val emptyChats = text("暂无会话", "No chats yet", "لا توجد محادثات بعد")
    val chatsUnavailable = text("暂时无法打开会话", "Can't open chats right now", "يتعذّر فتح المحادثات الآن")
    val reload = text("重新加载", "Reload", "إعادة التحميل")
    val emptyArchive = text("暂无已归档会话", "No archived chats", "لا توجد محادثات مؤرشفة")
    val backToChats = text("返回常用会话", "Back to chats", "العودة إلى المحادثات")
    val showArchive = text("查看已归档会话", "View archived chats", "عرض المحادثات المؤرشفة")
    val archived = text("已归档", "Archived", "مؤرشفة")
    val localOnly = text("仅本机", "On device only", "على الهاتف فقط")

    fun rowStatus(status: String): String =
        when (status) {
            "群聊" -> text(status, "Group chat", "محادثة جماعية")
            "仅查看" -> text(status, "View only", "للعرض فقط")
            "本机草稿" -> text(status, "Local draft", "مسودة محلية")
            else -> SessionDisplayStatus.entries.firstOrNull { it.label == status }?.localizedLabel(locale) ?: status
        }

    fun archiveCount(count: Int): String = text("已归档会话（$count）", "Archived chats ($count)", "المحادثات المؤرشفة (${number(count)})")

    fun localArchiveCount(count: Int): String = text("本机归档（$count）", "Device archive ($count)", "أرشيف الهاتف (${number(count)})")

    fun projectCount(count: Int): String =
        if (count == 0) {
            text("项目列表", "Projects", "المشاريع")
        } else {
            text("共 $count 个项目", "Projects ($count)", "المشاريع (${number(count)})")
        }

    val create = text("新建", "New", "إنشاء")
    val newProject = text("新建项目", "New project", "مشروع جديد")
    val manage = text("管理", "Manage", "إدارة")
    val manageProjects = text("管理项目", "Manage projects", "إدارة المشاريع")
    val emptyProjects = text("暂无项目", "No projects yet", "لا توجد مشاريع بعد")
    val repository = text("代码库", "Repository", "مستودع")
    val unassigned = text("未归属", "Unassigned", "غير مخصّص")
    val expanded = text("已展开", "Expanded", "موسّع")
    val collapsed = text("已收起", "Collapsed", "مطوي")
    val noLinkedChats = text("暂无关联会话", "No linked chats", "لا توجد محادثات مرتبطة")

    fun openProject(name: String): String = text("打开项目 $name", "Open project $name", "فتح المشروع ${locale.isolateTitle(name)}")

    val searchDevice = text("搜索本机会话", "Search chats on this device", "البحث في محادثات الهاتف")
    val searchBoth = text("搜索本机或当前实例", "Search device or server", "البحث على الهاتف أو الخادم")
    val clear = text("清空搜索", "Clear search", "مسح البحث")
    val limit =
        text(
            "服务器搜索限 200 字。已搜索本机记录。",
            "Server searches are limited to 200 characters. Searching this device only.",
            "الحد الأقصى للبحث على الخادم 200 حرف. يقتصر البحث على الهاتف.",
        )
    val searchingDevice = text("当前仅搜索本机记录", "Searching this device only", "البحث على الهاتف فقط")
    val searchServer = text("在当前实例中搜索", "Search this server", "البحث على هذا الخادم")
    val searchAll = text("在全部 Bot 中搜索", "Search all assistants", "البحث لدى كل المساعدين")
    val partial = text("部分记录未能读取。", "Some records couldn't be read.", "تعذّرت قراءة بعض السجلات.")
    val retry = text("重新搜索", "Search again", "إعادة البحث")
    val retryDevice = text("重新搜索本机", "Search this device again", "إعادة البحث على الهاتف")
    val unavailable = text("本机记录暂时无法读取。", "Can't read device records right now.", "تتعذّر قراءة سجلات الهاتف الآن.")
    val storageHint =
        text(
            "请重试读取本机索引，或检查手机存储空间。",
            "Try again or check the available storage on your phone.",
            "أعِد المحاولة أو تحقّق من مساحة التخزين المتاحة على الهاتف.",
        )
    val emptyServer = text("没有匹配的会话", "No matching chats", "لا توجد محادثات مطابقة")
    val emptyPartial = text("已读取的记录中没有匹配项", "No matches in the records we could read", "لا نتائج في السجلات التي أمكن قراءتها")
    val emptyDevice = text("本机没有匹配的会话", "No matching chats on this device", "لا توجد محادثات مطابقة على الهاتف")
    val me = text("我", "Me", "أنا")
    val assistant = text("助手", "Assistant", "المساعد")

    fun scope(
        selectedProfile: String?,
        botLabels: Map<String, String>,
        participantCount: Int,
        includeExternalChannels: Boolean,
    ): String {
        val range =
            selectedProfile?.let { profile -> locale.isolateTitle(botLabels[profile]?.ifBlank { profile } ?: profile) }
                ?: text(
                    "$participantCount 个 Bot",
                    if (participantCount == 1) "1 assistant" else "$participantCount assistants",
                    "عدد المساعدين: ${number(participantCount)}",
                )
        val channels =
            if (includeExternalChannels) {
                text("私聊和外部渠道", "private chats and other channels", "المحادثات الخاصة والقنوات الأخرى")
            } else {
                text("私聊", "private chats", "المحادثات الخاصة")
            }
        return text(
            "实例搜索范围 · $range · $channels，含已归档",
            "Server search · $range · $channels, including archived chats",
            "البحث على الخادم · $range · $channels، بما فيها المؤرشفة",
        )
    }

    fun chats(count: Int): String = text("会话 · $count", "Chats · $count", "المحادثات · ${number(count)}")

    fun messages(count: Int): String = text("消息 · $count", "Messages · $count", "الرسائل · ${number(count)}")

    fun history(suffix: String): String = text("历史 $suffix", "History $suffix", "السجل ${locale.isolateTitle(suffix)}")

    val findEarlier = text("查找更早消息", "Find older messages", "البحث في الرسائل الأقدم")
    val hideEarlier = text("收起更早消息", "Hide older messages", "إخفاء الرسائل الأقدم")
    val earlierPage = text("查找更早一页", "Search the previous page", "البحث في الصفحة السابقة")

    val earlierHint =
        text(
            "仅检索所选会话更早内容，不改动草稿或阅读位置。",
            "Only older messages in the selected chat are searched. Your draft and reading position stay the same.",
            "يقتصر البحث على الرسائل الأقدم في المحادثة المختارة. لن تتغيّر المسودة أو موضع القراءة.",
        )
    val restricted =
        text(
            "已限制联网访问。请在系统设置恢复网络权限后再手动查找更早消息。",
            "Network access is restricted. Allow it in system settings, then search again.",
            "الوصول إلى الشبكة مقيّد. اسمح به في إعدادات النظام ثم أعِد البحث.",
        )
    val offline =
        text(
            "当前离线，仅显示本机已加载命中。恢复网络后可手动重试。",
            "You're offline. Only matches on this device are shown. Try again when connected.",
            "لا يوجد اتصال. تظهر نتائج الهاتف فقط. أعِد المحاولة بعد الاتصال.",
        )
    val unverified =
        text(
            "Bot 名单尚未核实，仅列出当前已知会话。请检查网络后刷新目录。",
            "The assistant list hasn't been verified. Only known chats are shown. Check your connection and refresh the list.",
            "لم يتم التحقق من قائمة المساعدين. تظهر المحادثات المعروفة فقط. تحقّق من الاتصال وحدّث القائمة.",
        )
    val cancel = text("取消读取", "Cancel loading", "إلغاء التحميل")
    val retryPage = text("重试这一页", "Retry this page", "إعادة محاولة تحميل الصفحة")
    val chooseChat = text("换一条会话", "Choose another chat", "اختيار محادثة أخرى")
    val noneAvailable = text("当前没有可读取更早历史的有权会话。", "No chats with accessible earlier messages.", "لا توجد محادثات تتيح قراءة رسائل أقدم.")
    val deviceMatches = text("本机已命中 · 可手动查更早", "On this device · Search older messages", "نتائج الهاتف · البحث في رسائل أقدم")
    val otherChats = text("其他可选会话 · 需联网读历史", "Other chats · Connection required", "محادثات أخرى · تتطلب اتصالًا")
    val matched = text("本机已命中", "Found on device", "موجودة على الهاتف")
    val needsConnection = text("需联网读历史", "Connection required", "تتطلب اتصالًا")
    val atStart = text("已到开头", "Start of chat", "بداية المحادثة")

    fun pages(count: Int): String = text("已读 $count 页", "Pages read: $count", "الصفحات المقروءة: ${number(count)}")

    fun remaining(count: Int): String =
        text("展开其余 $count 条会话", "Show remaining chats ($count)", "عرض المحادثات المتبقية (${number(count)})")

    fun earlierResult(
        chat: String?,
        count: Int,
        matches: Int,
        reachedStart: Boolean,
    ): String {
        val title = chat?.let(locale::isolateTitle) ?: text("所选会话", "Selected chat", "المحادثة المختارة")
        if (count == 0 && reachedStart) return text("已到「$title」开头。", "$title · Start of chat.", "$title · بداية المحادثة.")
        val result =
            text(
                "已读「$title」更早 $count 条（命中 $matches 条），",
                "$title · Older messages read: $count · Matches: $matches. ",
                "$title · رسائل أقدم مقروءة: ${number(count)} · النتائج: ${number(matches)}. ",
            )
        return result +
            if (reachedStart) {
                text("已到开头。", "Start of chat.", "بداية المحادثة.")
            } else {
                text("本机搜索已更新。", "Device search updated.", "تم تحديث نتائج البحث على الهاتف.")
            }
    }
}

private val zhSidebar = SessionSidebarLabels(HermesLocale.ZH_CN)
private val enSidebar = SessionSidebarLabels(HermesLocale.EN)
private val arSidebar = SessionSidebarLabels(HermesLocale.AR)

internal val HermesLocale.sidebarLabels: SessionSidebarLabels
    get() =
        when (this) {
            HermesLocale.ZH_CN, HermesLocale.SYSTEM -> zhSidebar
            HermesLocale.AR -> arSidebar
            else -> enSidebar
        }
