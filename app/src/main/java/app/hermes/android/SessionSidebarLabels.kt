package app.hermes.android

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes

/** Display text only. A locale change must not invalidate a running search or change its scope. */
internal class SessionSidebarLabels(
    private val locale: HermesLocale,
    private val resources: Resources? = null,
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

    private fun string(
        @StringRes resId: Int,
        zh: String,
        en: String,
        ar: String,
    ): String = resources?.getString(resId) ?: text(zh, en, ar)

    private fun number(count: Int): String = if (locale.isRtl) "\u2066$count\u2069" else count.toString()

    val tabs =
        listOf(
            string(R.string.chat_misc_sidebar_tab_private, "私聊", "Private", "خاص"),
            string(R.string.chat_misc_sidebar_tab_groups, "群聊", "Groups", "مجموعات"),
            string(R.string.chat_misc_sidebar_tab_projects, "项目", "Projects", "مشاريع"),
        )

    val emptyGroups =
        string(R.string.chat_misc_sidebar_empty_groups, "暂无群聊会话", "No group chats yet", "لا توجد محادثات جماعية بعد")
    val emptyChats =
        string(R.string.chat_misc_sidebar_empty_chats, "暂无会话", "No chats yet", "لا توجد محادثات بعد")
    val chatsUnavailable =
        string(
            R.string.chat_misc_sidebar_chats_unavailable,
            "暂时无法打开会话",
            "Can't open chats right now",
            "يتعذّر فتح المحادثات الآن",
        )
    val reload = string(R.string.chat_misc_sidebar_reload, "重新加载", "Reload", "إعادة التحميل")
    val emptyArchive =
        string(R.string.chat_misc_sidebar_empty_archive, "暂无已归档会话", "No archived chats", "لا توجد محادثات مؤرشفة")
    val backToChats =
        string(R.string.chat_misc_sidebar_back_to_chats, "返回常用会话", "Back to chats", "العودة إلى المحادثات")
    val showArchive =
        string(R.string.chat_misc_sidebar_show_archive, "查看已归档会话", "View archived chats", "عرض المحادثات المؤرشفة")
    val archived = string(R.string.chat_misc_sidebar_archived, "已归档", "Archived", "مؤرشفة")
    val localOnly = string(R.string.chat_misc_sidebar_local_only, "仅本机", "On device only", "على الهاتف فقط")

    fun rowStatus(status: String): String =
        when (status) {
            "群聊" -> string(R.string.chat_misc_sidebar_row_group_chat, status, "Group chat", "محادثة جماعية")
            "仅查看" -> string(R.string.chat_misc_sidebar_row_view_only, status, "View only", "للعرض فقط")
            "本机草稿" -> string(R.string.chat_misc_sidebar_row_local_draft, status, "Local draft", "مسودة محلية")
            else ->
                SessionDisplayStatus.entries.firstOrNull { it.label == status }?.let { display ->
                    resources?.let(display::localizedLabel) ?: display.localizedLabel(locale)
                } ?: status
        }

    fun archiveCount(count: Int): String =
        resources?.getString(R.string.chat_misc_sidebar_archive_count, number(count))
            ?: text("已归档会话（$count）", "Archived chats ($count)", "المحادثات المؤرشفة (${number(count)})")

    fun localArchiveCount(count: Int): String =
        resources?.getString(R.string.chat_misc_sidebar_local_archive_count, number(count))
            ?: text("本机归档（$count）", "Device archive ($count)", "أرشيف الهاتف (${number(count)})")

    fun projectCount(count: Int): String =
        if (count == 0) {
            string(R.string.chat_misc_sidebar_projects_empty, "项目列表", "Projects", "المشاريع")
        } else {
            resources?.getString(R.string.chat_misc_sidebar_projects_count, number(count))
                ?: text("共 $count 个项目", "Projects ($count)", "المشاريع (${number(count)})")
        }

    val create = string(R.string.chat_misc_sidebar_create, "新建", "New", "إنشاء")
    val newProject = string(R.string.chat_misc_sidebar_new_project, "新建项目", "New project", "مشروع جديد")
    val manage = string(R.string.chat_misc_sidebar_manage, "管理", "Manage", "إدارة")
    val manageProjects = string(R.string.chat_misc_sidebar_manage_projects, "管理项目", "Manage projects", "إدارة المشاريع")
    val emptyProjects =
        string(R.string.chat_misc_sidebar_empty_projects, "暂无项目", "No projects yet", "لا توجد مشاريع بعد")
    val repository = string(R.string.chat_misc_sidebar_repository, "代码库", "Repository", "مستودع")
    val unassigned = string(R.string.chat_misc_sidebar_unassigned, "未归属", "Unassigned", "غير مخصّص")
    val expanded = string(R.string.chat_misc_sidebar_expanded, "已展开", "Expanded", "موسّع")
    val collapsed = string(R.string.chat_misc_sidebar_collapsed, "已收起", "Collapsed", "مطوي")
    val noLinkedChats =
        string(R.string.chat_misc_sidebar_no_linked_chats, "暂无关联会话", "No linked chats", "لا توجد محادثات مرتبطة")

    fun openProject(name: String): String =
        resources?.getString(R.string.chat_misc_sidebar_open_project, locale.isolateTitle(name))
            ?: text("打开项目 $name", "Open project $name", "فتح المشروع ${locale.isolateTitle(name)}")

    val searchDevice =
        string(
            R.string.chat_misc_sidebar_search_device,
            "搜索本机会话",
            "Search chats on this device",
            "البحث في محادثات الهاتف",
        )
    val searchBoth =
        string(
            R.string.chat_misc_sidebar_search_both,
            "搜索本机或当前实例",
            "Search device or server",
            "البحث على الهاتف أو الخادم",
        )
    val clear = string(R.string.chat_misc_sidebar_clear_search, "清空搜索", "Clear search", "مسح البحث")
    val limit =
        string(
            R.string.chat_misc_sidebar_search_limit,
            "服务器搜索限 200 字。已搜索本机记录。",
            "Server searches are limited to 200 characters. Searching this device only.",
            "الحد الأقصى للبحث على الخادم 200 حرف. يقتصر البحث على الهاتف.",
        )
    val searchingDevice =
        string(
            R.string.chat_misc_sidebar_searching_device,
            "当前仅搜索本机记录",
            "Searching this device only",
            "البحث على الهاتف فقط",
        )
    val searchServer =
        string(
            R.string.chat_misc_sidebar_search_server,
            "在当前实例中搜索",
            "Search this server",
            "البحث على هذا الخادم",
        )
    val searchAll =
        string(
            R.string.chat_misc_sidebar_search_all,
            "在全部 Bot 中搜索",
            "Search all assistants",
            "البحث لدى كل المساعدين",
        )
    val partial =
        string(
            R.string.chat_misc_sidebar_partial,
            "部分记录未能读取。",
            "Some records couldn't be read.",
            "تعذّرت قراءة بعض السجلات.",
        )
    val retry = string(R.string.chat_misc_sidebar_retry, "重新搜索", "Search again", "إعادة البحث")
    val retryDevice =
        string(
            R.string.chat_misc_sidebar_retry_device,
            "重新搜索本机",
            "Search this device again",
            "إعادة البحث على الهاتف",
        )
    val unavailable =
        string(
            R.string.chat_misc_sidebar_unavailable,
            "本机记录暂时无法读取。",
            "Can't read device records right now.",
            "تتعذّر قراءة سجلات الهاتف الآن.",
        )
    val storageHint =
        string(
            R.string.chat_misc_sidebar_storage_hint,
            "请重试读取本机索引，或检查手机存储空间。",
            "Try again or check the available storage on your phone.",
            "أعِد المحاولة أو تحقّق من مساحة التخزين المتاحة على الهاتف.",
        )
    val emptyServer =
        string(R.string.chat_misc_sidebar_empty_server, "没有匹配的会话", "No matching chats", "لا توجد محادثات مطابقة")
    val emptyPartial =
        string(
            R.string.chat_misc_sidebar_empty_partial,
            "已读取的记录中没有匹配项",
            "No matches in the records we could read",
            "لا نتائج في السجلات التي أمكن قراءتها",
        )
    val emptyDevice =
        string(
            R.string.chat_misc_sidebar_empty_device,
            "本机没有匹配的会话",
            "No matching chats on this device",
            "لا توجد محادثات مطابقة على الهاتف",
        )
    val me = string(R.string.chat_misc_sidebar_me, "我", "Me", "أنا")
    val assistant = string(R.string.chat_misc_sidebar_assistant, "助手", "Assistant", "المساعد")

    fun scope(
        selectedProfile: String?,
        botLabels: Map<String, String>,
        participantCount: Int,
        includeExternalChannels: Boolean,
    ): String {
        val range =
            selectedProfile?.let { profile -> locale.isolateTitle(botLabels[profile]?.ifBlank { profile } ?: profile) }
                ?: resources?.getQuantityString(
                    R.plurals.chat_misc_sidebar_scope_assistants,
                    participantCount,
                    number(participantCount),
                )
                ?: text(
                    "$participantCount 个 Bot",
                    if (participantCount == 1) "1 assistant" else "$participantCount assistants",
                    "عدد المساعدين: ${number(participantCount)}",
                )
        val channels =
            if (includeExternalChannels) {
                string(
                    R.string.chat_misc_sidebar_scope_channels_all,
                    "私聊和外部渠道",
                    "private chats and other channels",
                    "المحادثات الخاصة والقنوات الأخرى",
                )
            } else {
                string(
                    R.string.chat_misc_sidebar_scope_channels_private,
                    "私聊",
                    "private chats",
                    "المحادثات الخاصة",
                )
            }
        return resources?.getString(R.string.chat_misc_sidebar_scope_server, range, channels)
            ?: text(
                "实例搜索范围 · $range · $channels，含已归档",
                "Server search · $range · $channels, including archived chats",
                "البحث على الخادم · $range · $channels، بما فيها المؤرشفة",
            )
    }

    fun chats(count: Int): String =
        resources?.getString(R.string.chat_misc_sidebar_chats_count, number(count))
            ?: text("会话 · $count", "Chats · $count", "المحادثات · ${number(count)}")

    fun messages(count: Int): String =
        resources?.getString(R.string.chat_misc_sidebar_messages_count, number(count))
            ?: text("消息 · $count", "Messages · $count", "الرسائل · ${number(count)}")

    fun history(suffix: String): String =
        resources?.getString(R.string.chat_misc_sidebar_history_tag, locale.isolateTitle(suffix))
            ?: text("历史 $suffix", "History $suffix", "السجل ${locale.isolateTitle(suffix)}")

    val findEarlier =
        string(R.string.chat_misc_sidebar_find_earlier, "查找更早消息", "Find older messages", "البحث في الرسائل الأقدم")
    val hideEarlier =
        string(R.string.chat_misc_sidebar_hide_earlier, "收起更早消息", "Hide older messages", "إخفاء الرسائل الأقدم")
    val earlierPage =
        string(
            R.string.chat_misc_sidebar_earlier_page,
            "查找更早一页",
            "Search the previous page",
            "البحث في الصفحة السابقة",
        )

    val earlierHint =
        string(
            R.string.chat_misc_sidebar_earlier_hint,
            "仅检索所选会话更早内容，不改动草稿或阅读位置。",
            "Only older messages in the selected chat are searched. Your draft and reading position stay the same.",
            "يقتصر البحث على الرسائل الأقدم في المحادثة المختارة. لن تتغيّر المسودة أو موضع القراءة.",
        )
    val restricted =
        string(
            R.string.chat_misc_sidebar_restricted,
            "已限制联网访问。请在系统设置恢复网络权限后再手动查找更早消息。",
            "Network access is restricted. Allow it in system settings, then search again.",
            "الوصول إلى الشبكة مقيّد. اسمح به في إعدادات النظام ثم أعِد البحث.",
        )
    val offline =
        string(
            R.string.chat_misc_sidebar_offline,
            "当前离线，仅显示本机已加载命中。恢复网络后可手动重试。",
            "You're offline. Only matches on this device are shown. Try again when connected.",
            "لا يوجد اتصال. تظهر نتائج الهاتف فقط. أعِد المحاولة بعد الاتصال.",
        )
    val unverified =
        string(
            R.string.chat_misc_sidebar_unverified,
            "Bot 名单尚未核实，仅列出当前已知会话。请检查网络后刷新目录。",
            "The assistant list hasn't been verified. Only known chats are shown. Check your connection and refresh the list.",
            "لم يتم التحقق من قائمة المساعدين. تظهر المحادثات المعروفة فقط. تحقّق من الاتصال وحدّث القائمة.",
        )
    val cancel = string(R.string.chat_misc_sidebar_cancel_loading, "取消读取", "Cancel loading", "إلغاء التحميل")
    val retryPage =
        string(R.string.chat_misc_sidebar_retry_page, "重试这一页", "Retry this page", "إعادة محاولة تحميل الصفحة")
    val chooseChat =
        string(R.string.chat_misc_sidebar_choose_chat, "换一条会话", "Choose another chat", "اختيار محادثة أخرى")
    val noneAvailable =
        string(
            R.string.chat_misc_sidebar_none_available,
            "当前没有可读取更早历史的有权会话。",
            "No chats with accessible earlier messages.",
            "لا توجد محادثات تتيح قراءة رسائل أقدم.",
        )
    val deviceMatches =
        string(
            R.string.chat_misc_sidebar_device_matches,
            "本机已命中 · 可手动查更早",
            "On this device · Search older messages",
            "نتائج الهاتف · البحث في رسائل أقدم",
        )
    val otherChats =
        string(
            R.string.chat_misc_sidebar_other_chats,
            "其他可选会话 · 需联网读历史",
            "Other chats · Connection required",
            "محادثات أخرى · تتطلب اتصالًا",
        )
    val matched = string(R.string.chat_misc_sidebar_matched, "本机已命中", "Found on device", "موجودة على الهاتف")
    val needsConnection =
        string(R.string.chat_misc_sidebar_needs_connection, "需联网读历史", "Connection required", "تتطلب اتصالًا")
    val atStart = string(R.string.chat_misc_sidebar_at_start, "已到开头", "Start of chat", "بداية المحادثة")

    fun pages(count: Int): String =
        resources?.getString(R.string.chat_misc_sidebar_pages_read, number(count))
            ?: text("已读 $count 页", "Pages read: $count", "الصفحات المقروءة: ${number(count)}")

    fun remaining(count: Int): String =
        resources?.getString(R.string.chat_misc_sidebar_remaining_chats, number(count))
            ?: text("展开其余 $count 条会话", "Show remaining chats ($count)", "عرض المحادثات المتبقية (${number(count)})")

    fun earlierResult(
        chat: String?,
        count: Int,
        matches: Int,
        reachedStart: Boolean,
    ): String {
        val title =
            chat?.let(locale::isolateTitle)
                ?: string(R.string.chat_misc_sidebar_selected_chat, "所选会话", "Selected chat", "المحادثة المختارة")
        if (count == 0 && reachedStart) {
            return resources?.getString(R.string.chat_misc_sidebar_earlier_result_empty_start, title)
                ?: text("已到「$title」开头。", "$title · Start of chat.", "$title · بداية المحادثة.")
        }
        val resId =
            if (reachedStart) {
                R.string.chat_misc_sidebar_earlier_result_at_start
            } else {
                R.string.chat_misc_sidebar_earlier_result_updated
            }
        resources?.let { return it.getString(resId, title, number(count), number(matches)) }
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

internal fun HermesLocale.sidebarLabels(resources: Resources): SessionSidebarLabels = SessionSidebarLabels(this, resources)

internal fun HermesLocale.sidebarLabels(context: Context): SessionSidebarLabels =
    SessionSidebarLabels(this, context.forHermesLocale(this).resources)
