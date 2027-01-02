package app.hermes.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Resolve at display time, including when an import finishes after login or a language change. */
internal sealed interface ShareMessage {
    fun localized(locale: HermesLocale): String

    fun localized(
        context: Context,
        locale: HermesLocale,
    ): String = localized(locale)
}

internal enum class ShareText(
    private val zh: String,
    private val en: String,
    private val ar: String,
    val stringRes: Int,
    private val formatInt: Int? = null,
) : ShareMessage {
    TITLE(
        "分享内容",
        "Shared content",
        "المحتوى المشارَك",
        R.string.sys_misc_share_title,
    ),
    UNSUPPORTED(
        "可分享文字、网页、图片或 PDF",
        "Share text, a link, images or a PDF.",
        "يمكنك مشاركة نص أو رابط أو صور أو ملف PDF.",
        R.string.sys_misc_share_unsupported,
    ),
    NO_TEXT(
        "分享内容里没有文字或网页地址",
        "No text or link was shared.",
        "لا يوجد نص أو رابط في المحتوى المشارَك.",
        R.string.sys_misc_share_no_text,
    ),
    ONE_PDF(
        "请每次分享一份 PDF",
        "Share one PDF at a time.",
        "شارك ملف PDF واحدًا في كل مرة.",
        R.string.sys_misc_share_one_pdf,
    ),
    NO_FILE(
        "分享内容里没有附件",
        "No attachment was shared.",
        "لا توجد مرفقات في المحتوى المشارَك.",
        R.string.sys_misc_share_no_file,
    ),
    TOO_MANY(
        "一次最多分享 $MAX_COMPOSER_IMAGES 张图片，请分批分享",
        "Share up to $MAX_COMPOSER_IMAGES images at a time.",
        "شارك حتى $MAX_COMPOSER_IMAGES صور في كل مرة.",
        R.string.sys_misc_share_too_many,
        MAX_COMPOSER_IMAGES,
    ),
    FILE_COUNT(
        "分享的附件数量不符，请重新分享",
        "The attachment count changed. Share again.",
        "تغيّر عدد المرفقات. أعد المشاركة.",
        R.string.sys_misc_share_file_count,
    ),
    INVALID_SOURCE(
        "分享的附件来源无效",
        "The attachment source is invalid.",
        "مصدر المرفق غير صالح.",
        R.string.sys_misc_share_invalid_source,
    ),
    INVALID(
        "分享内容无效，请重新分享",
        "Couldn’t open this content. Share it again.",
        "تعذّر فتح المحتوى. أعد مشاركته.",
        R.string.sys_misc_share_invalid,
    ),
    READ(
        "待处理的分享记录无法读取",
        "Couldn’t read pending shares.",
        "تعذّرت قراءة المشاركات المعلّقة.",
        R.string.sys_misc_share_read,
    ),
    SAVE(
        "分享内容未能确认保存，请重试",
        "Couldn’t confirm that the share was saved. Try again.",
        "تعذّر تأكيد حفظ المشاركة. حاول مجددًا.",
        R.string.sys_misc_share_save,
    ),
    IMPORT_SAVE(
        "未能确认保存分享。请检查手机存储，再从原应用分享。",
        "Couldn’t confirm the save. Check device storage and share again from the original app.",
        "تعذّر تأكيد الحفظ. تحقّق من مساحة التخزين وأعد المشاركة من التطبيق الأصلي.",
        R.string.sys_misc_share_import_save,
    ),
    BIND(
        "分享仍待领取，未能确认归属。请检查手机存储，重开后先核对登录账号。",
        "The share is pending. Check device storage, reopen the app and verify your account.",
        "لا تزال المشاركة معلّقة. تحقّق من مساحة التخزين وأعد فتح التطبيق وتأكّد من حسابك.",
        R.string.sys_misc_share_bind,
    ),
    CLEANUP(
        "内容已领取，未能确认清理待处理记录。请检查手机存储。",
        "Share received. Couldn’t confirm removal from pending shares. Check device storage.",
        "تم استلام المشاركة. تعذّر تأكيد إزالتها من المشاركات المعلّقة. تحقّق من مساحة التخزين.",
        R.string.sys_misc_share_cleanup,
    ),
    SIGN_IN(
        "请先登录并选择可以编辑的会话",
        "Sign in and choose a chat you can edit.",
        "سجّل الدخول واختر محادثة يمكنك تعديلها.",
        R.string.sys_misc_share_sign_in,
    ),
    CHANGED(
        "内容已变化，请重新选择。",
        "The content changed. Choose it again.",
        "تغيّر المحتوى. اختره مجددًا.",
        R.string.sys_misc_share_changed,
    ),
    PHOTOS(
        "目标草稿最多可附 $MAX_COMPOSER_IMAGES 张图片，请选择其他会话或减少草稿中的图片",
        "This draft can hold up to $MAX_COMPOSER_IMAGES images. Remove some or choose another chat.",
        "تتّسع المسودة لـ $MAX_COMPOSER_IMAGES صور. أزل بعضها أو اختر محادثة أخرى.",
        R.string.sys_misc_share_photos,
        MAX_COMPOSER_IMAGES,
    ),
    GROUP(
        "每条群消息最多 $GROUP_ATTACHMENT_LIMIT 个附件，合计 25 MB",
        "Group messages allow up to $GROUP_ATTACHMENT_LIMIT attachments and 25 MB in total.",
        "الحد الأقصى لكل رسالة جماعية هو $GROUP_ATTACHMENT_LIMIT مرفقات بمجموع 25 ميغابايت.",
        R.string.sys_misc_share_group,
        GROUP_ATTACHMENT_LIMIT,
    ),
    INVALID_FILE(
        "附件无效，请重新选择",
        "Check the attachments and choose again.",
        "تحقّق من المرفقات وأعد الاختيار.",
        R.string.sys_misc_share_invalid_file,
    ),
    DESTINATION(
        "无法保存到该会话，请重新选择",
        "Couldn’t save to this chat. Choose again.",
        "تعذّر الحفظ في هذه المحادثة. أعد الاختيار.",
        R.string.sys_misc_share_destination,
    ),
    FILE_SIZE(
        "文件太大，请选择较小的文件",
        "Choose a smaller file.",
        "اختر ملفًا أصغر.",
        R.string.sys_misc_share_file_size,
    ),
    IMAGE_READ(
        "图片无法完整读取，请重选原图或另存为 PNG 后重试",
        "Couldn’t read the whole image. Choose the original or save it as a PNG and try again.",
        "تعذّرت قراءة الصورة كاملة. اختر الصورة الأصلية أو احفظها بصيغة PNG وحاول مجددًا.",
        R.string.sys_misc_share_image_read,
    ),
    ANIMATION(
        "这张动图无法原样发送，请选择较小的动图",
        "Choose a smaller animated image to preserve the animation.",
        "اختر صورة متحركة أصغر للحفاظ على الحركة.",
        R.string.sys_misc_share_animation,
    ),
    FILE_PERMISSION(
        "没有读取附件的授权，请从原应用重新分享",
        "No permission to read the attachment. Share again from the original app.",
        "لا يوجد إذن لقراءة المرفق. أعد المشاركة من التطبيق الأصلي.",
        R.string.sys_misc_share_file_permission,
    ),
    SPACE(
        "手机存储空间不足，请释放空间再试",
        "Free up space on this device and try again.",
        "حرّر مساحة على الجهاز وحاول مجددًا.",
        R.string.sys_misc_share_space,
    ),
    FILE_READ(
        "分享附件读取失败，请从原应用重新分享",
        "Couldn’t read the attachment. Share again from the original app.",
        "تعذّرت قراءة المرفق. أعد المشاركة من التطبيق الأصلي.",
        R.string.sys_misc_share_file_read,
    ),
    MISSING(
        "部分附件未加入。请从原应用重新分享。",
        "Some attachments weren’t added. Share them again from the original app.",
        "لم تُضف بعض المرفقات. أعد مشاركتها من التطبيق الأصلي.",
        R.string.sys_misc_share_missing,
    ),
    VERSIONS(
        "将保留新旧附件。可在草稿中逐份预览或移除。",
        "Both versions will be kept. Preview or remove them in the draft.",
        "سيُحتفظ بالنسختين. يمكنك معاينتهما أو إزالتهما في المسودة.",
        R.string.sys_misc_share_versions,
    ),
    DUPLICATE(
        "草稿中已有的相同附件不会重复加入。",
        "Identical attachments already in the draft won’t be added again.",
        "لن تُضاف المرفقات المطابقة الموجودة في المسودة مرة أخرى.",
        R.string.sys_misc_share_duplicate,
    ),
    LOCAL(
        "本机",
        "This device",
        "هذا الجهاز",
        R.string.sys_misc_share_local,
    ),
    ACCOUNT(
        "账号",
        "Account",
        "الحساب",
        R.string.sys_misc_share_account,
    ),
    BOT(
        "Bot",
        "Bot",
        "الروبوت",
        R.string.sys_misc_share_bot,
    ),
    UNVERIFIED(
        "账号未确认",
        "Account not verified",
        "لم يتم التحقق من الحساب",
        R.string.sys_misc_share_unverified,
    ),
    WRITE(
        "先写问题",
        "Write a question",
        "اكتب سؤالًا",
        R.string.sys_misc_share_write,
    ),
    QUESTION(
        "想问什么？",
        "What would you like to ask?",
        "ما سؤالك؟",
        R.string.sys_misc_share_question,
    ),
    CHOOSE_LATER(
        "连接后再选择会话。不会自动发送。",
        "Choose a chat after connecting. Nothing is sent automatically.",
        "اختر محادثة بعد الاتصال. لن يُرسل شيء تلقائيًا.",
        R.string.sys_misc_share_choose_later,
    ),
    SAVE_HERE(
        "保存到本机",
        "Save on this device",
        "حفظ على هذا الجهاز",
        R.string.sys_misc_share_save_here,
    ),
    SAVED(
        "问题已保存在本机",
        "Question saved on this device",
        "حُفظ السؤال على هذا الجهاز",
        R.string.sys_misc_share_saved,
    ),
    UPDATE(
        "未能更新。请重试。",
        "Couldn’t update the question. Try again.",
        "تعذّر تحديث السؤال. حاول مجددًا.",
        R.string.sys_misc_share_update,
    ),
    CHANGE(
        "更换",
        "Change",
        "تغيير",
        R.string.sys_misc_share_change,
    ),
    CHOOSE(
        "选择会话",
        "Choose a chat",
        "اختيار محادثة",
        R.string.sys_misc_share_choose,
    ),
    ADD(
        "加入草稿",
        "Add to draft",
        "إضافة إلى المسودة",
        R.string.sys_misc_share_add,
    ),
    CURRENT(
        "当前",
        "Current",
        "الحالية",
        R.string.sys_misc_share_current,
    ),
    PRIVATE(
        "新建私聊",
        "New private chat",
        "محادثة خاصة جديدة",
        R.string.sys_misc_share_private,
    ),
    PAGE(
        "将页面摘录加入私聊",
        "Add page excerpt to a private chat",
        "إضافة مقتطف الصفحة إلى محادثة خاصة",
        R.string.sys_misc_share_page,
    ),
    ASK_WHERE(
        "把问题加入哪个会话？",
        "Which chat is this question for?",
        "إلى أي محادثة تريد إضافة السؤال؟",
        R.string.sys_misc_share_ask_where,
    ),
    TEXT(
        "将文字加入草稿",
        "Add text to a draft",
        "إضافة نص إلى مسودة",
        R.string.sys_misc_share_text,
    ),
    IMAGES(
        "将图片加入草稿",
        "Add images to a draft",
        "إضافة صور إلى مسودة",
        R.string.sys_misc_share_images,
    ),
    PDF(
        "将 PDF 加入草稿",
        "Add PDF to a draft",
        "إضافة ملف PDF إلى مسودة",
        R.string.sys_misc_share_pdf,
    ),
    ATTACHMENT(
        "将附件加入草稿",
        "Add attachment to a draft",
        "إضافة مرفق إلى مسودة",
        R.string.sys_misc_share_attachment,
    ),
    STALE(
        "原目标已变化。请重新选择。",
        "The destination changed. Choose again.",
        "تغيّرت الوجهة. أعد الاختيار.",
        R.string.sys_misc_share_stale,
    ),
    SEARCH(
        "搜索会话或 Bot",
        "Search chats or bots",
        "البحث عن محادثة أو روبوت",
        R.string.sys_misc_share_search,
    ),
    UNAVAILABLE(
        "暂时没有可用的会话，请确认连接和 Bot 权限。",
        "No chats available. Check your connection and bot permissions.",
        "لا توجد محادثات متاحة. تحقّق من الاتصال وأذونات الروبوت.",
        R.string.sys_misc_share_unavailable,
    ),
    NO_MATCH(
        "没有匹配的会话",
        "No matching chats",
        "لا توجد محادثات مطابقة",
        R.string.sys_misc_share_no_match,
    ),
    LATER(
        "稍后",
        "Later",
        "لاحقًا",
        R.string.sys_misc_share_later,
    ),
    READING(
        "正在读取原件",
        "Reading original",
        "جارٍ قراءة الأصل",
        R.string.sys_misc_share_reading,
    ),
    COPY(
        "处理副本",
        "Processed copy",
        "نسخة معدّلة",
        R.string.sys_misc_share_copy,
    ),
    ORIGINAL_KEPT(
        PROCESSED_PHOTO_NOTICE,
        "Processed copies will be sent. Originals stay unchanged.",
        "سيتم إرسال نسخ معدّلة دون تغيير الصور الأصلية.",
        R.string.sys_misc_share_original_kept,
    ),
    ORIGINAL_REMOVED(
        PROCESSED_PHOTO_NO_ORIGINAL_NOTICE,
        "Compressed copies will be sent. Originals were not kept.",
        "سيتم إرسال نسخ مضغوطة. لم تُحفظ الصور الأصلية.",
        R.string.sys_misc_share_original_removed,
    ),
    SOME_REMOVED(
        PROCESSED_PHOTO_MIXED_ORIGINAL_NOTICE,
        "Processed copies will be sent. Some originals were not kept.",
        "سيتم إرسال نسخ معدّلة. لم تُحفظ بعض الصور الأصلية.",
        R.string.sys_misc_share_some_removed,
    ),
    UNKNOWN_ORIGINAL(
        PROCESSED_PHOTO_UNKNOWN_ORIGINAL_NOTICE,
        "Processed copies will be sent.",
        "سيتم إرسال نسخ معدّلة.",
        R.string.sys_misc_share_unknown_original,
    ),
    ;

    override fun localized(locale: HermesLocale): String =
        when (locale) {
            HermesLocale.ZH_CN, HermesLocale.SYSTEM -> zh
            HermesLocale.AR -> ar
            else -> en
        }

    override fun localized(
        context: Context,
        locale: HermesLocale,
    ): String {
        val resources = context.forHermesLocale(locale).resources
        return if (formatInt != null) {
            resources.getString(stringRes, formatInt)
        } else {
            resources.getString(stringRes)
        }
    }
}

internal data class SkippedAttachments(
    val count: Int,
    val causes: Set<ShareText>,
) : ShareMessage {
    override fun localized(locale: HermesLocale): String {
        val prefix =
            when (locale) {
                HermesLocale.ZH_CN, HermesLocale.SYSTEM -> "$count 个附件未加入。"
                HermesLocale.AR -> "عدد المرفقات التي لم تُضف $count. "
                else -> if (count == 1) "One attachment wasn’t added. " else "$count attachments weren’t added. "
            }
        return prefix + causes.joinToString(if (locale == HermesLocale.ZH_CN) "。" else " ") { it.localized(locale) }
    }

    override fun localized(
        context: Context,
        locale: HermesLocale,
    ): String {
        val resources = context.forHermesLocale(locale).resources
        val prefix = resources.getQuantityString(R.plurals.sys_misc_share_skipped_prefix, count, count)
        if (causes.isEmpty()) return prefix
        return when (locale) {
            HermesLocale.ZH_CN -> prefix + causes.joinToString("。") { it.localized(context, locale) }
            HermesLocale.JA -> prefix + causes.joinToString("") { it.localized(context, locale) }
            else -> "$prefix ${causes.joinToString(" ") { it.localized(context, locale) }}"
        }
    }

    fun encode(): JSONObject = JSONObject().put("count", count).put("causes", JSONArray(causes.map { it.name }))

    companion object {
        private val allowed =
            setOf(
                ShareText.FILE_SIZE,
                ShareText.IMAGE_READ,
                ShareText.ANIMATION,
                ShareText.FILE_PERMISSION,
                ShareText.SPACE,
                ShareText.FILE_READ,
            )

        fun decode(value: JSONObject?): SkippedAttachments? {
            val count = value?.optInt("count")?.takeIf { it in 1..MAX_COMPOSER_IMAGES } ?: return null
            val codes = value.optJSONArray("causes")
            val causes = linkedSetOf<ShareText>()
            if (codes != null) {
                for (index in 0 until minOf(count, codes.length())) {
                    val code = codes.optString(index)
                    allowed.firstOrNull { it.name == code }?.let(causes::add)
                }
            }
            return SkippedAttachments(count, causes.ifEmpty { setOf(ShareText.FILE_READ) })
        }
    }
}
