package app.hermes.android

import android.content.SharedPreferences
import org.json.JSONObject

internal const val SLASH_MEDIA_CAPABILITY = "slash-exec-attachments-v1"

internal enum class SideDestination(
    val label: String,
    val prefix: String,
    val method: String,
    val effect: String,
) {
    Background("后台任务", "/bg", "prompt.background", "启动独立后台任务，结果回到原会话。"),
    Question("临时提问", "/btw", "prompt.btw", "基于当前会话快照回答，不改主对话。"),
    Review("审阅", "/review", "slash.exec", "将本会话和选中的附件交给审阅任务。"),
    Refine("复盘", "/refine", "slash.exec", "复盘本会话，可能更新服务器上的记忆和技能。"),
    ;

    val slash get() = method == "slash.exec"

    fun command(text: String) = "$prefix $text"

    fun argument(input: String) =
        input.trim().let { text ->
            if (parse(text) == this) text.drop(prefix.length).trim() else text
        }

    companion object {
        fun parse(
            text: String,
            questionMode: Boolean = false,
        ): SideDestination? {
            if (questionMode) return Question
            val first = text.trimStart().takeWhile { !it.isWhitespace() }
            return entries.firstOrNull { it.prefix.equals(first, ignoreCase = true) }
        }
    }
}

internal fun String.validSideText(): Boolean = isNotBlank() && trim() == this && codePointCount(0, length) <= 4000 && '\u0000' !in this

// A typed reference would add context outside the visible selection. Only this request's
// checked file.attach receipts may contribute a reference.
private val sideContextToken = Regex("""@(?:[\w.-]+:|diff\b)""", RegexOption.IGNORE_CASE)

internal fun String.hasSideContext() = sideContextToken.containsMatchIn(this)

internal data class SelectedSideFiles(
    val destination: SideDestination,
    val text: String,
    val chosen: List<ComposerAttachment>,
) {
    fun plainIssue(): String? =
        when {
            destination.slash || chosen.isNotEmpty() -> "请先选择任务和附件"
            !text.validSideText() -> "请输入 1 至 4000 字的任务说明，原稿已保留"
            text.hasSideContext() -> "请去掉说明里的 @ 引用，需要附件时请明确勾选"
            else -> null
        }

    fun belongsTo(draft: List<ComposerAttachment>): Boolean =
        text.validSideText() &&
            !text.hasSideContext() &&
            chosen.size in 1..MAX_COMPOSER_IMAGES &&
            chosen.distinctBy { it.id }.size == chosen.size &&
            chosen.all { file ->
                destination.unavailableFor(file) == null &&
                    draft.singleOrNull { it.id == file.id } == file
            }

    val includesFiles get() =
        chosen.any {
            it.sideKind() in
                setOf(SideFileKind.Office, SideFileKind.Text)
        }
    val includesMedia get() =
        chosen.any {
            it.sideKind() in
                setOf(SideFileKind.Photo, SideFileKind.Audio, SideFileKind.Video)
        }

    // Side tasks acknowledge a task ID before the model reads anything. Slash commands only
    // attest to their payload as a whole, including references which might not expand.
    val confirmsMediaUse get() = destination.slash && !includesFiles

    fun acknowledged(reply: JSONObject): Boolean? {
        return if (destination.slash) {
            if (!reply.isCommandOutput()) return null
            reply.opt("attachments_used") as? Boolean
        } else if (reply.sideTaskId(destination) != null) {
            true
        } else {
            null
        }
    }
}

/** A request never re-reads files from a different editor, or replaces the ordinary chat text. */
internal data class SideAttachmentDraft(
    val turn: LiveTurn?,
    val input: String,
    val files: List<ComposerAttachment>,
    val initial: SideDestination?,
    val accessRevision: Long = 0L,
) {
    val prompt get() = initial?.argument(input) ?: input.trim()

    private fun fingerprint() =
        phoneTextDigest(
            "$accessRevision:${input.length}:$input:" + files.toAttachmentJson(),
        )

    fun remember(selection: SelectedSideFiles): String =
        JSONObject()
            .put(
                "draft",
                fingerprint(),
            ).put("command", selection.destination.prefix)
            .put("text", selection.text)
            .put("ids", org.json.JSONArray(selection.chosen.map { it.id }))
            .toString()

    // A half-completed form can be restored for editing only. Consent is never restored.
    fun restoreEditing(raw: String?): SelectedSideFiles? =
        runCatching {
            val value = JSONObject(raw ?: return null)
            if (value.opt("draft") != fingerprint()) return null
            val destination =
                SideDestination.entries.singleOrNull { it.prefix == value.opt("command") }
                    ?: return null
            if (initial != null && initial != destination) return null
            val ids = value.getJSONArray("ids")
            val chosen = List(ids.length()) { index -> files.single { it.id == ids.getString(index) } }
            if (chosen.distinctBy { it.id }.size != chosen.size) return null
            SelectedSideFiles(destination, value.getString("text"), chosen)
        }.getOrNull()

    fun restore(raw: String?): SelectedSideFiles? =
        restoreEditing(raw)?.takeIf {
            it.belongsTo(files)
        }

    fun sameEditor(session: SessionState) =
        sameEditor(
            session.input,
            session.draftAttachments,
            session.queue.hasSources,
            session.accessRevision,
        )

    fun sameEditor(
        current: String,
        attachments: List<ComposerAttachment>,
        hasSources: Boolean,
        revision: Long,
    ) = revision == accessRevision && current == input && attachments == files && !hasSources

    fun matches(session: SessionState) =
        sameEditor(session) &&
            session.queue.steering == null &&
            session.live === turn &&
            !session.preparingPhonePrompt &&
            (
                turn == null &&
                    session.nativePending == null ||
                    turn != null &&
                    !turn.finished &&
                    turn.parts.none { it.pendingQuestionOrApproval() } &&
                    turn.native?.steering != true &&
                    turn.native?.stopping != true
            )

    companion object {
        fun capture(
            session: SessionState,
            initial: SideDestination?,
        ) = SideAttachmentDraft(
            session.live,
            session.input,
            session.draftAttachments.toList(),
            initial,
            session.accessRevision,
        )
    }
}

// Remove file selections even across a later cold start. Retain the user's independent note.
internal fun SharedPreferences.dropSideSelections(matches: (String) -> Boolean) {
    val prefix = "chat_action:side-note:"
    val editor = edit()
    for ((key, raw) in all) {
        if (!key.startsWith(prefix) || !matches(key.removePrefix(prefix))) continue
        val note =
            runCatching {
                JSONObject(raw as String).put("ids", org.json.JSONArray()).toString()
            }.getOrNull()
        if (note != null) editor.putString(key, note) else editor.remove(key)
    }
    editor.apply()
}
