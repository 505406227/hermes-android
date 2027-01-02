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
            if (session.blocksPromptResponses(turn)) continue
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
    private val baselineOrHandledKeys = linkedSetOf<String>()
    private val unreadForegroundPending = linkedMapOf<String, PrivatePromptNotice>()

    fun refresh(
        now: Set<PrivatePromptNotice>,
        background: Boolean,
    ) {
        val previous = observed
        observed = now
        posted.entries.removeAll { (token, target) ->
            (target !in now).also { if (it) cancel(token) }
        }
        // Any deferred foreground prompt that was read, resolved, expired, or replaced
        // moves to baselineOrHandledKeys and must never replay later.
        val pendingIterator = unreadForegroundPending.iterator()
        while (pendingIterator.hasNext()) {
            val (key, pendingItem) = pendingIterator.next()
            if (pendingItem !in now || pendingItem.route?.current == false) {
                pendingIterator.remove()
                baselineOrHandledKeys.add(key)
            }
        }
        // Baseline snapshots never notify. New unread same-turn foreground prompts wait
        // in unreadForegroundPending and notify at most once on transition to background.
        if (previous == null) {
            for (item in now) baselineOrHandledKeys.add(item.requestKey)
        } else {
            for (item in now) {
                val key = item.requestKey
                if (key in baselineOrHandledKeys) continue
                val pendingItem = unreadForegroundPending[key]
                if (pendingItem != null) {
                    if (pendingItem != item) {
                        unreadForegroundPending.remove(key)
                        baselineOrHandledKeys.add(key)
                    } else if (background) {
                        unreadForegroundPending.remove(key)
                        baselineOrHandledKeys.add(key)
                        val token = UUID.randomUUID().toString()
                        if (publish(token, item)) posted[token] = item
                    }
                    continue
                }
                if (item in previous) {
                    baselineOrHandledKeys.add(key)
                    continue
                }
                if (!background) {
                    unreadForegroundPending[key] = item
                } else {
                    baselineOrHandledKeys.add(key)
                    val token = UUID.randomUUID().toString()
                    if (publish(token, item)) posted[token] = item
                }
            }
        }
        // Bound the inactive history. Reconnecting, reading or regaining a grant must not
        // turn a recently observed question into a new prompt.
        if (baselineOrHandledKeys.size > 1024) {
            val current = now.mapTo(mutableSetOf()) { it.requestKey }
            val iterator = baselineOrHandledKeys.iterator()
            while (baselineOrHandledKeys.size > 1024 && iterator.hasNext()) {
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
        baselineOrHandledKeys.clear()
        unreadForegroundPending.clear()
        observed = null
    }
}
