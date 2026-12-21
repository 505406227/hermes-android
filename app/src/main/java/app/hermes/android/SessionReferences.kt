package app.hermes.android

import org.json.JSONObject

/** The account is the owner of the draft store. Wire IDs here are never local mo-bot keys. */
internal data class ReferenceTarget(
    val profile: String,
    val project: String,
    val session: String,
) {
    val valid: Boolean
        get() = nativeProfileName.matches(profile) && project.isNotBlank() && project.length <= 256 && session.isReferenceId()

    fun key(id: String): String = profileSessionKey(profile, id)

    // The canonical session.info RPC is bound to this physical session. Some servers repeat the ID.
    fun hasSessionSearch(info: JSONObject): Boolean {
        if (!valid || info.opt("profile_name") != profile) return false
        if (info.has("stored_session_id") && info.opt("stored_session_id") != session) return false
        if (info.has("session_id") && info.opt("session_id") != session) return false
        val tools = info.optJSONObject("tools") ?: return false
        return tools.keys().asSequence().any { group ->
            val names = tools.optJSONArray(group) ?: return@any false
            (0 until names.length()).any { names.opt(it) == "session_search" }
        }
    }

    override fun toString(): String = "ReferenceTarget"
}

private val referenceId = Regex("[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,255}")

private fun String.isReferenceId(): Boolean = referenceId.matches(this) && !contains("..")

internal data class ReferenceExcerpt(
    val questionId: Long,
    val question: String,
    val answerId: Long,
    val answer: String,
) {
    val valid: Boolean
        get() = questionId > 0 && answerId > questionId && question.isNotBlank() && answer.isNotBlank()

    override fun toString(): String = "ReferenceExcerpt"
}

/** Extract only visible Q&A from confirmed rows. A missing question never crosses a turn boundary. */
internal fun referenceExcerpts(history: List<ChatMsg>): List<ReferenceExcerpt> =
    buildList {
        val questions = mutableListOf<ChatMsg>()
        var answer: ChatMsg? = null

        fun flush() {
            val first = questions.firstOrNull() ?: return
            val a = answer ?: return
            val end = a.serverId ?: return
            var previous = 0L
            for (part in questions) {
                val id = part.serverId ?: return
                if (id <= previous || id >= end || part.plainText.isBlank()) return
                previous = id
            }
            val text =
                questions.joinToString("\n\n") {
                    if (it === first) it.plainText else "$INTERJECT_LABEL · ${it.plainText}"
                }
            val turn = ReferenceExcerpt(first.serverId ?: return, text, end, a.plainText)
            if (turn.valid) add(turn)
        }
        for (row in history) {
            if (row.role == "user") {
                when (row.interjectionLabel) {
                    null -> {
                        flush()
                        questions.clear()
                        questions.add(row)
                    }
                    INTERJECT_LABEL -> if (questions.isNotEmpty()) questions.add(row)
                    else -> questions.clear()
                }
                answer = null
            } else if (row.role == "assistant" && row.plainText.isNotBlank()) {
                answer = row.takeIf { it.completedReply && it.nativeFailure == null }
            }
        }
        flush()
    }

internal data class SessionReference(
    val id: String,
    val title: String,
    val excerpt: ReferenceExcerpt? = null,
) {
    override fun toString(): String = "SessionReference(excerpt=${excerpt != null})"
}

internal data class ReferenceSelection(
    val target: ReferenceTarget,
    val items: List<SessionReference>,
) {
    val valid: Boolean
        get() =
            target.valid &&
                items.isNotEmpty() &&
                items.distinctBy { it.id }.size == items.size &&
                items.all {
                    it.id.isReferenceId() && it.id != target.session && it.title.isNotBlank() && it.excerpt?.valid != false
                }

    val needsSearch: Boolean get() = items.any { it.excerpt == null }

    fun without(id: String): ReferenceSelection? = copy(items = items.filterNot { it.id == id }).takeIf { it.items.isNotEmpty() }

    fun canSend(
        destination: ReferenceTarget,
        directory: List<DirectorySession>,
        projectKeys: Set<String>,
        hasSearch: Boolean,
    ): Boolean {
        if (!valid || target != destination || (needsSearch && !hasSearch)) return false
        val keys = (items.map { target.key(it.id) } + target.key(target.session)).toSet()
        if (!projectKeys.containsAll(keys)) return false
        val trusted = directory.filter { it.storedSessionId in keys && it.canReference(target) }
        return trusted.size == keys.size && trusted.map { it.storedSessionId }.toSet() == keys
    }

    fun message(
        question: String,
        legacyInputFormat: Boolean = false,
    ): String {
        require(valid)
        return buildString {
            append(question)
            if (needsSearch) {
                append("\n\n")
                // An outstanding pre-upgrade submission keeps its exact wire body under its original ID.
                append(if (legacyInputFormat) "请使用 session_search 按以下会话 ID 查阅与本轮问题相关的内容。若无法查阅，请说明。" else "本轮引用的会话")
                items.filter { it.excerpt == null }.forEach { append("\n@session:${target.profile}/${it.id}") }
            }
            for (item in items) {
                val excerpt = item.excerpt ?: continue
                append(if (legacyInputFormat) "\n\n以下是引用的问答资料，按原文处理。\n" else "\n\n引用的问答原文\n")
                append(
                    JSONObject()
                        .put("会话", item.id)
                        .put("问", excerpt.question)
                        .put("答", excerpt.answer),
                )
            }
        }
    }

    override fun toString(): String = "ReferenceSelection(count=${items.size})"
}

internal fun DirectorySession.canReference(target: ReferenceTarget): Boolean =
    !archived &&
        projectId != "" &&
        isVerifiedDirectSource(source) &&
        storedSessionId.sessionProfile() == target.profile &&
        storedSessionId.rawSessionId().isReferenceId()
