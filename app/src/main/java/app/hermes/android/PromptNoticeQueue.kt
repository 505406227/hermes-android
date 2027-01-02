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
    private var publish: (String, PrivatePromptNotice) -> Boolean,
    private var cancel: (String) -> Unit,
) {
    private var observed: Set<PrivatePromptNotice>? = null
    private val posted = mutableMapOf<String, PrivatePromptNotice>()
    private val baselineOrHandledKeys = linkedSetOf<String>()
    private val unreadForegroundPending = linkedMapOf<String, PrivatePromptNotice>()

    fun rebind(
        publish: (String, PrivatePromptNotice) -> Boolean,
        cancel: (String) -> Unit,
    ) {
        this.publish = publish
        this.cancel = cancel
    }

    fun refresh(
        now: Set<PrivatePromptNotice>,
        background: Boolean,
        visibleSessionKeys: Set<String> = emptySet(),
        canNotify: Boolean = true,
    ) {
        val previous = observed
        observed = now
        posted.entries.removeAll { (token, target) ->
            (target !in now || target.route?.current == false || !canNotify).also {
                if (it) cancel(token)
            }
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
        // Baseline snapshots never notify. New unread same-turn prompts seen in the foreground
        // or inside an open bubble wait in unreadForegroundPending and notify at most once on
        // transition to background without that bubble visible (only while canNotify is true).
        if (previous == null) {
            for (item in now) baselineOrHandledKeys.add(item.requestKey)
        } else {
            for (item in now) {
                val key = item.requestKey
                if (key in baselineOrHandledKeys) continue
                val itemBackground = background && item.target.sessionKey !in visibleSessionKeys
                val pendingItem = unreadForegroundPending[key]
                if (pendingItem != null) {
                    if (pendingItem != item) {
                        unreadForegroundPending.remove(key)
                        baselineOrHandledKeys.add(key)
                    } else if (itemBackground) {
                        unreadForegroundPending.remove(key)
                        baselineOrHandledKeys.add(key)
                        if (canNotify) {
                            val token = UUID.randomUUID().toString()
                            if (publish(token, item)) posted[token] = item
                        }
                    }
                    continue
                }
                if (item in previous) {
                    baselineOrHandledKeys.add(key)
                    continue
                }
                if (!itemBackground) {
                    unreadForegroundPending[key] = item
                } else {
                    baselineOrHandledKeys.add(key)
                    if (canNotify) {
                        val token = UUID.randomUUID().toString()
                        if (publish(token, item)) posted[token] = item
                    }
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

    fun restoreMissingVisible(
        now: Set<PrivatePromptNotice>,
        background: Boolean,
        visibleSessionKeys: Set<String> = emptySet(),
        canNotify: Boolean = true,
        isStillPosted: (String) -> Boolean,
        republishSilent: (String, PrivatePromptNotice) -> Boolean,
    ) {
        val iterator = posted.entries.iterator()
        while (iterator.hasNext()) {
            val (token, item) = iterator.next()
            if (item !in now || item.route?.current == false || !canNotify) {
                cancel(token)
                iterator.remove()
                continue
            }
            val itemBackground = background && item.target.sessionKey !in visibleSessionKeys
            if (itemBackground && !isStillPosted(token)) {
                if (!republishSilent(token, item)) iterator.remove()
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
