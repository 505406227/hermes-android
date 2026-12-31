package app.hermes.android

/** Keep a dismissed notice dismissed when the display language changes. */
internal sealed interface ComposerNotice {
    data class Feedback(
        val text: String,
    ) : ComposerNotice
}

internal enum class ComposerBlock : ComposerNotice {
    TextUpdating,
    StandardModeRequired,
    DraftNeedsReview,
    QueueFailed,
    CheckCurrentTask,
    ImagesOnly,
    AnswerFirst,
    CommandAttachmentsUnavailable,
    AttachmentRequired,
    CommandUnavailable,
    TasksPending,
    CheckPreviousCommand,
    TaskOrDraftChanged,
}

internal class ChatComposerLabels(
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

    val archived = text("已归档 · 只读", "Archived · Read-only", "مؤرشف · للقراءة فقط")
    val history = text("历史会话 · 只读", "History · Read-only", "السجل · للقراءة فقط")
    val localArchive = text("本机归档 · 仅查看", "Local archive · View only", "أرشيف محلي · للعرض فقط")
    val missingBot = text("缺少 Bot · 仅查看", "Missing Bot · View only", "البوت مفقود · للعرض فقط")
    val checkingPermissions = text("确认权限中…", "Checking permissions…", "جارٍ التحقق من الأذونات…")
    val saveDraft = text("保存草稿", "Save draft", "حفظ المسودة")
    val cannotSend = text("暂时无法发送", "Cannot send yet", "يتعذر الإرسال حاليًا")
    val askSideQuestion = text("输入问题", "Ask a side question", "اطرح سؤالًا جانبيًا")
    val interjectPrompt = text("输入文字插话", "Type to interject", "اكتب للتدخّل")
    val nextMessage = text("输入下一条消息", "Type next message", "اكتب الرسالة التالية")
    val awaitingReply = text("等待回答", "Waiting for reply", "بانتظار الرد")
    val awaitingApproval = text("等待审批", "Waiting for approval", "بانتظار الموافقة")
    val mentionMember = text("发消息，@ 成员", "Message, @ member", "رسالة، @ عضو")
    val message = text("发消息", "Message", "رسالة")

    val localDraft = text("本地草稿 · 仅查看复制", "Local draft · View or copy only", "مسودة محلية · للعرض والنسخ فقط")
    val selectChatAgain =
        text(
            "已暂停发送 · 请从列表重新选择会话",
            "Sending paused. Select this chat again from the list.",
            "توقف الإرسال مؤقتًا. أعد اختيار هذه المحادثة من القائمة.",
        )
    val archivedChat = text("已归档会话 · 只读", "Archived chat · Read-only", "محادثة مؤرشفة · للقراءة فقط")
    val legacyChat = text("历史会话不支持续写 · 只读", "This older chat is read-only.", "هذه المحادثة القديمة للقراءة فقط.")
    val localArchiveChat = text("本机归档记录 · 仅查看", "Locally archived chat · View only", "محادثة مؤرشفة محليًا · للعرض فقط")
    val missingBotIdentity = text("缺少 Bot 身份 · 仅查看", "Missing Bot · View only", "البوت مفقود · للعرض فقط")
    val checkingAccess = text("正在确认会话权限…", "Checking chat access…", "جارٍ التحقق من أذونات المحادثة…")
    val readOnlyQueue = text("排队内容 · 仅查看复制", "Queued messages · View or copy only", "الرسائل المنتظرة · للعرض والنسخ فقط")

    fun readOnlyChannel(channel: String?): String {
        if (channel.isNullOrBlank()) return text("只读", "Read-only", "للقراءة فقط")
        val name = locale.isolateTitle(channel)
        return text("$name · 只读", "$name · Read-only", "$name · للقراءة فقط")
    }

    fun readOnlyChat(channel: String?): String {
        val name =
            channel
                ?.takeIf(String::isNotBlank)
                ?.let(locale::isolateTitle)
                ?: text("外部频道", "External channel", "قناة خارجية")
        return text("$name · 只读会话", "$name · Read-only chat", "$name · محادثة للقراءة فقط")
    }

    val checkingImage = text("正在确认图片插话…", "Checking image delivery…", "جارٍ التحقق من إرسال الصورة…")
    val interjectImpact = text("插话可能暂停当前目标", "Interjecting may pause the task", "قد يوقف التدخّل المهمة مؤقتًا")
    val queuedImpact = text("本轮结束后发送", "Send after this turn", "الإرسال بعد هذا الرد")
    val switchToQueue = text("改为排队", "Queue instead", "إضافة إلى قائمة الانتظار")
    val switchToInterject = text("改为插话", "Interject instead", "التبديل إلى التدخّل")
    val clearPausedQueue =
        when (locale) {
            HermesLocale.JA -> "この端末の送信待ちを消去しますか？"
            HermesLocale.KO -> "이 휴대전화의 전송 대기열을 비울까요?"
            HermesLocale.DE -> "Warteschlange auf diesem Gerät leeren?"
            HermesLocale.FR -> "Vider la file d’attente de ce téléphone ?"
            HermesLocale.ES -> "¿Vaciar la cola de este teléfono?"
            HermesLocale.PT_BR -> "Esvaziar a fila deste celular?"
            else -> text("清空本机待发消息？", "Clear the queue on this phone?", "مسح الرسائل المنتظرة على هذا الهاتف؟")
        }
    val clearWaiting = if (locale == HermesLocale.ZH_CN || locale == HermesLocale.SYSTEM) "清空手机待发消息？" else clearPausedQueue
    val confirmClear =
        when (locale) {
            HermesLocale.JA -> "送信待ちを消去"
            HermesLocale.KO -> "대기열 비우기"
            HermesLocale.DE -> "Warteschlange leeren"
            HermesLocale.FR -> "Vider la file"
            HermesLocale.ES -> "Vaciar cola"
            HermesLocale.PT_BR -> "Esvaziar fila"
            else -> text("确认清空", "Clear queue", "مسح قائمة الانتظار")
        }
    val queueChanged = text("队列状态已变更，请重新检查", "The queue changed. Check it again.", "تغيّرت قائمة الانتظار. راجعها مجددًا.")
    val clearFailed =
        text(
            "未清空。请检查队列和手机存储。",
            "Couldn’t clear the queue. Check the queue and phone storage.",
            "تعذّر مسح قائمة الانتظار. تحقّق من قائمة الانتظار ومساحة تخزين الهاتف.",
        )

    fun clearPausedImpact(
        clearableCount: Int,
        awaitingReview: Boolean,
    ): String {
        val count = locale.isolateTitle(clearableCount.toString())
        val retained =
            when (locale) {
                HermesLocale.JA -> if (awaitingReview) "下書きと未確認のメッセージ" else "下書き"
                HermesLocale.KO -> if (awaitingReview) "초안과 미확인 메시지" else "초안"
                HermesLocale.DE -> if (awaitingReview) "Entwurf und unbestätigte Nachrichten" else "Entwurf"
                HermesLocale.FR -> if (awaitingReview) "le brouillon et les messages non confirmés" else "le brouillon"
                HermesLocale.ES -> if (awaitingReview) "el borrador y los mensajes sin confirmar" else "el borrador"
                HermesLocale.PT_BR -> if (awaitingReview) "o rascunho e as mensagens não confirmadas" else "o rascunho"
                else ->
                    if (awaitingReview) {
                        text("草稿和未确认消息", "your draft and unconfirmed messages", "المسودة والرسائل غير المؤكدة")
                    } else {
                        text("输入框中的草稿", "your draft", "المسودة في حقل الكتابة")
                    }
            }
        return when (locale) {
            HermesLocale.JA -> "このチャットの送信待ちのメッセージを $count 件削除します。${retained}は残ります。"
            HermesLocale.KO -> "이 채팅의 전송 대기 메시지 ${count}개를 삭제합니다. 유지되는 항목은 ${retained}입니다."
            HermesLocale.DE -> "Aus der Warteschlange dieses Chats entfernen: $count. Beibehalten: $retained."
            HermesLocale.FR -> "Retirer $count de la file de cette discussion et conserver $retained."
            HermesLocale.ES -> "Quitar $count de la cola de este chat y conservar $retained."
            HermesLocale.PT_BR -> "Remover $count da fila desta conversa e manter $retained."
            else ->
                text(
                    "将移除当前会话的 $count 条待发消息，保留$retained。",
                    "Remove $count from this chat’s queue and keep $retained.",
                    "سنحذف الرسائل المنتظرة في هذه المحادثة ($count) ونُبقي $retained.",
                )
        }
    }

    fun clearWaitingImpact(clearableCount: Int): String {
        val count = locale.isolateTitle(clearableCount.toString())
        return when (locale) {
            HermesLocale.JA -> "このチャットの送信待ちを $count 件削除します。下書き、未確認のメッセージ、サーバーのキューは残ります。"
            HermesLocale.KO -> "이 채팅의 전송 대기 메시지 ${count}개를 삭제합니다. 초안, 미확인 메시지, 서버 대기열은 유지됩니다."
            HermesLocale.DE ->
                "Entfernt $count aus der Warteschlange dieses Chats. Entwurf, unbestätigte Nachrichten und Serverwarteschlange bleiben."
            HermesLocale.FR ->
                "Retirer $count de la file de cette discussion. Conserver le brouillon, les messages non confirmés et la file du serveur."
            HermesLocale.ES ->
                "Quitar $count de la cola de este chat. Se mantienen el borrador, los mensajes sin confirmar y la cola del servidor."
            HermesLocale.PT_BR ->
                "Remover $count da fila desta conversa. Manter o rascunho, as mensagens não confirmadas e a fila do servidor."
            else ->
                text(
                    "将移除这段对话的 $count 条待发消息。保留草稿、未确认消息和服务器队列。",
                    "Remove $count from this chat’s queue. Your draft, unconfirmed messages and server queue stay intact.",
                    "سنحذف الرسائل المنتظرة في هذه المحادثة ($count). ستبقى المسودة والرسائل غير المؤكدة وطابور الخادم.",
                )
        }
    }

    val insertQuestion =
        when (locale) {
            HermesLocale.JA -> "質問を挿入"
            HermesLocale.KO -> "질문 삽입"
            HermesLocale.DE -> "Frage einfügen"
            HermesLocale.FR -> "Insérer la question"
            HermesLocale.ES -> "Insertar pregunta"
            HermesLocale.PT_BR -> "Inserir pergunta"
            else -> text("插入问询", "Insert question", "إدراج السؤال")
        }
    val stopCurrent = text("停止当前任务", "Stop current task", "إيقاف المهمة الحالية")
    val liveTranscript =
        when (locale) {
            HermesLocale.JA -> "リアルタイムで文字起こし中…"
            HermesLocale.KO -> "실시간으로 받아쓰는 중…"
            HermesLocale.DE -> "Live-Transkription…"
            HermesLocale.FR -> "Transcription en direct…"
            HermesLocale.ES -> "Transcripción en directo…"
            HermesLocale.PT_BR -> "Transcrição ao vivo…"
            else -> text("正在实时转写…", "Live transcription…", "جارٍ تحويل الكلام إلى نص مباشرةً…")
        }
    val transcribing =
        when (locale) {
            HermesLocale.JA -> "録音を文字起こし中…"
            HermesLocale.KO -> "녹음을 텍스트로 변환 중…"
            HermesLocale.DE -> "Aufnahme wird transkribiert…"
            HermesLocale.FR -> "Transcription de l’enregistrement…"
            HermesLocale.ES -> "Transcribiendo la grabación…"
            HermesLocale.PT_BR -> "Transcrevendo a gravação…"
            else -> text("正在转成文字…", "Transcribing audio…", "جارٍ تحويل التسجيل إلى نص…")
        }
    val releaseToCancel =
        when (locale) {
            HermesLocale.JA -> "離すとキャンセル"
            HermesLocale.KO -> "놓으면 취소"
            HermesLocale.DE -> "Loslassen zum Abbrechen"
            HermesLocale.FR -> "Relâcher pour annuler"
            HermesLocale.ES -> "Suelta para cancelar"
            HermesLocale.PT_BR -> "Solte para cancelar"
            else -> text("松手取消", "Release to cancel", "أفلِت للإلغاء")
        }
    val transcribe =
        when (locale) {
            HermesLocale.JA -> "文字起こし"
            HermesLocale.KO -> "받아쓰기"
            HermesLocale.DE -> "Transkribieren"
            HermesLocale.FR -> "Transcrire"
            HermesLocale.ES -> "Transcribir"
            HermesLocale.PT_BR -> "Transcrever"
            else -> text("转文字", "Transcribe", "تحويل إلى نص")
        }
    val retry: String
        get() =
            when (locale) {
                HermesLocale.JA -> "再試行"
                HermesLocale.KO -> "다시 시도"
                HermesLocale.DE -> "Erneut versuchen"
                HermesLocale.FR -> "Réessayer"
                HermesLocale.ES -> "Reintentar"
                HermesLocale.PT_BR -> "Tentar de novo"
                else -> AppStrings.resolve(locale, AppStringKey.ACTION_RETRY)
            }
    val discard =
        when (locale) {
            HermesLocale.JA -> "破棄"
            HermesLocale.KO -> "버리기"
            HermesLocale.DE -> "Verwerfen"
            HermesLocale.FR -> "Ignorer"
            HermesLocale.ES -> "Descartar"
            HermesLocale.PT_BR -> "Descartar"
            else -> text("丢弃", "Discard", "تجاهل")
        }
    val transcriptNotSaved =
        when (locale) {
            HermesLocale.JA -> "保存も送信もされていません。テキストをコピーしてください。"
            HermesLocale.KO -> "저장하거나 전송하지 않았습니다. 텍스트를 복사하세요."
            HermesLocale.DE -> "Entwurf weder gespeichert noch gesendet. Kopiere den Text."
            HermesLocale.FR -> "Brouillon ni enregistré ni envoyé. Copiez le texte."
            HermesLocale.ES -> "Borrador sin guardar ni enviar. Copia el texto."
            HermesLocale.PT_BR -> "Rascunho não salvo nem enviado. Copie o texto."
            else ->
                text(
                    "草稿未能保存，请手动复制（未自动发送）",
                    "Draft not saved or sent. Copy the text to keep it.",
                    "لم تُحفظ المسودة ولم تُرسل. انسخ النص للاحتفاظ به.",
                )
        }
    val suggestionFill = text("填入", "Insert", "إدراج")
    val insertSuggestion = text("填入建议", "Insert suggestion", "إدراج الاقتراح")

    fun command(
        name: String,
        description: String,
    ): String = locale.isolateTitle(name) + " · " + locale.isolateTitle(description)

    fun review(approval: Boolean): String =
        if (approval) {
            text("收起键盘，查看审批", "Hide keyboard and review approval", "إخفاء لوحة المفاتيح ومراجعة طلب الموافقة")
        } else {
            text("收起键盘，查看问题", "Hide keyboard and view question", "إخفاء لوحة المفاتيح وعرض السؤال")
        }

    fun queue(count: Int): String {
        val number = locale.isolateTitle(count.toString())
        return text(
            "收起键盘，查看 $number 条待发",
            "Hide keyboard and view queue ($number)",
            "إخفاء لوحة المفاتيح وعرض قائمة الانتظار ($number)",
        )
    }

    fun attachment(open: Boolean): String =
        if (open) {
            text("收起附件面板", "Close attachment panel", "إغلاق لوحة المرفقات")
        } else {
            text("添加附件", "Add attachment", "إضافة مرفق")
        }

    fun action(
        action: ComposerAction,
        sendVoice: Boolean = false,
        sendSuggestion: Boolean = false,
    ): String =
        when (action) {
            ComposerAction.Mic -> voiceInput(sendVoice)
            ComposerAction.Stop -> AppStrings.resolve(locale, AppStringKey.ACTION_STOP)
            ComposerAction.Clear -> text(action.label, "Clear queued messages", "مسح الرسائل المنتظرة")
            ComposerAction.Queue, ComposerAction.AttachmentsQueue -> text(action.label, "Queue", "إضافة إلى قائمة الانتظار")
            ComposerAction.Interject -> text("插话", "Interject", "تدخّل")
            ComposerAction.ImageChoice -> text(action.label, "Add image now or queue it", "إضافة صورة الآن أو وضعها في قائمة الانتظار")
            ComposerAction.Send ->
                if (sendSuggestion) {
                    text("发送建议内容", "Send suggestion", "إرسال الاقتراح")
                } else {
                    AppStrings.resolve(locale, AppStringKey.CHAT_SEND)
                }
        }

    private fun voiceInput(sendVoice: Boolean): String =
        when (locale) {
            HermesLocale.JA -> if (sendVoice) "音声入力、文字起こし後に自動送信" else "音声入力"
            HermesLocale.KO -> if (sendVoice) "음성 입력, 텍스트로 변환 후 자동 전송" else "음성 입력"
            HermesLocale.DE -> if (sendVoice) "Spracheingabe, nach der Transkription automatisch senden" else "Spracheingabe"
            HermesLocale.FR -> if (sendVoice) "Dictée, envoi automatique après transcription" else "Dictée"
            HermesLocale.ES -> if (sendVoice) "Dictado, envío automático tras la transcripción" else "Dictado"
            HermesLocale.PT_BR -> if (sendVoice) "Ditado, envio automático após a transcrição" else "Ditado"
            else ->
                if (sendVoice) {
                    text(
                        "语音输入，识别后自动发送",
                        "Voice input, send automatically after transcription",
                        "إدخال صوتي، يُرسل النص تلقائيًا بعد تحويل الكلام إلى نص",
                    )
                } else {
                    text(ComposerAction.Mic.label, "Voice input", "إدخال صوتي")
                }
        }

    fun suggestionDescription(suggestionText: String): String {
        val suggestion = locale.isolateTitle(suggestionText)
        return text(
            "将下一句建议填入草稿，$suggestion",
            "Insert suggestion into draft, $suggestion",
            "إدراج الاقتراح في المسودة، $suggestion",
        )
    }

    fun notice(reason: ComposerNotice): String =
        when (reason) {
            is ComposerNotice.Feedback -> reason.text
            ComposerBlock.TextUpdating ->
                text("文字还在更新。请核对后重试。", "Text is still updating. Check it and try again.", "لا يزال النص يتغيّر. راجعه وحاول مجددًا.")
            ComposerBlock.StandardModeRequired ->
                text(
                    "请在标准模式下使用指令。原稿已保留。",
                    "Use commands in standard mode. Your draft is still here.",
                    "استخدم الأوامر في الوضع العادي. مسودتك ما زالت هنا.",
                )
            ComposerBlock.DraftNeedsReview -> text("请先处理当前草稿。", "Review your draft first.", "راجع المسودة الحالية أولًا.")
            ComposerBlock.QueueFailed ->
                text(
                    "未能排队。请核对会话和手机存储。",
                    "Couldn’t queue the message. Check the chat and phone storage.",
                    "تعذّرت إضافة الرسالة إلى قائمة الانتظار. تحقّق من المحادثة ومساحة التخزين.",
                )
            ComposerBlock.CheckCurrentTask -> text("请先核对本轮任务。", "Check the current task first.", "راجع المهمة الحالية أولًا.")
            ComposerBlock.ImagesOnly ->
                text(
                    "插话只能附图片。其他文件可排队发送。",
                    "Only images can be attached when interjecting. Queue other files.",
                    "يمكن إرفاق صور فقط عند التدخّل. ضع الملفات الأخرى في قائمة الانتظار.",
                )
            ComposerBlock.AnswerFirst ->
                text(
                    "请先处理待答问题并核对会话。",
                    "Answer the pending question and check the chat first.",
                    "أجب عن السؤال المعلّق وراجع المحادثة أولًا.",
                )
            ComposerBlock.CommandAttachmentsUnavailable ->
                text("当前连接不支持指令附件。", "This connection doesn’t support command attachments.", "هذا الاتصال لا يدعم مرفقات الأوامر.")
            ComposerBlock.AttachmentRequired -> text("请先添加要审阅的附件。", "Add an attachment to review first.", "أضف مرفقًا للمراجعة أولًا.")
            ComposerBlock.CommandUnavailable ->
                text("当前会话不支持这条指令。", "This chat doesn’t support that command.", "هذه المحادثة لا تدعم هذا الأمر.")
            ComposerBlock.TasksPending ->
                text("请先处理正在执行或排队的任务。", "Handle active or queued tasks first.", "عالج المهام الجارية أو المنتظرة أولًا.")
            ComposerBlock.CheckPreviousCommand -> text("请先核对上次指令。", "Check the previous command first.", "راجع الأمر السابق أولًا.")
            ComposerBlock.TaskOrDraftChanged ->
                text(
                    "任务或草稿已变化。请核对后再排队。",
                    "The task or draft changed. Check it before queuing.",
                    "تغيّرت المهمة أو المسودة. راجعها قبل إضافتها إلى قائمة الانتظار.",
                )
        }
}

private val labelsByLocale = HermesLocale.entries.associateWith(::ChatComposerLabels)

internal val HermesLocale.composerLabels: ChatComposerLabels
    get() = labelsByLocale.getValue(this)
