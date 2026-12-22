package app.hermes.android

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import java.util.IllegalFormatException
import java.util.Locale

/**
 * Typed string catalog mirroring `res/values/strings_parity.xml` and localized variants
 * (`values-en`, `values-ar`) for core navigation, chat, settings, approvals, error recovery,
 * onboarding, and parity feature surfaces.
 */
internal enum class AppStringKey(
    val resourceName: String,
    @param:StringRes val resId: Int,
) {
    NAV_CHATS("parity_nav_chats", R.string.parity_nav_chats),
    NAV_AGENTS("parity_nav_agents", R.string.parity_nav_agents),
    NAV_COMMAND_CENTER("parity_nav_command_center", R.string.parity_nav_command_center),
    NAV_INBOX("parity_nav_inbox", R.string.parity_nav_inbox),
    NAV_FILES("parity_nav_files", R.string.parity_nav_files),
    NAV_CAPABILITIES("parity_nav_capabilities", R.string.parity_nav_capabilities),
    NAV_MEMORY("parity_nav_memory", R.string.parity_nav_memory),
    NAV_ROUTINES("parity_nav_routines", R.string.parity_nav_routines),
    NAV_CHANNELS("parity_nav_channels", R.string.parity_nav_channels),
    NAV_GIT("parity_nav_git", R.string.parity_nav_git),
    NAV_TERMINAL("parity_nav_terminal", R.string.parity_nav_terminal),
    NAV_ANALYTICS("parity_nav_analytics", R.string.parity_nav_analytics),
    NAV_SETTINGS("parity_nav_settings", R.string.parity_nav_settings),
    NAV_SEARCH_PALETTE("parity_nav_search_palette", R.string.parity_nav_search_palette),

    ACTION_CONFIRM("parity_action_confirm", R.string.parity_action_confirm),
    ACTION_CANCEL("parity_action_cancel", R.string.parity_action_cancel),
    ACTION_SAVE("parity_action_save", R.string.parity_action_save),
    ACTION_DELETE("parity_action_delete", R.string.parity_action_delete),
    ACTION_EDIT("parity_action_edit", R.string.parity_action_edit),
    ACTION_REFRESH("parity_action_refresh", R.string.parity_action_refresh),
    ACTION_RETRY("parity_action_retry", R.string.parity_action_retry),
    ACTION_CLOSE("parity_action_close", R.string.parity_action_close),
    ACTION_COPY("parity_action_copy", R.string.parity_action_copy),
    ACTION_SHARE("parity_action_share", R.string.parity_action_share),
    ACTION_EXPORT("parity_action_export", R.string.parity_action_export),
    ACTION_IMPORT("parity_action_import", R.string.parity_action_import),
    ACTION_CONNECT("parity_action_connect", R.string.parity_action_connect),
    ACTION_DISCONNECT("parity_action_disconnect", R.string.parity_action_disconnect),
    ACTION_STOP("parity_action_stop", R.string.parity_action_stop),
    ACTION_RESUME("parity_action_resume", R.string.parity_action_resume),

    CHAT_NEW("parity_chat_new", R.string.parity_chat_new),
    CHAT_INPUT_HINT("parity_chat_input_hint", R.string.parity_chat_input_hint),
    CHAT_SEND("parity_chat_send", R.string.parity_chat_send),
    CHAT_QUEUE("parity_chat_queue", R.string.parity_chat_queue),
    CHAT_STEER("parity_chat_steer", R.string.parity_chat_steer),
    CHAT_INTERRUPT("parity_chat_interrupt", R.string.parity_chat_interrupt),
    CHAT_QUEUE_PAUSED("parity_chat_queue_paused", R.string.parity_chat_queue_paused),
    CHAT_TIMELINE_TITLE("parity_chat_timeline_title", R.string.parity_chat_timeline_title),
    CHAT_QUESTIONS_ONLY("parity_chat_questions_only", R.string.parity_chat_questions_only),
    CHAT_BRANCH_HERE("parity_chat_branch_here", R.string.parity_chat_branch_here),
    CHAT_AUTO_ARCHIVE("parity_chat_auto_archive", R.string.parity_chat_auto_archive),
    CHAT_AUTO_ARCHIVE_DAYS("parity_chat_auto_archive_days", R.string.parity_chat_auto_archive_days),

    SERVERS_TITLE("parity_servers_title", R.string.parity_servers_title),
    SERVERS_LAUNCH_MODE("parity_servers_launch_mode", R.string.parity_servers_launch_mode),
    SERVERS_SSH_TUNNEL("parity_servers_ssh_tunnel", R.string.parity_servers_ssh_tunnel),
    SERVERS_CLOUD_TITLE("parity_servers_cloud_title", R.string.parity_servers_cloud_title),
    SERVERS_WAKE("parity_servers_wake", R.string.parity_servers_wake),
    ACCOUNT_TITLE("parity_account_title", R.string.parity_account_title),
    ACCOUNT_SELF_HOSTED("parity_account_self_hosted", R.string.parity_account_self_hosted),
    ACCOUNT_PLAN_CREDITS("parity_account_plan_credits", R.string.parity_account_plan_credits),
    ACCOUNT_TOPUP_CREDITS("parity_account_topup_credits", R.string.parity_account_topup_credits),
    ACCOUNT_AUTO_RELOAD("parity_account_auto_reload", R.string.parity_account_auto_reload),
    ACCOUNT_OPEN_PORTAL("parity_account_open_portal", R.string.parity_account_open_portal),
    ACCOUNT_STEP_UP("parity_account_step_up", R.string.parity_account_step_up),

    PROVIDERS_TITLE("parity_providers_title", R.string.parity_providers_title),
    MODELS_TITLE("parity_models_title", R.string.parity_models_title),
    MODELS_REASONING("parity_models_reasoning", R.string.parity_models_reasoning),
    MODELS_FAST_MODE("parity_models_fast_mode", R.string.parity_models_fast_mode),
    MODELS_FALLBACK("parity_models_fallback", R.string.parity_models_fallback),
    MODELS_AUXILIARY("parity_models_auxiliary", R.string.parity_models_auxiliary),
    MODELS_SUBAGENTS("parity_models_subagents", R.string.parity_models_subagents),

    APPROVAL_TITLE("parity_approval_title", R.string.parity_approval_title),
    APPROVAL_ALLOW_ONCE("parity_approval_allow_once", R.string.parity_approval_allow_once),
    APPROVAL_ALLOW_SESSION("parity_approval_allow_session", R.string.parity_approval_allow_session),
    APPROVAL_ALLOW_ALWAYS("parity_approval_allow_always", R.string.parity_approval_allow_always),
    APPROVAL_DENY("parity_approval_deny", R.string.parity_approval_deny),
    APPROVAL_DENY_REASON_HINT("parity_approval_deny_reason_hint", R.string.parity_approval_deny_reason_hint),
    SECURITY_REVOKE_ALL("parity_security_revoke_all", R.string.parity_security_revoke_all),
    SECURITY_DEBUG_CONSENT("parity_security_debug_consent", R.string.parity_security_debug_consent),

    ERROR_TITLE("parity_error_title", R.string.parity_error_title),
    ERROR_SWITCH_MODEL("parity_error_switch_model", R.string.parity_error_switch_model),
    ERROR_RELOGIN("parity_error_relogin", R.string.parity_error_relogin),
    ERROR_OPEN_LOGS("parity_error_open_logs", R.string.parity_error_open_logs),
    ERROR_ARM_RETRY("parity_error_arm_retry", R.string.parity_error_arm_retry),
    ERROR_CANCEL_RETRY("parity_error_cancel_retry", R.string.parity_error_cancel_retry),
    ERROR_RETRY_COUNTDOWN("parity_error_retry_countdown", R.string.parity_error_retry_countdown),

    PREVIEW_COMMENT_MODE("parity_preview_comment_mode", R.string.parity_preview_comment_mode),
    PREVIEW_ADD_TO_COMPOSER("parity_preview_add_to_composer", R.string.parity_preview_add_to_composer),
    CURATOR_TITLE("parity_curator_title", R.string.parity_curator_title),
    STARMAP_TITLE("parity_starmap_title", R.string.parity_starmap_title),
    STARMAP_SHARE_LAYOUT("parity_starmap_share_layout", R.string.parity_starmap_share_layout),
    SYSTEM_STATUS_TITLE("parity_system_status_title", R.string.parity_system_status_title),
    SYSTEM_RUN_DOCTOR("parity_system_run_doctor", R.string.parity_system_run_doctor),
    SYSTEM_SECURITY_AUDIT("parity_system_security_audit", R.string.parity_system_security_audit),
    SYSTEM_BACKUP("parity_system_backup", R.string.parity_system_backup),
    SYSTEM_LOGS("parity_system_logs", R.string.parity_system_logs),
    VOICE_LIVE_TITLE("parity_voice_live_title", R.string.parity_voice_live_title),
    THEMES_TITLE("parity_themes_title", R.string.parity_themes_title),
    THEMES_MARKETPLACE("parity_themes_marketplace", R.string.parity_themes_marketplace),

    ONBOARDING_WELCOME("parity_onboarding_welcome", R.string.parity_onboarding_welcome),
    ONBOARDING_SKIP("parity_onboarding_skip", R.string.parity_onboarding_skip),
    ONBOARDING_NEXT("parity_onboarding_next", R.string.parity_onboarding_next),
    ONBOARDING_FINISH("parity_onboarding_finish", R.string.parity_onboarding_finish),
    LANGUAGE_TITLE("parity_language_title", R.string.parity_language_title),
    LANGUAGE_SYSTEM("parity_language_system", R.string.parity_language_system),
    LANGUAGE_SYSTEM_DESC("parity_language_system_desc", R.string.parity_language_system_desc),
    LANGUAGE_RTL_BADGE("parity_language_rtl_badge", R.string.parity_language_rtl_badge),
    LANGUAGE_NATIVE_NOTE("parity_language_native_note", R.string.parity_language_native_note),
    LANGUAGE_OPEN_SYSTEM_SETTINGS("parity_language_open_system_settings", R.string.parity_language_open_system_settings),
}

internal object AppStrings {
    private val zhCnCatalog: Map<AppStringKey, String> =
        mapOf(
            AppStringKey.NAV_CHATS to "对话",
            AppStringKey.NAV_AGENTS to "Agent",
            AppStringKey.NAV_COMMAND_CENTER to "指挥中心",
            AppStringKey.NAV_INBOX to "收件箱",
            AppStringKey.NAV_FILES to "文件与成果",
            AppStringKey.NAV_CAPABILITIES to "能力中心",
            AppStringKey.NAV_MEMORY to "记忆与星图",
            AppStringKey.NAV_ROUTINES to "定时任务",
            AppStringKey.NAV_CHANNELS to "消息渠道",
            AppStringKey.NAV_GIT to "Git 与审查",
            AppStringKey.NAV_TERMINAL to "内置终端",
            AppStringKey.NAV_ANALYTICS to "用量统计",
            AppStringKey.NAV_SETTINGS to "设置",
            AppStringKey.NAV_SEARCH_PALETTE to "全局搜索与命令面板",
            AppStringKey.ACTION_CONFIRM to "确认",
            AppStringKey.ACTION_CANCEL to "取消",
            AppStringKey.ACTION_SAVE to "保存",
            AppStringKey.ACTION_DELETE to "删除",
            AppStringKey.ACTION_EDIT to "编辑",
            AppStringKey.ACTION_REFRESH to "刷新",
            AppStringKey.ACTION_RETRY to "重试",
            AppStringKey.ACTION_CLOSE to "关闭",
            AppStringKey.ACTION_COPY to "复制",
            AppStringKey.ACTION_SHARE to "分享",
            AppStringKey.ACTION_EXPORT to "导出",
            AppStringKey.ACTION_IMPORT to "导入",
            AppStringKey.ACTION_CONNECT to "连接",
            AppStringKey.ACTION_DISCONNECT to "断开连接",
            AppStringKey.ACTION_STOP to "停止",
            AppStringKey.ACTION_RESUME to "恢复",
            AppStringKey.CHAT_NEW to "新对话",
            AppStringKey.CHAT_INPUT_HINT to "输入消息或 / 指令…",
            AppStringKey.CHAT_SEND to "发送",
            AppStringKey.CHAT_QUEUE to "排队发送",
            AppStringKey.CHAT_STEER to "插话引导",
            AppStringKey.CHAT_INTERRUPT to "打断当前回合",
            AppStringKey.CHAT_QUEUE_PAUSED to "队列已暂停，点击恢复后继续执行",
            AppStringKey.CHAT_TIMELINE_TITLE to "提问时间轴",
            AppStringKey.CHAT_QUESTIONS_ONLY to "只看提问",
            AppStringKey.CHAT_BRANCH_HERE to "从此处创建分支",
            AppStringKey.CHAT_AUTO_ARCHIVE to "不活跃自动归档",
            AppStringKey.CHAT_AUTO_ARCHIVE_DAYS to "超过 %1\$d 天未活跃自动归档（置顶除外）",
            AppStringKey.SERVERS_TITLE to "服务器与 Gateway",
            AppStringKey.SERVERS_LAUNCH_MODE to "启动连接策略",
            AppStringKey.SERVERS_SSH_TUNNEL to "SSH 隧道",
            AppStringKey.SERVERS_CLOUD_TITLE to "Hermes Cloud 托管实例",
            AppStringKey.SERVERS_WAKE to "唤醒开机",
            AppStringKey.ACCOUNT_TITLE to "账号与套餐",
            AppStringKey.ACCOUNT_SELF_HOSTED to "自托管 / 本地模式（无需 Nous 登录）",
            AppStringKey.ACCOUNT_PLAN_CREDITS to "订阅套餐额度",
            AppStringKey.ACCOUNT_TOPUP_CREDITS to "一次性充值余额",
            AppStringKey.ACCOUNT_AUTO_RELOAD to "自动充值设置",
            AppStringKey.ACCOUNT_OPEN_PORTAL to "前往 Nous Portal 管理",
            AppStringKey.ACCOUNT_STEP_UP to "完成账单权限验证",
            AppStringKey.PROVIDERS_TITLE to "AI 与云服务提供商",
            AppStringKey.MODELS_TITLE to "模型与推理设置",
            AppStringKey.MODELS_REASONING to "推理强度",
            AppStringKey.MODELS_FAST_MODE to "快速模式",
            AppStringKey.MODELS_FALLBACK to "模型回退策略",
            AppStringKey.MODELS_AUXILIARY to "辅助任务模型",
            AppStringKey.MODELS_SUBAGENTS to "子代理路由",
            AppStringKey.APPROVAL_TITLE to "需要确认操作",
            AppStringKey.APPROVAL_ALLOW_ONCE to "仅本次允许",
            AppStringKey.APPROVAL_ALLOW_SESSION to "本会话允许",
            AppStringKey.APPROVAL_ALLOW_ALWAYS to "始终允许",
            AppStringKey.APPROVAL_DENY to "拒绝",
            AppStringKey.APPROVAL_DENY_REASON_HINT to "拒绝原因（可选）",
            AppStringKey.SECURITY_REVOKE_ALL to "立即撤销授权",
            AppStringKey.SECURITY_DEBUG_CONSENT to "分享诊断日志前请确认脱敏与保留策略",
            AppStringKey.ERROR_TITLE to "任务遇到错误",
            AppStringKey.ERROR_SWITCH_MODEL to "切换模型",
            AppStringKey.ERROR_RELOGIN to "重新登录",
            AppStringKey.ERROR_OPEN_LOGS to "查看日志",
            AppStringKey.ERROR_ARM_RETRY to "恢复后重试一次",
            AppStringKey.ERROR_CANCEL_RETRY to "取消定时重试",
            AppStringKey.ERROR_RETRY_COUNTDOWN to "将在 %1\$s 后自动重试（%2\$s）",
            AppStringKey.PREVIEW_COMMENT_MODE to "元素批注模式",
            AppStringKey.PREVIEW_ADD_TO_COMPOSER to "添加批注到输入框",
            AppStringKey.CURATOR_TITLE to "Skill Curator 自动整理",
            AppStringKey.STARMAP_TITLE to "记忆星图",
            AppStringKey.STARMAP_SHARE_LAYOUT to "仅分享图谱布局",
            AppStringKey.SYSTEM_STATUS_TITLE to "系统状态与诊断",
            AppStringKey.SYSTEM_RUN_DOCTOR to "运行 Doctor 检查",
            AppStringKey.SYSTEM_SECURITY_AUDIT to "安全审计",
            AppStringKey.SYSTEM_BACKUP to "创建备份",
            AppStringKey.SYSTEM_LOGS to "实时日志",
            AppStringKey.VOICE_LIVE_TITLE to "实时语音对话",
            AppStringKey.THEMES_TITLE to "外观与主题",
            AppStringKey.THEMES_MARKETPLACE to "VS Code 主题市场",
            AppStringKey.ONBOARDING_WELCOME to "欢迎使用 Hermes",
            AppStringKey.ONBOARDING_SKIP to "跳过引导",
            AppStringKey.ONBOARDING_NEXT to "下一步",
            AppStringKey.ONBOARDING_FINISH to "开始使用",
            AppStringKey.LANGUAGE_TITLE to "应用语言",
            AppStringKey.LANGUAGE_SYSTEM to "跟随系统",
            AppStringKey.LANGUAGE_SYSTEM_DESC to "与 Android 系统应用语言保持一致（当前：%1\$s）",
            AppStringKey.LANGUAGE_RTL_BADGE to "RTL 从右到左",
            AppStringKey.LANGUAGE_NATIVE_NOTE to "支持 Android 14+ 原生分应用语言切换，即时生效且无需重启进程。",
            AppStringKey.LANGUAGE_OPEN_SYSTEM_SETTINGS to "Android 系统应用语言设置",
        )

    private val enCatalog: Map<AppStringKey, String> =
        mapOf(
            AppStringKey.NAV_CHATS to "Chats",
            AppStringKey.NAV_AGENTS to "Agents",
            AppStringKey.NAV_COMMAND_CENTER to "Command Center",
            AppStringKey.NAV_INBOX to "Inbox",
            AppStringKey.NAV_FILES to "Files & Artifacts",
            AppStringKey.NAV_CAPABILITIES to "Capabilities",
            AppStringKey.NAV_MEMORY to "Memory & Star Map",
            AppStringKey.NAV_ROUTINES to "Routines",
            AppStringKey.NAV_CHANNELS to "Channels",
            AppStringKey.NAV_GIT to "Git & Review",
            AppStringKey.NAV_TERMINAL to "Terminal",
            AppStringKey.NAV_ANALYTICS to "Usage & Stats",
            AppStringKey.NAV_SETTINGS to "Settings",
            AppStringKey.NAV_SEARCH_PALETTE to "Search & Command Palette",
            AppStringKey.ACTION_CONFIRM to "Confirm",
            AppStringKey.ACTION_CANCEL to "Cancel",
            AppStringKey.ACTION_SAVE to "Save",
            AppStringKey.ACTION_DELETE to "Delete",
            AppStringKey.ACTION_EDIT to "Edit",
            AppStringKey.ACTION_REFRESH to "Refresh",
            AppStringKey.ACTION_RETRY to "Retry",
            AppStringKey.ACTION_CLOSE to "Close",
            AppStringKey.ACTION_COPY to "Copy",
            AppStringKey.ACTION_SHARE to "Share",
            AppStringKey.ACTION_EXPORT to "Export",
            AppStringKey.ACTION_IMPORT to "Import",
            AppStringKey.ACTION_CONNECT to "Connect",
            AppStringKey.ACTION_DISCONNECT to "Disconnect",
            AppStringKey.ACTION_STOP to "Stop",
            AppStringKey.ACTION_RESUME to "Resume",
            AppStringKey.CHAT_NEW to "New Chat",
            AppStringKey.CHAT_INPUT_HINT to "Message Hermes or type / for commands…",
            AppStringKey.CHAT_SEND to "Send",
            AppStringKey.CHAT_QUEUE to "Queue",
            AppStringKey.CHAT_STEER to "Steer",
            AppStringKey.CHAT_INTERRUPT to "Interrupt Turn",
            AppStringKey.CHAT_QUEUE_PAUSED to "Queue is paused. Tap Resume to continue.",
            AppStringKey.CHAT_TIMELINE_TITLE to "Question Timeline",
            AppStringKey.CHAT_QUESTIONS_ONLY to "Questions only",
            AppStringKey.CHAT_BRANCH_HERE to "Branch from here",
            AppStringKey.CHAT_AUTO_ARCHIVE to "Auto-Archive Inactive Chats",
            AppStringKey.CHAT_AUTO_ARCHIVE_DAYS to "Archive chats inactive for %1\$d days (pinned exempt)",
            AppStringKey.SERVERS_TITLE to "Servers & Gateways",
            AppStringKey.SERVERS_LAUNCH_MODE to "Startup Launch Policy",
            AppStringKey.SERVERS_SSH_TUNNEL to "SSH Tunnel",
            AppStringKey.SERVERS_CLOUD_TITLE to "Hermes Cloud Machines",
            AppStringKey.SERVERS_WAKE to "Wake Instance",
            AppStringKey.ACCOUNT_TITLE to "Account & Plan",
            AppStringKey.ACCOUNT_SELF_HOSTED to "Self-Hosted / Local Mode (Nous sign-in optional)",
            AppStringKey.ACCOUNT_PLAN_CREDITS to "Subscription Credits",
            AppStringKey.ACCOUNT_TOPUP_CREDITS to "Top-Up Balance",
            AppStringKey.ACCOUNT_AUTO_RELOAD to "Auto-Reload Settings",
            AppStringKey.ACCOUNT_OPEN_PORTAL to "Manage in Nous Portal",
            AppStringKey.ACCOUNT_STEP_UP to "Verify Billing Scope",
            AppStringKey.PROVIDERS_TITLE to "AI & Cloud Providers",
            AppStringKey.MODELS_TITLE to "Models & Reasoning",
            AppStringKey.MODELS_REASONING to "Reasoning Effort",
            AppStringKey.MODELS_FAST_MODE to "Fast Mode",
            AppStringKey.MODELS_FALLBACK to "Fallback Policy",
            AppStringKey.MODELS_AUXILIARY to "Auxiliary Models",
            AppStringKey.MODELS_SUBAGENTS to "Subagent Routing",
            AppStringKey.APPROVAL_TITLE to "Approval Required",
            AppStringKey.APPROVAL_ALLOW_ONCE to "Allow Once",
            AppStringKey.APPROVAL_ALLOW_SESSION to "Allow for Session",
            AppStringKey.APPROVAL_ALLOW_ALWAYS to "Always Allow",
            AppStringKey.APPROVAL_DENY to "Deny",
            AppStringKey.APPROVAL_DENY_REASON_HINT to "Reason for denial (optional)",
            AppStringKey.SECURITY_REVOKE_ALL to "Revoke Access Immediately",
            AppStringKey.SECURITY_DEBUG_CONSENT to "Review redaction and retention before sharing debug logs",
            AppStringKey.ERROR_TITLE to "Task Encountered an Error",
            AppStringKey.ERROR_SWITCH_MODEL to "Switch Model",
            AppStringKey.ERROR_RELOGIN to "Sign In Again",
            AppStringKey.ERROR_OPEN_LOGS to "View Logs",
            AppStringKey.ERROR_ARM_RETRY to "Retry Once When Ready",
            AppStringKey.ERROR_CANCEL_RETRY to "Cancel Scheduled Retry",
            AppStringKey.ERROR_RETRY_COUNTDOWN to "Retrying in %1\$s (%2\$s)",
            AppStringKey.PREVIEW_COMMENT_MODE to "Comment Mode",
            AppStringKey.PREVIEW_ADD_TO_COMPOSER to "Add Comments to Composer",
            AppStringKey.CURATOR_TITLE to "Skill Curator",
            AppStringKey.STARMAP_TITLE to "Memory Star Map",
            AppStringKey.STARMAP_SHARE_LAYOUT to "Share Layout Only",
            AppStringKey.SYSTEM_STATUS_TITLE to "System Status & Diagnostics",
            AppStringKey.SYSTEM_RUN_DOCTOR to "Run Doctor",
            AppStringKey.SYSTEM_SECURITY_AUDIT to "Security Audit",
            AppStringKey.SYSTEM_BACKUP to "Create Backup",
            AppStringKey.SYSTEM_LOGS to "Live Logs",
            AppStringKey.VOICE_LIVE_TITLE to "Live Voice",
            AppStringKey.THEMES_TITLE to "Appearance & Themes",
            AppStringKey.THEMES_MARKETPLACE to "VS Code Theme Marketplace",
            AppStringKey.ONBOARDING_WELCOME to "Welcome to Hermes",
            AppStringKey.ONBOARDING_SKIP to "Skip",
            AppStringKey.ONBOARDING_NEXT to "Next",
            AppStringKey.ONBOARDING_FINISH to "Get Started",
            AppStringKey.LANGUAGE_TITLE to "App Language",
            AppStringKey.LANGUAGE_SYSTEM to "System Default",
            AppStringKey.LANGUAGE_SYSTEM_DESC to "Follows Android system language (currently: %1\$s)",
            AppStringKey.LANGUAGE_RTL_BADGE to "RTL Right-to-Left",
            AppStringKey.LANGUAGE_NATIVE_NOTE to
                "Uses Android 14+ native per-app language switching with immediate layout updates and no process restart.",
            AppStringKey.LANGUAGE_OPEN_SYSTEM_SETTINGS to "Android App Language Settings",
        )

    private val arCatalog: Map<AppStringKey, String> =
        mapOf(
            AppStringKey.NAV_CHATS to "المحادثات",
            AppStringKey.NAV_AGENTS to "الوكلاء",
            AppStringKey.NAV_COMMAND_CENTER to "مركز القيادة",
            AppStringKey.NAV_INBOX to "صندوق الوارد",
            AppStringKey.NAV_FILES to "الملفات والمخرجات",
            AppStringKey.NAV_CAPABILITIES to "مركز القدرات",
            AppStringKey.NAV_MEMORY to "الذاكرة وخريطة النجوم",
            AppStringKey.NAV_ROUTINES to "المهام المجدولة",
            AppStringKey.NAV_CHANNELS to "قنوات المراسلة",
            AppStringKey.NAV_GIT to "Git والمراجعة",
            AppStringKey.NAV_TERMINAL to "الطرفية المدمجة",
            AppStringKey.NAV_ANALYTICS to "الاستخدام والإحصاءات",
            AppStringKey.NAV_SETTINGS to "الإعدادات",
            AppStringKey.NAV_SEARCH_PALETTE to "البحث الشامل ولوحة الأوامر",
            AppStringKey.ACTION_CONFIRM to "تأكيد",
            AppStringKey.ACTION_CANCEL to "إلغاء",
            AppStringKey.ACTION_SAVE to "حفظ",
            AppStringKey.ACTION_DELETE to "حذف",
            AppStringKey.ACTION_EDIT to "تعديل",
            AppStringKey.ACTION_REFRESH to "تحديث",
            AppStringKey.ACTION_RETRY to "إعادة المحاولة",
            AppStringKey.ACTION_CLOSE to "إغلاق",
            AppStringKey.ACTION_COPY to "نسخ",
            AppStringKey.ACTION_SHARE to "مشاركة",
            AppStringKey.ACTION_EXPORT to "تصدير",
            AppStringKey.ACTION_IMPORT to "استيراد",
            AppStringKey.ACTION_CONNECT to "اتصال",
            AppStringKey.ACTION_DISCONNECT to "قطع الاتصال",
            AppStringKey.ACTION_STOP to "إيقاف",
            AppStringKey.ACTION_RESUME to "استئناف",
            AppStringKey.CHAT_NEW to "محادثة جديدة",
            AppStringKey.CHAT_INPUT_HINT to "اكتب رسالة أو أمر /…",
            AppStringKey.CHAT_SEND to "إرسال",
            AppStringKey.CHAT_QUEUE to "إضافة للطابور",
            AppStringKey.CHAT_STEER to "توجيه أثناء التنفيذ",
            AppStringKey.CHAT_INTERRUPT to "مقاطعة الجولة الحالية",
            AppStringKey.CHAT_QUEUE_PAUSED to "تم إيقاف الطابور مؤقتًا. اضغط استئناف للمتابعة.",
            AppStringKey.CHAT_TIMELINE_TITLE to "الخط الزمني للأسئلة",
            AppStringKey.CHAT_QUESTIONS_ONLY to "الأسئلة فقط",
            AppStringKey.CHAT_BRANCH_HERE to "إنشاء فرع من هنا",
            AppStringKey.CHAT_AUTO_ARCHIVE to "الأرشفة التلقائية للمحادثات الخاملة",
            AppStringKey.CHAT_AUTO_ARCHIVE_DAYS to "أرشفة المحادثات الخاملة لأكثر من %1\$d يومًا (باستثناء المثبّتة)",
            AppStringKey.SERVERS_TITLE to "الخوادم وبوابات Gateway",
            AppStringKey.SERVERS_LAUNCH_MODE to "سياسة الاتصال عند البدء",
            AppStringKey.SERVERS_SSH_TUNNEL to "نفق SSH",
            AppStringKey.SERVERS_CLOUD_TITLE to "خوادم Hermes Cloud المستضافة",
            AppStringKey.SERVERS_WAKE to "إيقاظ الخادم",
            AppStringKey.ACCOUNT_TITLE to "الحساب والباقة",
            AppStringKey.ACCOUNT_SELF_HOSTED to "وضع الاستضافة الذاتية / المحلي (تسجيل Nous اختياري)",
            AppStringKey.ACCOUNT_PLAN_CREDITS to "رصيد الاشتراك",
            AppStringKey.ACCOUNT_TOPUP_CREDITS to "رصيد الشحن الإضافي",
            AppStringKey.ACCOUNT_AUTO_RELOAD to "إعدادات الشحن التلقائي",
            AppStringKey.ACCOUNT_OPEN_PORTAL to "الإدارة عبر بوابة Nous",
            AppStringKey.ACCOUNT_STEP_UP to "التحقق من صلاحية الفوترة",
            AppStringKey.PROVIDERS_TITLE to "مزوّدو الذكاء الاصطناعي والسحابة",
            AppStringKey.MODELS_TITLE to "النماذج والاستدلال",
            AppStringKey.MODELS_REASONING to "مستوى الاستدلال",
            AppStringKey.MODELS_FAST_MODE to "الوضع السريع",
            AppStringKey.MODELS_FALLBACK to "سياسة النموذج الاحتياطي",
            AppStringKey.MODELS_AUXILIARY to "النماذج المساعدة",
            AppStringKey.MODELS_SUBAGENTS to "توجيه الوكلاء الفرعيين",
            AppStringKey.APPROVAL_TITLE to "موافقة مطلوبة",
            AppStringKey.APPROVAL_ALLOW_ONCE to "السماح هذه المرة",
            AppStringKey.APPROVAL_ALLOW_SESSION to "السماح لهذه الجلسة",
            AppStringKey.APPROVAL_ALLOW_ALWAYS to "السماح دائمًا",
            AppStringKey.APPROVAL_DENY to "رفض",
            AppStringKey.APPROVAL_DENY_REASON_HINT to "سبب الرفض (اختياري)",
            AppStringKey.SECURITY_REVOKE_ALL to "سحب الصلاحيات فورًا",
            AppStringKey.SECURITY_DEBUG_CONSENT to "يرجى مراجعة التنقيح ومدة الاحتفاظ قبل مشاركة السجلات",
            AppStringKey.ERROR_TITLE to "واجهت المهمة خطأً",
            AppStringKey.ERROR_SWITCH_MODEL to "تبديل النموذج",
            AppStringKey.ERROR_RELOGIN to "إعادة تسجيل الدخول",
            AppStringKey.ERROR_OPEN_LOGS to "عرض السجلات",
            AppStringKey.ERROR_ARM_RETRY to "إعادة المحاولة مرة واحدة عند الجاهزية",
            AppStringKey.ERROR_CANCEL_RETRY to "إلغاء إعادة المحاولة المجدولة",
            AppStringKey.ERROR_RETRY_COUNTDOWN to "إعادة المحاولة خلال %1\$s (%2\$s)",
            AppStringKey.PREVIEW_COMMENT_MODE to "وضع التعليق على العناصر",
            AppStringKey.PREVIEW_ADD_TO_COMPOSER to "إضافة التعليقات إلى المحرر",
            AppStringKey.CURATOR_TITLE to "منظّم المهارات التلقائي",
            AppStringKey.STARMAP_TITLE to "خريطة نجوم الذاكرة",
            AppStringKey.STARMAP_SHARE_LAYOUT to "مشاركة التخطيط فقط",
            AppStringKey.SYSTEM_STATUS_TITLE to "حالة النظام والتشخيص",
            AppStringKey.SYSTEM_RUN_DOCTOR to "تشغيل فحص Doctor",
            AppStringKey.SYSTEM_SECURITY_AUDIT to "تدقيق الأمان",
            AppStringKey.SYSTEM_BACKUP to "إنشاء نسخة احتياطية",
            AppStringKey.SYSTEM_LOGS to "السجلات المباشرة",
            AppStringKey.VOICE_LIVE_TITLE to "المحادثة الصوتية المباشرة",
            AppStringKey.THEMES_TITLE to "المظهر والسمات",
            AppStringKey.THEMES_MARKETPLACE to "سوق سمات VS Code",
            AppStringKey.ONBOARDING_WELCOME to "مرحبًا بك في Hermes",
            AppStringKey.ONBOARDING_SKIP to "تخطي",
            AppStringKey.ONBOARDING_NEXT to "التالي",
            AppStringKey.ONBOARDING_FINISH to "ابدأ الاستخدام",
            AppStringKey.LANGUAGE_TITLE to "لغة التطبيق",
            AppStringKey.LANGUAGE_SYSTEM to "لغة النظام الافتراضية",
            AppStringKey.LANGUAGE_SYSTEM_DESC to "يتبع لغة نظام Android (حاليًا: %1\$s)",
            AppStringKey.LANGUAGE_RTL_BADGE to "RTL من اليمين إلى اليسار",
            AppStringKey.LANGUAGE_NATIVE_NOTE to
                "يستخدم ميزة لغة التطبيق الأصلية في Android 14+ مع تحديث فوري للتخطيط دون إعادة تشغيل العملية.",
            AppStringKey.LANGUAGE_OPEN_SYSTEM_SETTINGS to "إعدادات لغة التطبيق في Android",
        )

    private val extraCoreOverrides: Map<HermesLocale, Map<AppStringKey, String>> =
        mapOf(
            HermesLocale.JA to
                mapOf(
                    AppStringKey.NAV_CHATS to "チャット",
                    AppStringKey.NAV_SETTINGS to "設定",
                    AppStringKey.CHAT_NEW to "新しいチャット",
                    AppStringKey.CHAT_SEND to "送信",
                    AppStringKey.LANGUAGE_TITLE to "アプリの言語",
                    AppStringKey.LANGUAGE_SYSTEM to "システム設定に従う",
                    AppStringKey.LANGUAGE_OPEN_SYSTEM_SETTINGS to "Android アプリの言語設定",
                ),
            HermesLocale.KO to
                mapOf(
                    AppStringKey.NAV_CHATS to "채팅",
                    AppStringKey.NAV_SETTINGS to "설정",
                    AppStringKey.CHAT_NEW to "새 채팅",
                    AppStringKey.CHAT_SEND to "보내기",
                    AppStringKey.LANGUAGE_TITLE to "앱 언어",
                    AppStringKey.LANGUAGE_SYSTEM to "시스템 기본값",
                    AppStringKey.LANGUAGE_OPEN_SYSTEM_SETTINGS to "Android 앱 언어 설정",
                ),
            HermesLocale.DE to
                mapOf(
                    AppStringKey.NAV_CHATS to "Chats",
                    AppStringKey.NAV_SETTINGS to "Einstellungen",
                    AppStringKey.CHAT_NEW to "Neuer Chat",
                    AppStringKey.CHAT_SEND to "Senden",
                    AppStringKey.LANGUAGE_TITLE to "App-Sprache",
                    AppStringKey.LANGUAGE_SYSTEM to "Systemstandard",
                    AppStringKey.LANGUAGE_OPEN_SYSTEM_SETTINGS to "Android App-Spracheinstellungen",
                ),
            HermesLocale.FR to
                mapOf(
                    AppStringKey.NAV_CHATS to "Discussions",
                    AppStringKey.NAV_SETTINGS to "Paramètres",
                    AppStringKey.CHAT_NEW to "Nouvelle discussion",
                    AppStringKey.CHAT_SEND to "Envoyer",
                    AppStringKey.LANGUAGE_TITLE to "Langue de l'application",
                    AppStringKey.LANGUAGE_SYSTEM to "Langue du système",
                    AppStringKey.LANGUAGE_OPEN_SYSTEM_SETTINGS to "Paramètres de langue Android",
                ),
            HermesLocale.ES to
                mapOf(
                    AppStringKey.NAV_CHATS to "Chats",
                    AppStringKey.NAV_SETTINGS to "Configuración",
                    AppStringKey.CHAT_NEW to "Nuevo chat",
                    AppStringKey.CHAT_SEND to "Enviar",
                    AppStringKey.LANGUAGE_TITLE to "Idioma de la aplicación",
                    AppStringKey.LANGUAGE_SYSTEM to "Predeterminado del sistema",
                    AppStringKey.LANGUAGE_OPEN_SYSTEM_SETTINGS to "Ajustes de idioma de Android",
                ),
            HermesLocale.PT_BR to
                mapOf(
                    AppStringKey.NAV_CHATS to "Conversas",
                    AppStringKey.NAV_SETTINGS to "Configurações",
                    AppStringKey.CHAT_NEW to "Nova conversa",
                    AppStringKey.CHAT_SEND to "Enviar",
                    AppStringKey.LANGUAGE_TITLE to "Idioma do aplicativo",
                    AppStringKey.LANGUAGE_SYSTEM to "Padrão do sistema",
                    AppStringKey.LANGUAGE_OPEN_SYSTEM_SETTINGS to "Configurações de idioma do Android",
                ),
        )

    fun get(
        context: Context,
        key: AppStringKey,
        vararg args: Any,
    ): String {
        val fromResources =
            runCatching {
                if (args.isEmpty()) context.getString(key.resId) else context.getString(key.resId, *args)
            }.getOrNull()
        if (!fromResources.isNullOrEmpty()) return fromResources
        val fallbackLocale = resolveHermesLocale(Locale.getDefault().toLanguageTag())
        return resolve(fallbackLocale, key, *args)
    }

    fun resolve(
        locale: HermesLocale,
        key: AppStringKey,
        vararg args: Any,
    ): String {
        val template =
            when (locale) {
                HermesLocale.ZH_CN -> zhCnCatalog[key]
                HermesLocale.EN -> enCatalog[key]
                HermesLocale.AR -> arCatalog[key]
                HermesLocale.SYSTEM -> zhCnCatalog[key]
                else -> extraCoreOverrides[locale]?.get(key) ?: enCatalog[key]
            } ?: enCatalog[key] ?: zhCnCatalog[key].orEmpty()
        if (args.isEmpty()) return template
        val javaLocale = locale.toJavaLocale() ?: Locale.ROOT
        return try {
            String.format(javaLocale, template, *args)
        } catch (_: IllegalFormatException) {
            template
        }
    }
}

/**
 * Returns `true` ONLY when Android's active [android.content.res.Configuration] primary locale
 * actually maps to an XML bucket (`values/`, `values-en/`, `values-ar/`) matching [effective].
 * Prevents unsupported OS locales (e.g. `th-TH`, `vi-VN`, `pl-PL`) or pre-recreate configurations
 * from falling back to default Chinese XML when [effective] is English or Arabic.
 */
internal fun shouldUseAndroidResourcesForLocale(
    effective: HermesLocale,
    configPrimaryLocale: Locale?,
): Boolean {
    val lang = configPrimaryLocale?.language?.lowercase(Locale.ROOT) ?: return false
    return when (effective) {
        HermesLocale.ZH_CN -> lang == "zh"
        HermesLocale.EN -> lang == "en"
        HermesLocale.AR -> lang == "ar"
        else -> false
    }
}

@Composable
internal fun hermesString(
    key: AppStringKey,
    vararg args: Any,
): String {
    val context = LocalContext.current
    val effective = LocalHermesLocale.current
    val configLocales = LocalConfiguration.current.locales
    val configPrimary = if (!configLocales.isEmpty) configLocales[0] else null
    if (!shouldUseAndroidResourcesForLocale(effective, configPrimary)) {
        return AppStrings.resolve(effective, key, *args)
    }
    return runCatching {
        AppStrings.get(context, key, *args)
    }.getOrElse {
        AppStrings.resolve(effective, key, *args)
    }
}
