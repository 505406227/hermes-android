package app.hermes.android

import java.util.UUID

/** No message, title, question, command, answer or grant is retained here. */
internal data class PrivatePromptNotice(
    val profile: String,
    val sessionId: String,
    val target: InboxTarget.Prompt,
) {
    override fun toString() = "PrivatePromptNotice(redacted)"
}

internal fun privatePromptNotices(
    sessions: Collection<SessionState>,
    allowed: (String?) -> Boolean,
    denied: (String?, String?) -> Boolean,
    hasRead: (String) -> Boolean = { false },
): Set<PrivatePromptNotice> =
    buildSet {
        for (session in sessions) {
            val turn = session.pendingInboxTurn(denied, allowed) ?: continue
            val profile = session.botProfile?.takeIf(nativeProfileName::matches) ?: continue
            val id = session.sessionId?.takeIf(String::isNotBlank) ?: continue
            if (session.placeholderSid || isExternalChannelSource(session.sourceChannel)) continue
            for (request in session.messageRequests()) {
                if (hasRead(request.key)) continue
                val target = InboxTarget.Prompt(session.key, turn.startedAt, request.section)
                add(PrivatePromptNotice(profile, id, target))
            }
        }
    }

/** Tokens live only for the owning signed-in screen and only while the exact request is pending. */
internal class PromptNoticeQueue(
    private val publish: (String) -> Boolean,
    private val cancel: (String) -> Unit,
) {
    private var observed: Set<PrivatePromptNotice>? = null
    private val posted = mutableMapOf<String, PrivatePromptNotice>()

    fun refresh(
        now: Set<PrivatePromptNotice>,
        background: Boolean,
    ) {
        val previous = observed
        observed = now
        posted.entries.removeAll { (token, target) ->
            (target !in now).also { if (it) cancel(token) }
        }
        // Enabling, re-opening or going into the background must not replay old requests.
        if (previous == null || !background) return
        for (item in now - previous) {
            val token = UUID.randomUUID().toString()
            if (publish(token)) posted[token] = item
        }
    }

    fun take(
        token: String,
        now: Set<PrivatePromptNotice>,
    ): PrivatePromptNotice? {
        val item = posted.remove(token) ?: return null
        cancel(token)
        return item.takeIf { it in now }
    }

    fun clear() {
        posted.keys.forEach(cancel)
        posted.clear()
        observed = null
    }
}
