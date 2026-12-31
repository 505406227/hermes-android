package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

/** Resolve at display time, including when an import finishes after login or a language change. */
internal sealed interface ShareMessage {
    fun localized(locale: HermesLocale): String
}

internal enum class ShareText(
    private val zh: String,
    private val en: String,
    private val ar: String,
) : ShareMessage {
    TITLE("分享内容", "Shared content", "المحتوى المشارَك"),
    UNSUPPORTED("可分享文字、网页、图片或 PDF", "Share text, a link, images or a PDF.", "يمكنك مشاركة نص أو رابط أو صور أو ملف PDF."),
    NO_TEXT("分享内容里没有文字或网页地址", "No text or link was shared.", "لا يوجد نص أو رابط في المحتوى المشارَك."),
    ONE_PDF("请每次分享一份 PDF", "Share one PDF at a time.", "شارك ملف PDF واحدًا في كل مرة."),
    NO_FILE("分享内容里没有附件", "No attachment was shared.", "لا توجد مرفقات في المحتوى المشارَك."),
    TOO_MANY(
        "一次最多分享 $MAX_COMPOSER_IMAGES 张图片，请分批分享",
        "Share up to $MAX_COMPOSER_IMAGES images at a time.",
        "شارك حتى $MAX_COMPOSER_IMAGES صور في كل مرة.",
    ),
    FILE_COUNT("分享的附件数量不符，请重新分享", "The attachment count changed. Share again.", "تغيّر عدد المرفقات. أعد المشاركة."),
    INVALID_SOURCE("分享的附件来源无效", "The attachment source is invalid.", "مصدر المرفق غير صالح."),
    INVALID("分享内容无效，请重新分享", "Couldn’t open this content. Share it again.", "تعذّر فتح المحتوى. أعد مشاركته."),
    READ("待处理的分享记录无法读取", "Couldn’t read pending shares.", "تعذّرت قراءة المشاركات المعلّقة."),
    SAVE("分享内容未能确认保存，请重试", "Couldn’t confirm that the share was saved. Try again.", "تعذّر تأكيد حفظ المشاركة. حاول مجددًا."),
    IMPORT_SAVE(
        "未能确认保存分享。请检查手机存储，再从原应用分享。",
        "Couldn’t confirm the save. Check device storage and share again from the original app.",
        "تعذّر تأكيد الحفظ. تحقّق من مساحة التخزين وأعد المشاركة من التطبيق الأصلي.",
    ),
    BIND(
        "分享仍待领取，未能确认归属。请检查手机存储，重开后先核对登录账号。",
        "The share is pending. Check device storage, reopen the app and verify your account.",
        "لا تزال المشاركة معلّقة. تحقّق من مساحة التخزين وأعد فتح التطبيق وتأكّد من حسابك.",
    ),
    CLEANUP(
        "内容已领取，未能确认清理待处理记录。请检查手机存储。",
        "Share received. Couldn’t confirm removal from pending shares. Check device storage.",
        "تم استلام المشاركة. تعذّر تأكيد إزالتها من المشاركات المعلّقة. تحقّق من مساحة التخزين.",
    ),
    SIGN_IN("请先登录并选择可以编辑的会话", "Sign in and choose a chat you can edit.", "سجّل الدخول واختر محادثة يمكنك تعديلها."),
    CHANGED("内容已变化，请重新选择。", "The content changed. Choose it again.", "تغيّر المحتوى. اختره مجددًا."),
    PHOTOS(
        "目标草稿最多可附 $MAX_COMPOSER_IMAGES 张图片，请选择其他会话或减少草稿中的图片",
        "This draft can hold up to $MAX_COMPOSER_IMAGES images. Remove some or choose another chat.",
        "تتّسع المسودة لـ $MAX_COMPOSER_IMAGES صور. أزل بعضها أو اختر محادثة أخرى.",
    ),
    GROUP(
        "每条群消息最多 $GROUP_ATTACHMENT_LIMIT 个附件，合计 25 MB",
        "Group messages allow up to $GROUP_ATTACHMENT_LIMIT attachments and 25 MB in total.",
        "الحد الأقصى لكل رسالة جماعية هو $GROUP_ATTACHMENT_LIMIT مرفقات بمجموع 25 ميغابايت.",
    ),
    INVALID_FILE("附件无效，请重新选择", "Check the attachments and choose again.", "تحقّق من المرفقات وأعد الاختيار."),
    DESTINATION("无法保存到该会话，请重新选择", "Couldn’t save to this chat. Choose again.", "تعذّر الحفظ في هذه المحادثة. أعد الاختيار."),
    FILE_SIZE("文件太大，请选择较小的文件", "Choose a smaller file.", "اختر ملفًا أصغر."),
    IMAGE_READ(
        "图片无法完整读取，请重选原图或另存为 PNG 后重试",
        "Couldn’t read the whole image. Choose the original or save it as a PNG and try again.",
        "تعذّرت قراءة الصورة كاملة. اختر الصورة الأصلية أو احفظها بصيغة PNG وحاول مجددًا.",
    ),
    ANIMATION(
        "这张动图无法原样发送，请选择较小的动图",
        "Choose a smaller animated image to preserve the animation.",
        "اختر صورة متحركة أصغر للحفاظ على الحركة.",
    ),
    FILE_PERMISSION(
        "没有读取附件的授权，请从原应用重新分享",
        "No permission to read the attachment. Share again from the original app.",
        "لا يوجد إذن لقراءة المرفق. أعد المشاركة من التطبيق الأصلي.",
    ),
    SPACE("手机存储空间不足，请释放空间再试", "Free up space on this device and try again.", "حرّر مساحة على الجهاز وحاول مجددًا."),
    FILE_READ(
        "分享附件读取失败，请从原应用重新分享",
        "Couldn’t read the attachment. Share again from the original app.",
        "تعذّرت قراءة المرفق. أعد المشاركة من التطبيق الأصلي.",
    ),
    MISSING(
        "部分附件未加入。请从原应用重新分享。",
        "Some attachments weren’t added. Share them again from the original app.",
        "لم تُضف بعض المرفقات. أعد مشاركتها من التطبيق الأصلي.",
    ),
    VERSIONS(
        "将保留新旧附件。可在草稿中逐份预览或移除。",
        "Both versions will be kept. Preview or remove them in the draft.",
        "سيُحتفظ بالنسختين. يمكنك معاينتهما أو إزالتهما في المسودة.",
    ),
    DUPLICATE(
        "草稿中已有的相同附件不会重复加入。",
        "Identical attachments already in the draft won’t be added again.",
        "لن تُضاف المرفقات المطابقة الموجودة في المسودة مرة أخرى.",
    ),
    LOCAL("本机", "This device", "هذا الجهاز"),
    ACCOUNT("账号", "Account", "الحساب"),
    BOT("Bot", "Bot", "الروبوت"),
    UNVERIFIED("账号未确认", "Account not verified", "لم يتم التحقق من الحساب"),
    WRITE("先写问题", "Write a question", "اكتب سؤالًا"),
    QUESTION("想问什么？", "What would you like to ask?", "ما سؤالك؟"),
    CHOOSE_LATER(
        "连接后再选择会话。不会自动发送。",
        "Choose a chat after connecting. Nothing is sent automatically.",
        "اختر محادثة بعد الاتصال. لن يُرسل شيء تلقائيًا.",
    ),
    SAVE_HERE("保存到本机", "Save on this device", "حفظ على هذا الجهاز"),
    SAVED("问题已保存在本机", "Question saved on this device", "حُفظ السؤال على هذا الجهاز"),
    UPDATE("未能更新。请重试。", "Couldn’t update the question. Try again.", "تعذّر تحديث السؤال. حاول مجددًا."),
    CHANGE("更换", "Change", "تغيير"),
    CHOOSE("选择会话", "Choose a chat", "اختيار محادثة"),
    ADD("加入草稿", "Add to draft", "إضافة إلى المسودة"),
    CURRENT("当前", "Current", "الحالية"),
    PRIVATE("新建私聊", "New private chat", "محادثة خاصة جديدة"),
    PAGE("将页面摘录加入私聊", "Add page excerpt to a private chat", "إضافة مقتطف الصفحة إلى محادثة خاصة"),
    ASK_WHERE("把问题加入哪个会话？", "Which chat is this question for?", "إلى أي محادثة تريد إضافة السؤال؟"),
    TEXT("将文字加入草稿", "Add text to a draft", "إضافة نص إلى مسودة"),
    IMAGES("将图片加入草稿", "Add images to a draft", "إضافة صور إلى مسودة"),
    PDF("将 PDF 加入草稿", "Add PDF to a draft", "إضافة ملف PDF إلى مسودة"),
    ATTACHMENT("将附件加入草稿", "Add attachment to a draft", "إضافة مرفق إلى مسودة"),
    STALE("原目标已变化。请重新选择。", "The destination changed. Choose again.", "تغيّرت الوجهة. أعد الاختيار."),
    SEARCH("搜索会话或 Bot", "Search chats or bots", "البحث عن محادثة أو روبوت"),
    UNAVAILABLE(
        "暂时没有可用的会话，请确认连接和 Bot 权限。",
        "No chats available. Check your connection and bot permissions.",
        "لا توجد محادثات متاحة. تحقّق من الاتصال وأذونات الروبوت.",
    ),
    NO_MATCH("没有匹配的会话", "No matching chats", "لا توجد محادثات مطابقة"),
    LATER("稍后", "Later", "لاحقًا"),
    READING("正在读取原件", "Reading original", "جارٍ قراءة الأصل"),
    COPY("处理副本", "Processed copy", "نسخة معدّلة"),
    ORIGINAL_KEPT(
        PROCESSED_PHOTO_NOTICE,
        "Processed copies will be sent. Originals stay unchanged.",
        "سيتم إرسال نسخ معدّلة دون تغيير الصور الأصلية.",
    ),
    ORIGINAL_REMOVED(
        PROCESSED_PHOTO_NO_ORIGINAL_NOTICE,
        "Compressed copies will be sent. Originals were not kept.",
        "سيتم إرسال نسخ مضغوطة. لم تُحفظ الصور الأصلية.",
    ),
    SOME_REMOVED(
        PROCESSED_PHOTO_MIXED_ORIGINAL_NOTICE,
        "Processed copies will be sent. Some originals were not kept.",
        "سيتم إرسال نسخ معدّلة. لم تُحفظ بعض الصور الأصلية.",
    ),
    UNKNOWN_ORIGINAL(PROCESSED_PHOTO_UNKNOWN_ORIGINAL_NOTICE, "Processed copies will be sent.", "سيتم إرسال نسخ معدّلة."),
    ;

    override fun localized(locale: HermesLocale): String =
        when (locale) {
            HermesLocale.ZH_CN, HermesLocale.SYSTEM -> zh
            HermesLocale.AR -> ar
            else -> en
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
