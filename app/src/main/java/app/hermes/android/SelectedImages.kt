package app.hermes.android

import org.json.JSONObject

internal const val SLASH_MEDIA_CAPABILITY = "slash-exec-attachments-v1"

internal enum class ImageDestination(
    val label: String,
    val prefix: String,
    val method: String,
    val effect: String,
) {
    Background("后台任务", "/bg", "prompt.background", "启动独立后台任务，结果回到原会话。"),
    Question("临时提问", "/btw", "prompt.btw", "基于当前会话快照回答，不改主对话。"),
    Review("审阅", "/review", "slash.exec", "将本会话和选中的图片交给审阅任务。"),
    Refine("复盘", "/refine", "slash.exec", "复盘本会话，可能更新服务器上的记忆和技能。"),
    ;

    val slash get() = method == "slash.exec"
    fun command(text: String) = "$prefix $text"

    companion object {
        fun parse(text: String, questionMode: Boolean = false): ImageDestination? {
            if (questionMode) return Question
            val first = text.trimStart().takeWhile { !it.isWhitespace() }
            return entries.firstOrNull { it.prefix == first }
        }
    }
}

internal fun String.validSideText(): Boolean =
    isNotBlank() && trim() == this && codePointCount(0, length) <= 4000 && '\u0000' !in this

internal data class SelectedImages(
    val destination: ImageDestination,
    val text: String,
    val chosen: List<ComposerAttachment>,
) {
    fun belongsTo(draft: List<ComposerAttachment>): Boolean =
        text.validSideText() && chosen.onlyImages() && chosen.all { image -> draft.singleOrNull { it.id == image.id } == image }

    fun acknowledged(reply: JSONObject): Boolean? {
        if (reply.has("error")) return null
        return if (destination.slash) {
            if (reply.has("type") && reply.opt("type") != "exec") return null
            reply.opt("attachments_used") as? Boolean
        } else if (reply.nativeText("task_id").isNotBlank()) true else null
    }

    fun params(sessionId: String, owner: NativeUploadOwner, staged: NativeCheckpoint): JSONObject {
        if (staged.attachments != chosen || !belongsTo(staged.attachments) || staged.reply != null || staged.references != null) {
            throw NativeAttachmentInvalid("选中的图片已变化，未提交")
        }
        return JSONObject().put("session_id", sessionId).put("attachments", staged.explicitImageReceipts(owner, sessionId)).apply {
            if (destination.slash) put("command", destination.command(text)) else put("text", text)
        }
    }
}

/** A request never re-reads files from a different editor, or replaces the ordinary chat text. */
internal data class SideImageDraft(
    val turn: LiveTurn?,
    val input: String,
    val files: List<ComposerAttachment>,
    val initial: ImageDestination?,
) {
    val prompt get() = if (initial == null) input.trim() else input.trim().removePrefix(initial.prefix).trim()

    private fun fingerprint() = phoneTextDigest("${input.length}:$input:" + files.joinToString(",") { it.id })

    fun remember(selection: SelectedImages): String = JSONObject()
        .put("draft", fingerprint()).put("command", selection.destination.prefix).put("text", selection.text)
        .put("ids", org.json.JSONArray(selection.chosen.map { it.id })).toString()

    fun restore(raw: String?): SelectedImages? = runCatching {
        val value = JSONObject(raw ?: return null)
        if (value.opt("draft") != fingerprint()) return null
        val destination = ImageDestination.entries.singleOrNull { it.prefix == value.opt("command") } ?: return null
        if (initial != null && initial != destination) return null
        val ids = value.getJSONArray("ids")
        val chosen = List(ids.length()) { index -> files.single { it.id == ids.getString(index) } }
        SelectedImages(destination, value.getString("text"), chosen).takeIf { it.belongsTo(files) }
    }.getOrNull()

    fun matches(session: SessionState) =
        session.input == input && session.draftAttachments == files && !session.queue.hasSources &&
            session.queue.steering == null && session.live === turn && !session.preparingPhonePrompt &&
            (turn == null && session.nativePending == null ||
                turn != null && !turn.finished && turn.parts.none { it.pendingQuestionOrApproval() } &&
                    turn.native?.steering != true && turn.native?.stopping != true)

    companion object {
        fun capture(session: SessionState, initial: ImageDestination?) =
            SideImageDraft(session.live, session.input, session.draftAttachments.toList(), initial)
    }
}
