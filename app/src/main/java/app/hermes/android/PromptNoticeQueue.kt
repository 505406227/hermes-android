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

internal fun PrivatePromptNotice.sameRecreateIdentity(other: PrivatePromptNotice): Boolean =
    profile == other.profile &&
        sessionId == other.sessionId &&
        target.sessionKey == other.target.sessionKey &&
        target.section == other.target.section &&
        requestKey == other.requestKey &&
        accessRevision == other.accessRevision

private fun PrivatePromptNotice.isReattaching(revisions: Map<String, Long>): Boolean =
    revisions[target.sessionKey] == accessRevision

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
    private val lock = Any()
    private var clearGeneration = 0L
    private var notifyRevokeGeneration = 0L
    private var observed: Set<PrivatePromptNotice>? = null
    private val posted = mutableMapOf<String, PrivatePromptNotice>()
    private val baselineOrHandledKeys = linkedSetOf<String>()
    private val unreadForegroundPending = linkedMapOf<String, PrivatePromptNotice>()

    fun rebind(
        publish: (String, PrivatePromptNotice) -> Boolean,
        cancel: (String) -> Unit,
    ) {
        synchronized(lock) {
            this.publish = publish
            this.cancel = cancel
        }
    }

    fun hasPosted(token: String): Boolean = synchronized(lock) { token in posted }

    fun snapshotNotice(token: String): PrivatePromptNotice? = synchronized(lock) { posted[token] }

    fun currentClearGeneration(): Long = synchronized(lock) { clearGeneration }

    fun hasPostedMatchingReattach(revisions: Map<String, Long>): Boolean =
        if (revisions.isEmpty()) {
            false
        } else {
            synchronized(lock) { posted.values.any { it.isReattaching(revisions) } }
        }

    fun markDismissed(token: String) {
        synchronized(lock) { posted.remove(token) }
    }

    fun refresh(
        now: Set<PrivatePromptNotice>,
        background: Boolean,
        visibleSessionKeys: Set<String> = emptySet(),
        canNotify: Boolean = true,
        snapshotReady: Boolean = true,
        reattachingSessionRevisions: Map<String, Long> = emptyMap(),
    ) {
        val toCancel = mutableListOf<String>()
        val toPublish = mutableListOf<Pair<String, PrivatePromptNotice>>()
        val publishFn: (String, PrivatePromptNotice) -> Boolean
        val cancelFn: (String) -> Unit
        val gen: Long
        val revokeGen: Long
        synchronized(lock) {
            publishFn = publish
            cancelFn = cancel
            gen = clearGeneration
            if (!canNotify) notifyRevokeGeneration++
            revokeGen = notifyRevokeGeneration
            if (!snapshotReady) {
                posted.entries.removeAll { (token, target) ->
                    (target.route?.current == false || !canNotify).also { if (it) toCancel.add(token) }
                }
            } else {
                val previous = observed
                observed = now
                posted.entries.removeAll { (token, target) ->
                    val shouldCancel =
                        target.route?.current == false ||
                            !canNotify ||
                            (target !in now && !target.isReattaching(reattachingSessionRevisions))
                    shouldCancel.also { if (it) toCancel.add(token) }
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
                // Baseline snapshots never notify. New unread same-turn prompts seen in foreground
                // or inside an open bubble wait in unreadForegroundPending and notify at most once
                // on transition to background without that bubble visible (while canNotify is true).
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
                                if (canNotify) toPublish.add(UUID.randomUUID().toString() to item)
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
                            if (canNotify) toPublish.add(UUID.randomUUID().toString() to item)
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
        }
        for (token in toCancel) cancelFn(token)
        for ((token, item) in toPublish) {
            if (!publishFn(token, item)) {
                cancelFn(token)
                continue
            }
            val keep =
                synchronized(lock) {
                    val active =
                        clearGeneration == gen &&
                            notifyRevokeGeneration == revokeGen &&
                            item in (observed ?: emptySet()) &&
                            item.route?.current != false
                    if (active) posted[token] = item
                    active
                }
            if (!keep) cancelFn(token)
        }
    }

    /** Returns true when any active notification check returned null (unknown) and should be retried. */
    fun restoreMissingVisible(
        now: Set<PrivatePromptNotice>,
        background: Boolean,
        visibleSessionKeys: Set<String> = emptySet(),
        canNotify: Boolean = true,
        snapshotReady: Boolean = true,
        reattachingSessionRevisions: Map<String, Long> = emptyMap(),
        isStillPosted: (String) -> Boolean?,
        republishSilent: (String, PrivatePromptNotice) -> Boolean,
    ): Boolean {
        val toCancel = mutableListOf<String>()
        val missingCheck = mutableListOf<Pair<String, PrivatePromptNotice>>()
        val toSilentReplace = mutableListOf<Pair<String, PrivatePromptNotice>>()
        val cancelFn: (String) -> Unit
        val gen: Long
        val revokeGen: Long
        val prevObserved: Set<PrivatePromptNotice>?
        synchronized(lock) {
            cancelFn = cancel
            gen = clearGeneration
            if (!canNotify) notifyRevokeGeneration++
            revokeGen = notifyRevokeGeneration
            prevObserved = observed
            val iterator = posted.entries.iterator()
            while (iterator.hasNext()) {
                val (token, item) = iterator.next()
                if (item.route?.current == false || !canNotify) {
                    toCancel.add(token)
                    iterator.remove()
                    continue
                }
                if (!snapshotReady) continue
                if (item in now) {
                    val itemBackground = background && item.target.sessionKey !in visibleSessionKeys
                    if (itemBackground) missingCheck.add(token to item)
                    continue
                }
                if (item.isReattaching(reattachingSessionRevisions)) continue
                val replayed =
                    now.firstOrNull { candidate ->
                        item.sameRecreateIdentity(candidate) && candidate.route?.current != false
                    }
                iterator.remove()
                toCancel.add(token)
                if (replayed != null) {
                    val itemBackground = background && replayed.target.sessionKey !in visibleSessionKeys
                    if (itemBackground) {
                        toSilentReplace.add(UUID.randomUUID().toString() to replayed)
                    }
                }
            }
        }
        for (token in toCancel) cancelFn(token)
        var hasUnchecked = false
        for ((token, item) in missingCheck) {
            val validBeforeProbe =
                synchronized(lock) {
                    clearGeneration == gen &&
                        notifyRevokeGeneration == revokeGen &&
                        posted[token] === item &&
                        item.route?.current != false
                }
            if (!validBeforeProbe) continue
            val postedState = isStillPosted(token)
            if (postedState == null) {
                hasUnchecked = true
                continue
            }
            if (postedState) continue
            val validBeforeRepublish =
                synchronized(lock) {
                    clearGeneration == gen &&
                        notifyRevokeGeneration == revokeGen &&
                        posted[token] === item &&
                        item.route?.current != false
                }
            if (!validBeforeRepublish) continue
            val republished = republishSilent(token, item)
            val keepAfter =
                republished &&
                    synchronized(lock) {
                        clearGeneration == gen &&
                            notifyRevokeGeneration == revokeGen &&
                            posted[token] === item &&
                            item.route?.current != false
                    }
            if (!keepAfter) {
                synchronized(lock) {
                    if (clearGeneration == gen && posted[token] === item) posted.remove(token)
                }
                cancelFn(token)
            }
        }
        for ((newToken, replayed) in toSilentReplace) {
            val validBefore =
                synchronized(lock) {
                    clearGeneration == gen &&
                        notifyRevokeGeneration == revokeGen &&
                        replayed.route?.current != false &&
                        (observed === prevObserved || replayed in (observed ?: emptySet()))
                }
            if (!validBefore) continue
            if (!republishSilent(newToken, replayed)) {
                cancelFn(newToken)
                continue
            }
            val keep =
                synchronized(lock) {
                    val currentObserved = observed
                    val stillValid =
                        clearGeneration == gen &&
                            notifyRevokeGeneration == revokeGen &&
                            replayed.route?.current != false &&
                            (currentObserved === prevObserved || replayed in (currentObserved ?: emptySet()))
                    if (stillValid) posted[newToken] = replayed
                    stillValid
                }
            if (!keep) cancelFn(newToken)
        }
        return hasUnchecked
    }

    fun take(
        token: String,
        now: Set<PrivatePromptNotice>,
    ): PrivatePromptNotice? {
        val cancelFn: (String) -> Unit
        val item: PrivatePromptNotice?
        synchronized(lock) {
            cancelFn = cancel
            item = posted.remove(token)
        }
        if (item == null) return null
        cancelFn(token)
        return item.takeIf { it in now }
    }

    fun takeMatching(
        token: String,
        expected: PrivatePromptNotice?,
        expectedClearGeneration: Long,
        now: Set<PrivatePromptNotice>,
    ): PrivatePromptNotice? {
        val cancelFn: (String) -> Unit
        val tokenToCancel: String?
        val matched: PrivatePromptNotice?
        synchronized(lock) {
            if (clearGeneration != expectedClearGeneration) return null
            cancelFn = cancel
            val direct = posted.remove(token)
            if (direct != null) {
                tokenToCancel = token
                matched = direct.takeIf { it in now }
            } else if (expected != null && expected.route?.current != false) {
                val swapped =
                    posted.entries.firstOrNull { (_, item) ->
                        expected.sameRecreateIdentity(item) && item.route?.current != false
                    }
                if (swapped != null) {
                    tokenToCancel = swapped.key
                    posted.remove(swapped.key)
                    matched = swapped.value.takeIf { it in now }
                } else {
                    tokenToCancel = null
                    matched =
                        now.firstOrNull { candidate ->
                            expected.sameRecreateIdentity(candidate) && candidate.route?.current != false
                        }
                }
            } else {
                tokenToCancel = null
                matched = null
            }
        }
        if (tokenToCancel != null) cancelFn(tokenToCancel)
        return matched
    }

    fun clear() {
        val cancelFn: (String) -> Unit
        val tokens: List<String>
        synchronized(lock) {
            clearGeneration++
            cancelFn = cancel
            tokens = posted.keys.toList()
            posted.clear()
            baselineOrHandledKeys.clear()
            unreadForegroundPending.clear()
            observed = null
        }
        tokens.forEach(cancelFn)
    }
}
