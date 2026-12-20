package app.hermes.android

import java.util.UUID

/** Keep only the request identity and original permission revision, never the prompt body. */
internal data class PrivatePromptNotice(
    val profile: String,
    val sessionId: String,
    val target: InboxTarget.Prompt,
    val requestKey: String,
    val accessRevision: Long,
    val route: PhoneProfileAccess? = null,
) {
    override fun toString() = "PrivatePromptNotice(redacted)"
}

internal fun privatePromptNotices(
    sessions: Collection<SessionState>,
    allowed: (String?) -> Boolean,
    denied: (String?, String?) -> Boolean,
    hasRead: (String) -> Boolean = { false },
    route: (String) -> PhoneProfileAccess? = { null },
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
                add(PrivatePromptNotice(profile, id, target, request.key, session.accessRevision, route(profile)))
            }
        }
    }

/** Tokens live only for the owning signed-in screen and only while the exact request is pending. */
internal class PromptNoticeQueue(
    private val publish: (String, PrivatePromptNotice) -> Boolean,
    private val cancel: (String) -> Unit,
) {
    private var observed: Set<PrivatePromptNotice>? = null
    private val posted = mutableMapOf<String, PrivatePromptNotice>()
    private val seen = linkedSetOf<String>()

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
        for (item in now) {
            val first = seen.add(item.requestKey)
            if (!first || previous == null || !background || item in previous) continue
            val token = UUID.randomUUID().toString()
            if (publish(token, item)) posted[token] = item
        }
        // Bound the inactive history. Reconnecting, reading or regaining a grant must not
        // turn a recently observed question into a new prompt.
        if (seen.size > 1024) {
            val current = now.mapTo(mutableSetOf()) { it.requestKey }
            val iterator = seen.iterator()
            while (seen.size > 1024 && iterator.hasNext()) {
                if (iterator.next() !in current) iterator.remove()
            }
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
        seen.clear()
        observed = null
    }
}
