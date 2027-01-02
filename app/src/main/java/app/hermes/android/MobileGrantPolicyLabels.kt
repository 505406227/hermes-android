package app.hermes.android

import android.content.Context
import android.content.res.Resources
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes

/**
 * Localized copy for phone capability authorization, execution ledger,
 * calendar grant configuration, and partner quick-action accessibility labels.
 *
 * When a [Context] is supplied, all strings resolve from `strings_grants.xml`
 * through [Context.forHermesLocale] across all 9 supported locales. Without a
 * [Context] (plain JVM unit tests and non-Context callers), falls back to the
 * built-in ZH/EN/AR copy.
 *
 * Strictly presentation-only: never alters grant policy evaluation or permissions.
 */
internal class MobileGrantPolicyLabels(
    private val locale: HermesLocale,
    context: Context? = null,
) {
    private val localizedRes: Resources? = context?.forHermesLocale(locale)?.resources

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

    private fun str(
        @StringRes resId: Int,
        fallback: () -> String,
    ): String = localizedRes?.getString(resId) ?: fallback()

    private fun fmt(
        @StringRes resId: Int,
        vararg args: Any,
        fallback: () -> String,
    ): String = localizedRes?.getString(resId, *args) ?: fallback()

    private fun plural(
        @PluralsRes resId: Int,
        count: Int,
        fallback: () -> String,
    ): String = localizedRes?.getQuantityString(resId, count, count) ?: fallback()

    // MainActivity partner quick-action accessibility label
    val openPartnerQuickActions =
        str(R.string.grants_open_partner_quick_actions) {
            text(
                "打开伙伴快捷操作",
                "Open partner quick actions",
                "فتح الإجراءات السريعة للشريك",
            )
        }

    // ParityOpsRoutes screen title, notices, and pairing actions
    val screenTitle =
        str(R.string.grants_screen_title) {
            text(
                "手机能力授权与执行账本",
                "Phone capabilities & execution log",
                "صلاحيات الهاتف وسجل التنفيذ",
            )
        }
    val calendarMigrationError =
        str(R.string.grants_calendar_migration_error) {
            text(
                "旧的本机日历授权未能自动合并，请检查授权记录后再试。",
                "Older local calendar permissions couldn't be merged automatically. Review the entries and try again.",
                "تعذّر دمج أذونات التقويم المحلي القديمة تلقائيًا. راجع السجلات وحاول مرة أخرى.",
            )
        }
    val hidePairingPanel =
        str(R.string.grants_hide_pairing_panel) {
            text(
                "收起本机配对与共享配置",
                "Hide pairing & sharing setup",
                "إخفاء إعداد الاقتران والمشاركة",
            )
        }
    val managePairingPanel =
        str(R.string.grants_manage_pairing_panel) {
            text(
                "管理本机配对与手机共享",
                "Manage pairing & phone sharing",
                "إدارة الاقتران ومشاركة الهاتف",
            )
        }
    val refreshPairingStatus =
        str(R.string.grants_refresh_pairing_status) {
            text("刷新配对状态", "Refresh pairing status", "تحديث حالة الاقتران")
        }
    val pairThisPhoneNow =
        str(R.string.grants_pair_this_phone_now) {
            text("立即配对本机手机", "Pair this phone", "اقتران هذا الهاتف الآن")
        }
    val pairingDoneManageGrants =
        str(R.string.grants_pairing_done_manage) {
            text(
                "已完成配对，进入自主授权管理",
                "Pairing done — open permission controls",
                "اكتمل الاقتران — فتح إدارة الأذونات",
            )
        }

    fun unpairedWithLocalCalendarNotice(botLabel: String): String {
        val bot = locale.isolateTitle(botLabel)
        return fmt(R.string.grants_unpaired_with_local_calendar_notice, bot) {
            text(
                "当前 Bot（$bot）尚未完成手机配对；本机日历无需配对即可直接使用。完成本机配对后，还可管理提醒、通讯录、健康、定位等自主授权策略。",
                "$bot isn't paired with this phone yet. Local calendar works without pairing; " +
                    "pair to manage reminders, contacts, health, and location.",
                "لم يقترن $bot بهذا الهاتف بعد. يعمل التقويم المحلي دون اقتران؛ " +
                    "قم بالاقتران لإدارة التذكيرات وجهات الاتصال والصحة والموقع.",
            )
        }
    }

    fun unpairedNotice(botLabel: String): String {
        val bot = locale.isolateTitle(botLabel)
        return fmt(R.string.grants_unpaired_notice, bot) {
            text(
                "当前 Bot（$bot）尚未完成手机配对。完成本机配对后，还可管理日历、提醒、通讯录、健康、定位等自主授权策略。",
                "$bot isn't paired with this phone yet. Pair this phone to manage " +
                    "calendar, reminders, contacts, health, and location permissions.",
                "لم يقترن $bot بهذا الهاتف بعد. قم بالاقتران لإدارة أذونات " +
                    "التقويم والتذكيرات وجهات الاتصال والصحة والموقع.",
            )
        }
    }

    // Overview headers, notices, and badges
    val storeCorruptedBanner =
        str(R.string.grants_store_corrupted_banner) {
            text(
                "当前 Bot 的手机授权记录已损坏，所有授权已自动停用。请前往「手机共享」页手动重置并重新配对（权限将从空开始）。",
                "Phone permission records for this bot are corrupted, so all grants are disabled. " +
                    "Reset and pair again under Phone Sharing (permissions start empty).",
                "سجلات أذونات الهاتف لهذا البوت تالفة، لذلك تم تعطيل جميع الصلاحيات. " +
                    "أعد الضبط والاقتران من صفحة مشاركة الهاتف (الصلاحيات تبدأ فارغة).",
            )
        }
    val serverReadOnlyBanner =
        str(R.string.grants_server_read_only_banner) {
            text(
                "当前服务端仅支持只读日历与位置；手机文件与屏幕操控不受影响。",
                "This server only supports read-only calendar and location. Phone files and screen control are unaffected.",
                "يدعم هذا الخادم التقويم والموقع للقراءة فقط. ملفات الهاتف والتحكم بالشاشة غير متأثرين.",
            )
        }
    val serverNoSyncBanner =
        str(R.string.grants_server_no_sync_banner) {
            text(
                "当前服务端未开启手机同步服务；手机文件与屏幕操控仍可独立使用。",
                "Phone sync isn't enabled on this server. Phone files and screen control can still be used independently.",
                "مزامنة الهاتف غير مفعّلة على هذا الخادم. لا يزال بإمكانك استخدام ملفات الهاتف والتحكم بالشاشة بشكل مستقل.",
            )
        }
    val availableSectionHeader =
        str(R.string.grants_available_section_header) {
            text("可授权能力", "Available capabilities", "الصلاحيات المتاحة")
        }

    fun activeSectionHeader(count: Int): String =
        fmt(R.string.grants_active_section_header, count) {
            text("已授权（$count）", "Granted ($count)", "الممنوحة ($count)")
        }

    val badgeBlocked = str(R.string.grants_badge_blocked) { text("已禁止", "Blocked", "محظور") }
    val badgeLegacy = str(R.string.grants_badge_legacy) { text("旧规则", "Legacy", "قاعدة قديمة") }
    val badgeEnableAccessibility =
        str(R.string.grants_badge_enable_accessibility) {
            text("开启无障碍", "Turn on Accessibility", "تفعيل إمكانية الوصول")
        }
    val badgeGrant = str(R.string.grants_badge_grant) { text("去授权", "Grant access", "منح الإذن") }
    val badgeEnabled = str(R.string.grants_badge_enabled) { text("已开启", "Active", "مفعّل") }
    val badgeAskEveryTime =
        str(R.string.grants_badge_ask_every_time) {
            text("按需确认", "Ask each time", "التأكيد عند الحاجة")
        }
    val notAuthorized = str(R.string.grants_not_authorized) { text("未授权", "Not granted", "غير ممنوح") }
    val denied = str(R.string.grants_denied) { text("已拒绝", "Denied", "مرفوض") }
    val revoked = str(R.string.grants_revoked) { text("已撤销", "Revoked", "ملغى") }
    val consumedOnce = str(R.string.grants_consumed_once) { text("单次已使用", "Used once", "استُخدم مرة واحدة") }
    val expired = str(R.string.grants_expired) { text("已过期", "Expired", "منتهي الصلاحية") }
    val legacyRevokeHint =
        str(R.string.grants_legacy_revoke_hint) {
            text("旧规则 · 点此撤销", "Legacy rule · Tap to revoke", "قاعدة قديمة · انقر للإلغاء")
        }
    val autoExecuteShort = str(R.string.grants_auto_execute_short) { text("自动执行", "Auto", "تلقائي") }
    val confirmExecuteShort = str(R.string.grants_confirm_execute_short) { text("确认执行", "Confirm", "تأكيد") }
    val folderSyncFailed =
        str(R.string.grants_folder_sync_failed) {
            text(
                "共享文件夹状态同步失败，请重新核对。",
                "Failed to sync shared folder status. Check again.",
                "تعذرت مزامنة حالة المجلد المشترك. أعد التحقق.",
            )
        }
    val autoRollbackFailed =
        str(R.string.grants_auto_rollback_failed) {
            text(
                "未能自动撤回刚才保存的授权规则，请前往能力列表核对或撤销。",
                "Couldn't roll back the saved rule automatically. Review or revoke it in the list.",
                "تعذّر التراجع عن القاعدة المحفوظة تلقائيًا. راجعها أو ألغها من القائمة.",
            )
        }
    val savedButFolderSyncFailed =
        str(R.string.grants_saved_but_folder_sync_failed) {
            text(
                "授权规则已保存，但文件夹同步失败，请前往能力列表核对或重试。",
                "Rule saved, but folder sync failed. Review or retry from the list.",
                "تم حفظ القاعدة لكن فشلت مزامنة المجلد. راجعها أو أعد المحاولة.",
            )
        }
    val confirmRevokeAll =
        str(R.string.grants_confirm_revoke_all) {
            text("确定撤销全部？", "Confirm revoke all?", "تأكيد إلغاء الكل؟")
        }
    val revokeAllGrants =
        str(R.string.grants_revoke_all) {
            text("撤销全部授权", "Revoke all permissions", "إلغاء جميع الصلاحيات")
        }
    val revokeAllCalendarGrants =
        str(R.string.grants_revoke_all_calendar) {
            text("撤销全部日历授权", "Revoke all calendar access", "إلغاء جميع أذونات التقويم")
        }
    val localCalendarCorrupted =
        str(R.string.grants_local_calendar_corrupted) {
            text(
                "本机日历授权记录已损坏，当前已停用修改。请前往「手机共享」页手动重置后再重新授权。",
                "Local calendar permission records are corrupted and locked. Reset in Phone Sharing before granting again.",
                "سجلات أذونات التقويم المحلي تالفة ومقفلة. أعد الضبط من صفحة مشاركة الهاتف.",
            )
        }
    val saveCalendarFailed =
        str(R.string.grants_save_calendar_failed) {
            text(
                "保存日历授权失败，请重试。",
                "Couldn't save calendar permission. Try again.",
                "تعذّر حفظ إذن التقويم. أعد المحاولة.",
            )
        }
    val revokeCorrupted =
        str(R.string.grants_revoke_corrupted) {
            text(
                "手机授权记录已损坏，未能持久化撤销；本机进行中的请求已尝试停止，请前往「手机共享」页手动重置并重新配对。",
                "Permission records are corrupted so revocation couldn't be saved. " +
                    "Active requests were signaled to stop; reset and pair again in Phone Sharing.",
                "سجلات الأذونات تالفة ولم يتم حفظ الإلغاء. تم إرسال إيقاف للطلبات النشطة؛ أعد الضبط والاقتران.",
            )
        }
    val revokeFailedFallback =
        str(R.string.grants_revoke_failed_fallback) {
            text(
                "撤销未完成，请检查存储状态后重试。",
                "Revocation didn't finish. Check storage and try again.",
                "لم يكتمل الإلغاء. تحقّق من التخزين وحاول مجددًا.",
            )
        }

    fun revokeFailedWithReason(reason: String): String {
        val safe = locale.isolateTitle(reason)
        return fmt(R.string.grants_revoke_failed_with_reason, safe) {
            text("撤销未完成：$safe", "Revocation incomplete: $safe", "لم يكتمل الإلغاء: $safe")
        }
    }

    fun localCalendarSectionHeader(count: Int): String =
        if (count > 1) {
            fmt(R.string.grants_local_calendar_section_header_count, count) {
                text("本机日历授权（$count）", "Local calendar access ($count)", "أذونات التقويم المحلي ($count)")
            }
        } else {
            str(R.string.grants_local_calendar_section_header) {
                text("本机日历授权", "Local calendar access", "إذن التقويم المحلي")
            }
        }

    // Durations & remaining time
    fun durationLabel(duration: MobileGrantDuration): String =
        when (duration) {
            MobileGrantDuration.DENY -> str(R.string.grants_duration_deny) { text("拒绝", "Deny", "رفض") }
            MobileGrantDuration.ONCE -> str(R.string.grants_duration_once) { text("仅本次", "Once", "مرة واحدة") }
            MobileGrantDuration.DURING_TASK ->
                str(R.string.grants_duration_during_task) {
                    text("任务期间", "During task", "أثناء المهمة")
                }
            MobileGrantDuration.TIMED_CUSTOM ->
                str(R.string.grants_duration_timed_custom) {
                    text("自定义限时", "Time-limited", "مدة محددة")
                }
            MobileGrantDuration.PERSISTENT_UNTIL_REVOKED ->
                str(R.string.grants_duration_persistent) {
                    text("持续至主动撤销", "Until revoked", "حتى الإلغاء")
                }
        }

    fun durationSummary(
        grant: MobileCapabilityGrant,
        nowWallMs: Long,
    ): String =
        when {
            grant.isRevoked -> revoked
            grant.isConsumed -> consumedOnce
            grant.isExpired(nowWallMs) -> expired
            grant.duration == MobileGrantDuration.DENY -> denied
            grant.duration == MobileGrantDuration.ONCE -> durationLabel(MobileGrantDuration.ONCE)
            grant.duration == MobileGrantDuration.DURING_TASK ->
                str(R.string.grants_duration_current_task) {
                    text("当前任务期间", "During current task", "أثناء المهمة الحالية")
                }
            grant.duration == MobileGrantDuration.PERSISTENT_UNTIL_REVOKED ->
                durationLabel(MobileGrantDuration.PERSISTENT_UNTIL_REVOKED)
            grant.duration == MobileGrantDuration.TIMED_CUSTOM -> {
                val remaining = remainingShort(grant.expiresAtWallMs, nowWallMs)
                fmt(R.string.grants_duration_timed_summary, remaining) {
                    text("限时 · $remaining", "Timed · $remaining", "مؤقت · $remaining")
                }
            }
            else -> durationLabel(grant.duration)
        }

    fun compactDurationTag(
        grant: MobileCapabilityGrant,
        nowWallMs: Long,
    ): String? =
        when (grant.duration) {
            MobileGrantDuration.ONCE -> durationLabel(MobileGrantDuration.ONCE)
            MobileGrantDuration.DURING_TASK -> durationLabel(MobileGrantDuration.DURING_TASK)
            MobileGrantDuration.TIMED_CUSTOM -> remainingShort(grant.expiresAtWallMs, nowWallMs)
            else -> null
        }

    fun remainingShort(
        expiresAtWallMs: Long?,
        nowWallMs: Long,
    ): String {
        val sec = (((expiresAtWallMs ?: nowWallMs) - nowWallMs) / 1_000L).coerceAtLeast(0L)
        return when {
            sec >= 86_400L -> {
                val d = sec / 86_400L
                fmt(R.string.grants_remaining_days, d) {
                    text("剩 $d 天", "${d}d left", "متبقٍ $d يوم")
                }
            }
            sec >= 3_600L -> {
                val h = sec / 3_600L
                fmt(R.string.grants_remaining_hours, h) {
                    text("剩 $h 小时", "${h}h left", "متبقٍ $h ساعة")
                }
            }
            sec >= 60L -> {
                val m = (sec + 59L) / 60L
                fmt(R.string.grants_remaining_minutes, m) {
                    text("剩 $m 分钟", "${m}m left", "متبقٍ $m دقيقة")
                }
            }
            else ->
                fmt(R.string.grants_remaining_seconds, sec) {
                    text("剩 $sec 秒", "${sec}s left", "متبقٍ $sec ثانية")
                }
        }
    }

    fun presetMinutesLabel(minutes: Long): String =
        when {
            minutes >= 1_440L -> {
                val d = minutes / 1_440L
                fmt(R.string.grants_preset_days, d) { text("$d 天", "${d}d", "$d يوم") }
            }
            minutes >= 60L -> {
                val h = minutes / 60L
                fmt(R.string.grants_preset_hours, h) { text("$h 小时", "${h}h", "$h ساعة") }
            }
            else -> fmt(R.string.grants_preset_minutes, minutes) { text("$minutes 分钟", "${minutes}m", "$minutes دقيقة") }
        }

    // Confirmation modes & operations
    fun confirmationModeLabel(mode: MobileConfirmationMode): String =
        when (mode) {
            MobileConfirmationMode.ALWAYS_ASK ->
                str(R.string.grants_confirmation_always_ask) {
                    text("每次确认", "Ask every time", "تأكيد في كل مرة")
                }
            MobileConfirmationMode.AUTO_IN_SCOPE ->
                str(R.string.grants_confirmation_auto_in_scope) {
                    text("范围内自动执行", "Auto in scope", "تلقائي ضمن النطاق")
                }
        }

    fun operationTypeLabel(op: MobileOperationType): String =
        when (op) {
            MobileOperationType.READ -> str(R.string.grants_op_read) { text("读取", "Read", "قراءة") }
            MobileOperationType.CREATE -> str(R.string.grants_op_create) { text("创建", "Create", "إنشاء") }
            MobileOperationType.UPDATE -> str(R.string.grants_op_update) { text("修改", "Update", "تعديل") }
            MobileOperationType.DELETE -> str(R.string.grants_op_delete) { text("删除", "Delete", "حذف") }
            MobileOperationType.SEND -> str(R.string.grants_op_send) { text("发送", "Send", "إرسال") }
            MobileOperationType.EXECUTE -> str(R.string.grants_op_execute) { text("执行", "Execute", "تنفيذ") }
        }

    fun operationLabelFor(
        capability: MobileCapability,
        op: MobileOperationType,
    ): String =
        if (capability == MobileCapability.REMINDERS && op == MobileOperationType.DELETE) {
            str(R.string.grants_op_reminders_cancel) {
                text("取消应用闹钟或倒计时", "Cancel alarms or timers", "إلغاء المنبّهات أو المؤقتات")
            }
        } else {
            operationTypeLabel(op)
        }

    val noOperationSelected =
        str(R.string.grants_no_operation_selected) {
            text("未选择操作", "No actions selected", "لم يتم اختيار إجراءات")
        }
    val listSeparator = fmt(R.string.grants_list_pair, "", "") { text("、", ", ", "، ") }

    // Capabilities hints & scope labels
    fun capabilityHint(
        capability: MobileCapability,
        localCalendarHandlerEnabled: Boolean = false,
    ): String =
        when (capability) {
            MobileCapability.CALENDAR ->
                if (localCalendarHandlerEnabled) {
                    str(R.string.grants_capability_hint_calendar_full) {
                        text(
                            "查看、新建、修改与删除日程",
                            "View, create, edit, and delete events",
                            "عرض الأحداث وإنشاؤها وتعديلها وحذفها",
                        )
                    }
                } else {
                    str(R.string.grants_capability_hint_calendar_basic) {
                        text("查看与新建日程", "View and create events", "عرض الأحداث وإنشاؤها")
                    }
                }
            MobileCapability.REMINDERS ->
                str(R.string.grants_capability_hint_reminders) {
                    text("提醒事项与倒计时", "Reminders and timers", "التذكيرات والمؤقتات")
                }
            MobileCapability.LOCATION ->
                str(R.string.grants_capability_hint_location) {
                    text("城市或精确位置", "City or precise location", "المدينة أو الموقع الدقيق")
                }
            MobileCapability.CONTACTS ->
                str(R.string.grants_capability_hint_contacts) {
                    text("按字段查找联系人", "Search selected contact fields", "البحث في حقول جهات الاتصال المحددة")
                }
            MobileCapability.HEALTH ->
                str(R.string.grants_capability_hint_health) {
                    text("步数、睡眠与体征", "Steps, sleep, and vitals", "الخطوات والنوم والمؤشرات الحيوية")
                }
            MobileCapability.FILES ->
                str(R.string.grants_capability_hint_files) {
                    text("共享文件夹与命令执行", "Shared folders and commands", "المجلدات المشتركة والأوامر")
                }
            MobileCapability.DEVICE_EXECUTION ->
                str(R.string.grants_capability_hint_device) {
                    text("查看屏幕与操作应用", "View screen and interact with apps", "عرض الشاشة والتفاعل مع التطبيقات")
                }
            MobileCapability.NOTIFICATIONS -> ""
        }

    fun calendarDetailLabel(level: CalendarDetailLevel): String =
        when (level) {
            CalendarDetailLevel.BUSY_ONLY ->
                str(R.string.grants_calendar_detail_busy_only) {
                    text("仅忙闲时间", "Busy/free only", "مشغول/متاح فقط")
                }
            CalendarDetailLevel.FULL_DETAILS ->
                str(R.string.grants_calendar_detail_full) {
                    text("完整日程详情", "Full event details", "التفاصيل الكاملة")
                }
        }

    fun locationPrecisionLabel(precision: LocationScopePrecision): String =
        when (precision) {
            LocationScopePrecision.NONE ->
                str(R.string.grants_location_none) {
                    text("不共享", "Off", "غير مشترك")
                }
            LocationScopePrecision.APPROXIMATE ->
                str(R.string.grants_location_approximate) {
                    text("城市 / 大约位置", "City / approximate", "المدينة / تقريبي")
                }
            LocationScopePrecision.PRECISE ->
                str(R.string.grants_location_precise) {
                    text("精确位置", "Precise location", "موقع دقيق")
                }
        }

    fun fileAccessTierLabel(tier: FileAccessTier): String =
        when (tier) {
            FileAccessTier.DENIED -> str(R.string.grants_file_tier_denied) { text("不允许访问", "No access", "بلا وصول") }
            FileAccessTier.SPECIFIC_FOLDERS ->
                str(R.string.grants_file_tier_specific) {
                    text("指定文件夹", "Selected folders", "مجلدات محددة")
                }
            FileAccessTier.ALL_FILES -> str(R.string.grants_file_tier_all) { text("所有文件", "All files", "جميع الملفات") }
        }

    fun contactFieldLabel(field: String): String =
        when (field.trim().lowercase()) {
            "phone" -> str(R.string.grants_contact_field_phone) { text("电话", "Phone", "الهاتف") }
            "email" -> str(R.string.grants_contact_field_email) { text("邮箱", "Email", "البريد الإلكتروني") }
            "birthday" -> str(R.string.grants_contact_field_birthday) { text("生日", "Birthday", "تاريخ الميلاد") }
            "address" -> str(R.string.grants_contact_field_address) { text("地址", "Address", "العنوان") }
            else -> field
        }

    fun healthMetricLabel(metric: String): String =
        when (metric.trim().lowercase()) {
            "steps" -> str(R.string.grants_health_metric_steps) { text("步数", "Steps", "الخطوات") }
            "walking_running_distance" ->
                str(R.string.grants_health_metric_walking_running_distance) {
                    text("步行/跑步距离", "Walking/running distance", "مسافة المشي/الجري")
                }
            "cycling_distance" ->
                str(R.string.grants_health_metric_cycling_distance) {
                    text("骑行距离", "Cycling distance", "مسافة ركوب الدراجة")
                }
            "flights_climbed" ->
                str(R.string.grants_health_metric_flights_climbed) {
                    text("已爬楼层", "Flights climbed", "الطوابق المصعودة")
                }
            "active_energy" ->
                str(R.string.grants_health_metric_active_energy) {
                    text("活动能量", "Active energy", "الطاقة النشطة")
                }
            "resting_energy" ->
                str(R.string.grants_health_metric_resting_energy) {
                    text("静息能量", "Resting energy", "الطاقة أثناء الراحة")
                }
            "exercise_minutes" ->
                str(R.string.grants_health_metric_exercise_minutes) {
                    text("锻炼时长", "Exercise minutes", "دقائق التمرين")
                }
            "stand_minutes" ->
                str(R.string.grants_health_metric_stand_minutes) {
                    text("站立分钟", "Stand minutes", "دقائق الوقوف")
                }
            "heart_rate" ->
                str(R.string.grants_health_metric_heart_rate) {
                    text("心率", "Heart rate", "معدل ضربات القلب")
                }
            "resting_heart_rate" ->
                str(R.string.grants_health_metric_resting_heart_rate) {
                    text("静息心率", "Resting heart rate", "معدل القلب أثناء الراحة")
                }
            "walking_heart_rate" ->
                str(R.string.grants_health_metric_walking_heart_rate) {
                    text("步行心率", "Walking heart rate", "معدل القلب أثناء المشي")
                }
            "heart_rate_variability" ->
                str(R.string.grants_health_metric_hrv) {
                    text("心率变异性 (HRV)", "Heart rate variability (HRV)", "تقلّب معدل القلب (HRV)")
                }
            "vo2_max" ->
                str(R.string.grants_health_metric_vo2_max) {
                    text("最大摄氧量", "VO2 max", "الحد الأقصى للأكسجين")
                }
            "respiratory_rate" ->
                str(R.string.grants_health_metric_respiratory_rate) {
                    text("呼吸频率", "Respiratory rate", "معدل التنفس")
                }
            "blood_oxygen" ->
                str(R.string.grants_health_metric_blood_oxygen) {
                    text("血氧饱和度", "Blood oxygen", "تشبع الأكسجين")
                }
            "blood_pressure" ->
                str(R.string.grants_health_metric_blood_pressure) {
                    text("血压", "Blood pressure", "ضغط الدم")
                }
            "blood_glucose" ->
                str(R.string.grants_health_metric_blood_glucose) {
                    text("血糖", "Blood glucose", "سكر الدم")
                }
            "wrist_temperature" ->
                str(R.string.grants_health_metric_wrist_temperature) {
                    text("手腕皮肤温度", "Wrist temperature", "حرارة المعصم")
                }
            "weight" -> str(R.string.grants_health_metric_weight) { text("体重", "Weight", "الوزن") }
            "body_fat" -> str(R.string.grants_health_metric_body_fat) { text("体脂率", "Body fat", "نسبة الدهون") }
            "lean_body_mass" ->
                str(R.string.grants_health_metric_lean_body_mass) {
                    text("去脂体重", "Lean body mass", "الكتلة العضلية")
                }
            "body_mass_index" ->
                str(R.string.grants_health_metric_bmi) {
                    text("身体质量指数 (BMI)", "Body mass index (BMI)", "مؤشر كتلة الجسم (BMI)")
                }
            "height" -> str(R.string.grants_health_metric_height) { text("身高", "Height", "الطول") }
            "sleep" -> str(R.string.grants_health_metric_sleep) { text("睡眠", "Sleep", "النوم") }
            "mindful_minutes" ->
                str(R.string.grants_health_metric_mindful_minutes) {
                    text("正念冥想", "Mindful minutes", "دقائق التأمل")
                }
            "workouts" -> str(R.string.grants_health_metric_workouts) { text("运动记录", "Workouts", "التمارين") }
            "dietary_energy" ->
                str(R.string.grants_health_metric_dietary_energy) {
                    text("膳食热量", "Dietary energy", "السعرات الغذائية")
                }
            "protein" -> str(R.string.grants_health_metric_protein) { text("蛋白质", "Protein", "البروتين") }
            "carbohydrates" ->
                str(R.string.grants_health_metric_carbohydrates) {
                    text("碳水化合物", "Carbohydrates", "الكربوهيدرات")
                }
            "fat" -> str(R.string.grants_health_metric_fat) { text("脂肪", "Fat", "الدهون") }
            "sugar" -> str(R.string.grants_health_metric_sugar) { text("糖分", "Sugar", "السكر") }
            "fiber" -> str(R.string.grants_health_metric_fiber) { text("膳食纤维", "Fiber", "الألياف") }
            "sodium" -> str(R.string.grants_health_metric_sodium) { text("钠", "Sodium", "الصوديوم") }
            "caffeine" -> str(R.string.grants_health_metric_caffeine) { text("咖啡因", "Caffeine", "الكافيين") }
            "water" -> str(R.string.grants_health_metric_water) { text("饮水量", "Water", "الماء") }
            else -> metric
        }

    fun calendarTargetLabel(
        info: MobileCalendarInfo,
        allCalendars: List<MobileCalendarInfo>,
    ): String {
        val unnamed = str(R.string.grants_calendar_unnamed) { text("未命名日历", "Untitled calendar", "تقويم بلا اسم") }
        val localAcct = str(R.string.grants_calendar_local_account) { text("本机日历", "Local calendar", "تقويم محلي") }
        val title = locale.isolateTitle(info.title.ifBlank { unnamed })
        val acct = locale.isolateTitle(info.accountName.ifBlank { localAcct })
        val duplicateTitle =
            allCalendars.count {
                it.title.ifBlank { unnamed }.equals(info.title.ifBlank { unnamed }, ignoreCase = true)
            } > 1
        val multipleLocal = info.accountName.isBlank() && allCalendars.count { it.accountName.isBlank() } > 1
        val primary =
            if (info.primary) {
                " · ${str(R.string.grants_calendar_primary_label) { text("主日历", "Primary", "أساسي") }}"
            } else {
                ""
            }
        val idToken = locale.isolateTitle("#${info.id}")
        val meta = if (duplicateTitle || multipleLocal) "$acct · $idToken$primary" else "$acct$primary"
        return fmt(R.string.grants_calendar_target_format, title, meta) {
            text("$title（$meta）", "$title ($meta)", "$title ($meta)")
        }
    }

    fun readOnlySuffix(base: String): String {
        val safe = locale.isolateTitle(base)
        return fmt(R.string.grants_read_only_suffix, safe) {
            text("$safe（只读）", "$safe (read-only)", "$safe (للقراءة فقط)")
        }
    }

    fun scopeSummary(
        capability: MobileCapability,
        scope: MobileDataScope,
    ): String =
        when (capability) {
            MobileCapability.CALENDAR -> {
                val target =
                    when {
                        scope.allCalendars ->
                            str(R.string.grants_scope_all_calendars) {
                                text("全部日历", "All calendars", "كل التقاويم")
                            }
                        scope.calendarIds.isEmpty() ->
                            str(R.string.grants_scope_no_calendar) {
                                text("未选日历", "No calendar", "لا تقويم محدد")
                            }
                        else -> {
                            val n = scope.calendarIds.size
                            plural(R.plurals.grants_scope_calendar_count, n) {
                                val en = if (n == 1) "1 calendar" else "$n calendars"
                                text("$n 个日历", en, "$n تقاويم")
                            }
                        }
                    }
                val window =
                    scope.calendarMaxWindowDays?.let {
                        fmt(R.string.grants_scope_calendar_window_days, it) {
                            text("≤${it}天", "≤${it}d", "≤$it يوم")
                        }
                    } ?: str(R.string.grants_scope_calendar_window_any) {
                        text("不限跨度", "Any range", "بلا حد")
                    }
                "$target · ${calendarDetailLabel(scope.calendarDetailLevel)} · $window"
            }
            MobileCapability.REMINDERS -> {
                val parts =
                    buildList {
                        add(
                            if (scope.allReminders) {
                                str(R.string.grants_scope_all_reminders) {
                                    text("本应用全部提醒", "All app reminders", "كل تذكيرات التطبيق")
                                }
                            } else {
                                val n = scope.reminderListIds.size
                                plural(R.plurals.grants_scope_reminder_list_count, n) {
                                    val en = if (n == 1) "1 list" else "$n lists"
                                    text("$n 个清单", en, "$n قوائم")
                                }
                            },
                        )
                        if (scope.allowRecurringReminders) {
                            add(str(R.string.grants_scope_recurring) { text("含重复", "Recurring", "متكررة") })
                        }
                    }
                parts.joinToString(" · ")
            }
            MobileCapability.LOCATION -> locationPrecisionLabel(scope.locationPrecision)
            MobileCapability.CONTACTS ->
                if (scope.contactFields.isEmpty()) {
                    str(R.string.grants_scope_no_fields) { text("未选字段", "No fields", "بلا حقول") }
                } else {
                    scope.contactFields.sorted().joinToString(listSeparator) { contactFieldLabel(it) }
                }
            MobileCapability.HEALTH ->
                fmt(
                    R.string.grants_scope_health_summary,
                    scope.healthReadMetrics.size,
                    scope.healthWriteMetrics.size,
                ) {
                    text(
                        "读 ${scope.healthReadMetrics.size} 项 / 写 ${scope.healthWriteMetrics.size} 项",
                        "Read ${scope.healthReadMetrics.size} / Write ${scope.healthWriteMetrics.size}",
                        "قراءة ${scope.healthReadMetrics.size} / كتابة ${scope.healthWriteMetrics.size}",
                    )
                }
            MobileCapability.FILES ->
                when (scope.fileAccessTier) {
                    FileAccessTier.DENIED -> fileAccessTierLabel(FileAccessTier.DENIED)
                    FileAccessTier.SPECIFIC_FOLDERS ->
                        fmt(R.string.grants_scope_selected_folders, scope.fileRoots.size) {
                            text(
                                "指定文件夹（${scope.fileRoots.size} 个）",
                                "Selected folders (${scope.fileRoots.size})",
                                "مجلدات محددة (${scope.fileRoots.size})",
                            )
                        }
                    FileAccessTier.ALL_FILES -> fileAccessTierLabel(FileAccessTier.ALL_FILES)
                }
            MobileCapability.DEVICE_EXECUTION -> {
                val parts =
                    buildList {
                        when {
                            scope.screenReadAll ->
                                add(str(R.string.grants_scope_all_apps) { text("全部应用", "All apps", "كل التطبيقات") })
                            scope.screenAllowedApps.isNotEmpty() -> {
                                val n = scope.screenAllowedApps.size
                                add(
                                    plural(R.plurals.grants_scope_app_count, n) {
                                        val en = if (n == 1) "1 app" else "$n apps"
                                        text("$n 个应用", en, "$n تطبيقات")
                                    },
                                )
                            }
                        }
                        if (scope.allowSelfAppControl) {
                            add(
                                str(R.string.grants_scope_incl_this_app) {
                                    text("含本应用", "Incl. this app", "بما في ذلك هذا التطبيق")
                                },
                            )
                        }
                        if (scope.allowSystemUiControl) {
                            add(
                                str(R.string.grants_scope_incl_system_ui) {
                                    text("含系统界面", "Incl. system UI", "بما في ذلك واجهة النظام")
                                },
                            )
                        }
                    }
                parts
                    .ifEmpty { listOf(str(R.string.grants_scope_empty) { text("未选范围", "No scope", "بلا نطاق") }) }
                    .joinToString(" · ")
            }
            MobileCapability.NOTIFICATIONS ->
                str(R.string.grants_scope_unavailable) { text("未开放", "Unavailable", "غير متاح") }
        }

    // Execution ledger
    fun ledgerFilterLabel(key: String): String =
        when (key) {
            "ALL" -> str(R.string.grants_ledger_filter_all) { text("全部", "All", "الكل") }
            "ACTIVE" -> str(R.string.grants_ledger_filter_active) { text("进行中", "Active", "نشط") }
            "SUCCEEDED" -> str(R.string.grants_ledger_filter_succeeded) { text("已完成", "Completed", "مكتمل") }
            else ->
                str(R.string.grants_ledger_filter_issues) {
                    text("已拦截与失败", "Blocked & failed", "محظور وفاشل")
                }
        }

    fun ledgerHeader(
        displayed: Int,
        total: Int,
    ): String =
        if (displayed < total) {
            fmt(R.string.grants_ledger_header_partial, displayed, total) {
                text(
                    "执行记录（显示 $displayed / $total）",
                    "Execution log ($displayed / $total)",
                    "سجل التنفيذ ($displayed / $total)",
                )
            }
        } else {
            fmt(R.string.grants_ledger_header_total, total) {
                text("执行记录（$total）", "Execution log ($total)", "سجل التنفيذ ($total)")
            }
        }

    val ledgerEmpty =
        str(R.string.grants_ledger_empty) {
            text("暂无匹配记录。", "No matching entries.", "لا توجد سجلات مطابقة.")
        }
    val ledgerStop = str(R.string.grants_ledger_stop) { text("停止", "Stop", "إيقاف") }
    val ledgerRevoke = str(R.string.grants_ledger_revoke) { text("撤权", "Revoke", "سحب") }

    fun ledgerStopDesc(
        capability: String,
        op: String,
    ): String =
        fmt(R.string.grants_ledger_stop_desc, capability, op) {
            text("停止 $capability $op", "Stop $capability $op", "إيقاف $capability $op")
        }

    fun ledgerRevokeDesc(
        capability: String,
        op: String,
    ): String =
        fmt(R.string.grants_ledger_revoke_desc, capability, op) {
            text("撤权 $capability $op", "Revoke $capability $op", "سحب $capability $op")
        }

    fun ledgerLoadMore(remaining: Int): String =
        fmt(R.string.grants_ledger_load_more, remaining) {
            text("显示更多（剩余 $remaining 条）", "Show more ($remaining left)", "عرض المزيد ($remaining متبقٍ)")
        }

    val done = str(R.string.grants_done) { text("完成", "Done", "تم") }

    // Grant editor sheet
    fun configureGrantTitle(capabilityLabel: String): String =
        fmt(R.string.grants_configure_title, capabilityLabel) {
            text("配置「$capabilityLabel」授权", "Configure $capabilityLabel", "إعداد صلاحية $capabilityLabel")
        }

    val unavailableCapabilityNotice =
        str(R.string.grants_unavailable_capability_notice) {
            text(
                "当前版本暂未开放此能力。如有旧规则，请点击下方「撤销」清理。",
                "This capability isn't available in this version. Tap Revoke below to remove an old rule.",
                "هذه الصلاحية غير متاحة في هذا الإصدار. انقر سحب الإذن أدناه لحذف القاعدة القديمة.",
            )
        }
    val serverReadOnlySyncNotice =
        str(R.string.grants_server_read_only_sync_notice) {
            text(
                "当前服务器仅支持只读手机同步，写入将在升级后生效。",
                "This server only supports read-only sync. Write actions require a newer server.",
                "يدعم هذا الخادم المزامنة للقراءة فقط. تتطلب الكتابة إصدارًا أحدث.",
            )
        }
    val serverNoSyncSaveLocalNotice =
        str(R.string.grants_server_no_sync_save_local_notice) {
            text(
                "当前服务端未开启手机同步服务，此处规则将先保存在本机。",
                "Phone sync isn't enabled on this server. This rule will be saved locally for now.",
                "مزامنة الهاتف غير مفعّلة على هذا الخادم. سيتم حفظ هذه القاعدة محليًا.",
            )
        }
    val durationHeading = str(R.string.grants_duration_heading) { text("有效期", "Duration", "المدة") }
    val deviceNoOnceNotice =
        str(R.string.grants_device_no_once_notice) {
            text(
                "屏幕与界面操控不支持「仅本次」，请改选任务期间、限时或持续至主动撤销。",
                "Screen control doesn't support Once. Choose During task, Time-limited, or Until revoked.",
                "التحكم بالشاشة لا يدعم مرة واحدة. اختر أثناء المهمة أو مدة محددة أو حتى الإلغاء.",
            )
        }
    val duringTaskUnavailableNotice =
        str(R.string.grants_during_task_unavailable_notice) {
            text(
                "原规则选择了「任务期间」，当前通道不支持任务绑定，请改选其他有效期（不会自动改为永久授权）。",
                "This rule used During task, which isn't supported on this channel. " +
                    "Choose another duration (it won't become permanent automatically).",
                "استخدمت القاعدة أثناء المهمة وهي غير مدعومة هنا. اختر مدة أخرى (لن تصبح دائمة تلقائيًا).",
            )
        }

    fun denyAllRequestsNotice(capabilityLabel: String): String =
        fmt(R.string.grants_deny_all_requests_notice, capabilityLabel) {
            text(
                "保存后将拒绝此伙伴的全部「$capabilityLabel」请求。",
                "Saving will deny all $capabilityLabel requests from this bot.",
                "سيؤدي الحفظ إلى رفض جميع طلبات $capabilityLabel من هذا البوت.",
            )
        }

    val customDurationLabel =
        str(R.string.grants_custom_duration_label) {
            text("自定义时长（分钟）", "Custom duration (minutes)", "مدة مخصصة (بالدقائق)")
        }
    val confirmationHeading = str(R.string.grants_confirmation_heading) { text("确认方式", "Confirmation", "التأكيد") }
    val allowedOperationsHeading =
        str(R.string.grants_allowed_operations_heading) {
            text("允许的操作", "Allowed actions", "الإجراءات المسموح بها")
        }
    val legacyOpsOnlyNotice =
        str(R.string.grants_legacy_ops_only_notice) {
            text(
                "当前规则仅包含已移除的旧操作，不会继续接收请求；可重新勾选操作或点击下方「撤销」。",
                "This rule only contains removed legacy actions and won't match requests. " +
                    "Pick actions again or tap Revoke below.",
                "تتضمن هذه القاعدة إجراءات قديمة أُزيلت ولن تستقبل طلبات. اختر إجراءات جديدة أو انقر سحب الإذن.",
            )
        }
    val confirmReminderCancelSeparately =
        str(R.string.grants_confirm_reminder_cancel_separately) {
            text("取消应用闹钟或倒计时单独确认", "Confirm alarm or timer cancellation", "تأكيد إلغاء المنبّه أو المؤقت")
        }
    val confirmDeleteSeparately =
        str(R.string.grants_confirm_delete_separately) {
            text("删除操作单独确认", "Confirm deletions separately", "تأكيد الحذف بشكل منفصل")
        }
    val autoReminderCancelNotice =
        str(R.string.grants_auto_reminder_cancel_notice) {
            text(
                "已开启自动取消应用闹钟或倒计时：范围内取消将直接执行，随时可撤权停止。",
                "Auto-cancel is on for alarms and timers. In-scope cancellations run immediately; revoke anytime.",
                "الإلغاء التلقائي للمنبّهات والمؤقتات مفعّل. يتم التنفيذ مباشرة ضمن النطاق؛ يمكنك الإلغاء في أي وقت.",
            )
        }
    val autoDeleteNotice =
        str(R.string.grants_auto_delete_notice) {
            text(
                "已开启自动删除：范围内删除将直接执行，随时可撤权停止。",
                "Auto-delete is on. In-scope deletions run immediately; revoke anytime.",
                "الحذف التلقائي مفعّل. يتم التنفيذ مباشرة ضمن النطاق؛ يمكنك الإلغاء في أي وقت.",
            )
        }
    val scopeHeading = str(R.string.grants_scope_heading) { text("作用范围", "Scope", "النطاق") }
    val allowAllVisibleCalendars =
        str(R.string.grants_allow_all_visible_calendars) {
            text("允许访问全部可见日历", "Allow all visible calendars", "السماح بكل التقاويم الظاهرة")
        }
    val grantCalendarReadFirstHint =
        str(R.string.grants_grant_calendar_read_first_hint) {
            text(
                "请先在下方授予日历读取权限，或开启「全部可见日历」。",
                "Grant calendar read permission below, or turn on all visible calendars.",
                "امنح إذن قراءة التقويم أدناه أو فعّل كل التقاويم الظاهرة.",
            )
        }
    val selectedCalendarsReadOnlyNotice =
        str(R.string.grants_selected_calendars_read_only_notice) {
            text(
                "当前所选日历均为只读，无法创建日程。",
                "All selected calendars are read-only and cannot create events.",
                "جميع التقاويم المحددة للقراءة فقط ولا يمكن إنشاء أحداث فيها.",
            )
        }

    fun switchToWritableCalendar(label: String): String =
        fmt(R.string.grants_switch_to_writable_calendar, label) {
            text("改选可写日历「$label」", "Switch to writable calendar ($label)", "التبديل إلى تقويم قابل للكتابة ($label)")
        }

    val noWritableCalendarNotice =
        str(R.string.grants_no_writable_calendar_notice) {
            text(
                "当前设备没有可写日历；可仅保留「读取」权限，或在系统日历中添加可写账号后返回。",
                "No writable calendar found on this device. Keep Read only, or add a writable calendar account and return.",
                "لا يوجد تقويم قابل للكتابة على هذا الجهاز. أبقِ القراءة فقط أو أضف حساب تقويم قابل للكتابة.",
            )
        }
    val allowRecurringReminders =
        str(R.string.grants_allow_recurring_reminders) {
            text("允许重复提醒", "Allow recurring reminders", "السماح بالتذكيرات المتكررة")
        }

    fun healthReadHeader(
        selected: Int,
        total: Int,
    ): String =
        fmt(R.string.grants_health_read_header, selected, total) {
            text("读取指标（$selected/$total）", "Read metrics ($selected/$total)", "مقاييس القراءة ($selected/$total)")
        }

    fun healthWriteHeader(
        selected: Int,
        total: Int,
    ): String =
        fmt(R.string.grants_health_write_header, selected, total) {
            text("写入指标（$selected/$total）", "Write metrics ($selected/$total)", "مقاييس الكتابة ($selected/$total)")
        }

    val clearAll = str(R.string.grants_clear_all) { text("清空", "Clear", "مسح") }
    val selectAll = str(R.string.grants_select_all) { text("全选", "Select all", "تحديد الكل") }
    val addOrChangeFolder =
        str(R.string.grants_add_or_change_folder) {
            text("添加 / 更换共享文件夹", "Add / change shared folder", "إضافة / تغيير مجلد مشترك")
        }
    val pickFolderTitle =
        str(R.string.grants_pick_folder_title) {
            text("指定共享文件夹", "Choose shared folder", "اختر مجلدًا مشتركًا")
        }
    val pickFolderStatus =
        str(R.string.grants_pick_folder_status) {
            text("选择目录", "Choose folder", "اختيار مجلد")
        }
    val pickFolderDetail =
        str(R.string.grants_pick_folder_detail) {
            text(
                "选择要共享给此 Bot 的外部文件夹。",
                "Choose an external folder to share with this bot.",
                "اختر مجلدًا خارجيًا لمشاركته مع هذا البوت.",
            )
        }
    val systemPermissionsHeading =
        str(R.string.grants_system_permissions_heading) {
            text("系统权限", "System permissions", "أذونات النظام")
        }
    val backgroundHeading =
        str(R.string.grants_background_heading) {
            text("后台与锁屏", "Background and lock screen", "الخلفية وشاشة القفل")
        }
    val allowBackground =
        str(R.string.grants_allow_background) {
            text("允许在后台继续执行", "Allow in the background", "السماح بالعمل في الخلفية")
        }
    val allowScreenLocked =
        str(R.string.grants_allow_screen_locked) {
            text("允许锁屏时继续执行", "Allow while locked", "السماح عند قفل الشاشة")
        }
    val requireBackgroundFirst =
        str(R.string.grants_require_background_first) {
            text("需先开启「允许在后台继续执行」", "Turn on background access first.", "فعّل العمل في الخلفية أولًا.")
        }
    val revoke = str(R.string.grants_revoke) { text("撤销", "Revoke", "سحب الإذن") }
    val cancel = str(R.string.grants_cancel) { text("取消", "Cancel", "إلغاء") }
    val saveGrant = str(R.string.grants_save_grant) { text("保存授权", "Save permission", "حفظ الإذن") }

    // Runtime permission status & Calendar OS permission items
    fun runtimeStatus(state: RuntimePermissionState): String =
        when (state) {
            RuntimePermissionState.GRANTED ->
                str(R.string.grants_runtime_granted) { text("已授予", "Granted", "ممنوح") }
            RuntimePermissionState.NOT_REQUESTED ->
                str(R.string.grants_runtime_not_requested) { text("未授予", "Not granted", "غير ممنوح") }
            RuntimePermissionState.DENIED_RETRYABLE ->
                str(R.string.grants_runtime_denied_retryable) { text("上次未允许", "Denied last time", "رُفض سابقًا") }
            RuntimePermissionState.PERMANENTLY_DENIED ->
                str(R.string.grants_runtime_permanently_denied) { text("已永久拒绝", "Permanently denied", "مرفوض نهائيًا") }
            RuntimePermissionState.UNAVAILABLE ->
                str(R.string.grants_runtime_unavailable) { text("系统不可用", "Unavailable", "غير متاح") }
        }

    val calendarReadTitle =
        str(R.string.grants_calendar_read_title) {
            text("日历读取权限", "Calendar read permission", "إذن قراءة التقويم")
        }
    val calendarWriteTitle =
        str(R.string.grants_calendar_write_title) {
            text("日历写入权限", "Calendar write permission", "إذن كتابة التقويم")
        }

    fun calendarReadDetail(state: RuntimePermissionState): String =
        when (state) {
            RuntimePermissionState.GRANTED ->
                str(R.string.grants_calendar_read_detail_granted) {
                    text(
                        "已获系统许可，可列出设备日历并按授权范围读取。",
                        "Granted. Can list calendars and read within your selected scope.",
                        "ممنوح. يمكن عرض التقاويم والقراءة ضمن النطاق المحدد.",
                    )
                }
            RuntimePermissionState.PERMANENTLY_DENIED ->
                str(R.string.grants_calendar_read_detail_perm_denied) {
                    text(
                        "系统不再弹出日历授权提示，请前往应用系统设置中手动开启日历权限，返回后将自动刷新。",
                        "System won't prompt again. Enable Calendar in app settings, then return to refresh.",
                        "لن يعيد النظام طلب الإذن. فعّل التقويم من إعدادات التطبيق ثم ارجع للتحديث.",
                    )
                }
            RuntimePermissionState.DENIED_RETRYABLE ->
                str(R.string.grants_calendar_read_detail_retryable) {
                    text(
                        "上次未允许日历读取，可重新按需申请。",
                        "Denied last time. You can request calendar read permission again.",
                        "رُفض سابقًا. يمكنك طلب إذن قراءة التقويم مرة أخرى.",
                    )
                }
            else ->
                str(R.string.grants_calendar_read_detail_default) {
                    text(
                        "读取日历列表与日程需要 Android 日历读取权限。",
                        "Listing calendars and reading events requires Android calendar read permission.",
                        "يتطلب عرض التقاويم وقراءة الأحداث إذن قراءة التقويم في Android.",
                    )
                }
        }

    fun calendarReadAction(state: RuntimePermissionState): String? =
        when (state) {
            RuntimePermissionState.GRANTED -> null
            RuntimePermissionState.PERMANENTLY_DENIED ->
                str(R.string.grants_calendar_read_action_settings) {
                    text("前往系统设置恢复", "Open system settings", "فتح إعدادات النظام")
                }
            RuntimePermissionState.DENIED_RETRYABLE ->
                str(R.string.grants_calendar_read_action_retryable) {
                    text("重新申请日历读取", "Request read again", "إعادة طلب القراءة")
                }
            else ->
                str(R.string.grants_calendar_read_action_default) {
                    text("申请日历读取权限", "Request calendar read", "طلب قراءة التقويم")
                }
        }

    val calendarReadFallback =
        str(R.string.grants_calendar_read_fallback) {
            text(
                "替代方式：也可在对话中手动说明日程安排，或通过日程卡片打开系统日历查看。",
                "Alternative: describe your schedule in chat or open the system calendar from an event card.",
                "بديل: يمكنك وصف جدولك في المحادثة أو فتح تقويم النظام من بطاقة الحدث.",
            )
        }

    fun calendarWriteDetail(state: RuntimePermissionState): String =
        when (state) {
            RuntimePermissionState.GRANTED ->
                str(R.string.grants_calendar_write_detail_granted) {
                    text(
                        "已获系统许可，可修改所选可写日历中的日程。",
                        "Granted. Can update events in selected writable calendars.",
                        "ممنوح. يمكن تعديل الأحداث في التقاويم القابلة للكتابة.",
                    )
                }
            RuntimePermissionState.PERMANENTLY_DENIED ->
                str(R.string.grants_calendar_write_detail_perm_denied) {
                    text(
                        "日历写入权限已被永久拒绝，请在应用系统设置中手动开启日历权限后返回。",
                        "Calendar write permission is permanently denied. Enable it in app settings and return.",
                        "إذن كتابة التقويم مرفوض نهائيًا. فعّله من إعدادات التطبيق ثم ارجع.",
                    )
                }
            RuntimePermissionState.DENIED_RETRYABLE ->
                str(R.string.grants_calendar_write_detail_retryable) {
                    text(
                        "上次未允许日历写入，可重新按需申请。",
                        "Denied last time. You can request calendar write permission again.",
                        "رُفض سابقًا. يمكنك طلب إذن كتابة التقويم مرة أخرى.",
                    )
                }
            else ->
                str(R.string.grants_calendar_write_detail_default) {
                    text(
                        "新建、修改或删除日程需要 Android 日历读写权限。",
                        "Creating, editing, or deleting events requires Android calendar read/write permission.",
                        "يتطلب إنشاء الأحداث أو تعديلها أو حذفها إذن قراءة وكتابة التقويم.",
                    )
                }
        }

    fun calendarWriteAction(state: RuntimePermissionState): String? =
        when (state) {
            RuntimePermissionState.GRANTED -> null
            RuntimePermissionState.PERMANENTLY_DENIED ->
                str(R.string.grants_calendar_write_action_settings) {
                    text("前往系统设置恢复", "Open system settings", "فتح إعدادات النظام")
                }
            RuntimePermissionState.DENIED_RETRYABLE ->
                str(R.string.grants_calendar_write_action_retryable) {
                    text("重新申请日历写入", "Request write again", "إعادة طلب الكتابة")
                }
            else ->
                str(R.string.grants_calendar_write_action_default) {
                    text("申请日历读写权限", "Request read/write", "طلب القراءة والكتابة")
                }
        }

    val calendarWriteFallback =
        str(R.string.grants_calendar_write_fallback) {
            text(
                "替代方式：可仅保留日历读取授权，或通过聊天日程卡片拉起系统日历编辑器手动保存。",
                "Alternative: keep Read only, or open the system calendar editor from a chat event card.",
                "بديل: أبقِ القراءة فقط أو افتح محرر تقويم النظام من بطاقة الحدث.",
            )
        }
}

private val mobileGrantLabelsByLocale = HermesLocale.entries.associateWith { MobileGrantPolicyLabels(it) }

internal val HermesLocale.mobileGrantLabels: MobileGrantPolicyLabels
    get() = mobileGrantLabelsByLocale.getValue(this)

internal fun HermesLocale.mobileGrantLabels(context: Context): MobileGrantPolicyLabels = MobileGrantPolicyLabels(this, context)
