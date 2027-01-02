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

private fun PrivatePromptNotice.isReattaching(revs: Map<String, Long>) = revs[target.sessionKey] == accessRevision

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

internal fun freshPrivatePromptKeys(
    sessions: Collection<SessionState>,
    allowed: (String?) -> Boolean,
    denied: (String?, String?) -> Boolean,
    hasRead: (String) -> Boolean = { false },
    observedSinceSeq: Long,
): Set<String> =
    buildSet {
        for (session in sessions) {
            val turn = session.pendingInboxTurn(denied, allowed) ?: continue
            if (session.blocksPromptResponses(turn)) continue
            val profile = session.botProfile?.takeIf(nativeProfileName::matches) ?: continue
            val id = session.sessionId?.takeIf(String::isNotBlank) ?: continue
            if (session.placeholderSid || isExternalChannelSource(session.sourceChannel)) continue
            for (request in session.messageRequests()) {
                if (hasRead(request.key)) continue
                val arrivalSeq = turn.livePromptArrivals[request.section] ?: continue
                if (arrivalSeq > observedSinceSeq) add(request.key)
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
    private val foregroundReplayedTokens = linkedMapOf<String, PrivatePromptNotice>()
    private val replayedTokenAliases = linkedMapOf<String, String>()
    private val baselineOrHandledKeys = linkedSetOf<String>()
    private val unreadForegroundPending = linkedMapOf<String, PrivatePromptNotice>()

    data class TapSnapshot(
        val notice: PrivatePromptNotice,
        val clearGeneration: Long,
        val notifyRevokeGeneration: Long,
    )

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

    fun captureTap(token: String): TapSnapshot? =
        synchronized(lock) {
            val notice = posted[token] ?: return null
            TapSnapshot(notice, clearGeneration, notifyRevokeGeneration)
        }

    fun hasPostedMatchingReattach(revisions: Map<String, Long>): Boolean =
        if (revisions.isEmpty()) {
            false
        } else {
            synchronized(lock) { posted.values.any { it.isReattaching(revisions) } }
        }

    fun markDismissed(token: String) {
        synchronized(lock) {
            posted.remove(token)
            foregroundReplayedTokens.remove(token)
            replayedTokenAliases.remove(token)
            replayedTokenAliases.entries.removeAll { it.value == token }
        }
    }

    private fun <V> MutableMap<String, V>.putBounded(
        key: String,
        value: V,
        limit: Int = 128,
    ) {
        this[key] = value
        while (size > limit) {
            val oldest = keys.firstOrNull() ?: break
            remove(oldest)
        }
    }

    fun refresh(
        now: Set<PrivatePromptNotice>,
        background: Boolean,
        visibleSessionKeys: Set<String> = emptySet(),
        canNotify: Boolean = true,
        snapshotReady: Boolean = true,
        reattachingSessionRevisions: Map<String, Long> = emptyMap(),
        freshRequestKeys: Set<String> = emptySet(),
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
            if (!canNotify) {
                notifyRevokeGeneration++
                foregroundReplayedTokens.clear()
                replayedTokenAliases.clear()
            }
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
                foregroundReplayedTokens.entries.removeAll { (_, item) ->
                    item.route?.current == false || now.none { item.sameRecreateIdentity(it) }
                }
                replayedTokenAliases.entries.removeAll { (_, newToken) -> newToken !in posted }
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
                    for (item in now) {
                        val key = item.requestKey
                        if (key !in freshRequestKeys) {
                            baselineOrHandledKeys.add(key)
                            continue
                        }
                        val itemBackground = background && item.target.sessionKey !in visibleSessionKeys
                        if (!itemBackground) {
                            unreadForegroundPending[key] = item
                        } else {
                            baselineOrHandledKeys.add(key)
                            if (canNotify) toPublish.add(UUID.randomUUID().toString() to item)
                        }
                    }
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
        val toSilentReplace = mutableListOf<Triple<String, String, PrivatePromptNotice>>()
        val cancelFn: (String) -> Unit
        val gen: Long
        val revokeGen: Long
        val prevObserved: Set<PrivatePromptNotice>?
        synchronized(lock) {
            cancelFn = cancel
            gen = clearGeneration
            if (!canNotify) {
                notifyRevokeGeneration++
                foregroundReplayedTokens.clear()
                replayedTokenAliases.clear()
            }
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
                        val newToken = UUID.randomUUID().toString()
                        replayedTokenAliases.putBounded(token, newToken)
                        toSilentReplace.add(Triple(token, newToken, replayed))
                    } else {
                        foregroundReplayedTokens.putBounded(token, replayed)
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
                    if (clearGeneration == gen && posted[token] === item) {
                        posted.remove(token)
                        replayedTokenAliases.entries.removeAll { it.value == token }
                    }
                }
                cancelFn(token)
            }
        }
        for ((oldToken, newToken, replayed) in toSilentReplace) {
            val validBefore =
                synchronized(lock) {
                    clearGeneration == gen &&
                        notifyRevokeGeneration == revokeGen &&
                        replayedTokenAliases[oldToken] == newToken &&
                        replayed.route?.current != false &&
                        (observed === prevObserved || replayed in (observed ?: emptySet()))
                }
            if (!validBefore) {
                synchronized(lock) { replayedTokenAliases.entries.removeAll { it.value == newToken } }
                continue
            }
            if (!republishSilent(newToken, replayed)) {
                synchronized(lock) { replayedTokenAliases.entries.removeAll { it.value == newToken } }
                cancelFn(newToken)
                continue
            }
            val keep =
                synchronized(lock) {
                    val currentObserved = observed
                    val stillValid =
                        clearGeneration == gen &&
                            notifyRevokeGeneration == revokeGen &&
                            replayedTokenAliases[oldToken] == newToken &&
                            replayed.route?.current != false &&
                            (currentObserved === prevObserved || replayed in (currentObserved ?: emptySet()))
                    if (stillValid) {
                        posted[newToken] = replayed
                    } else {
                        replayedTokenAliases.entries.removeAll { it.value == newToken }
                    }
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
            foregroundReplayedTokens.remove(token)
            replayedTokenAliases.remove(token)
            replayedTokenAliases.entries.removeAll { it.value == token }
            item = posted.remove(token)
        }
        if (item == null) return null
        cancelFn(token)
        return item.takeIf { it in now }
    }

    fun takeMatching(
        token: String,
        tap: TapSnapshot,
        now: Set<PrivatePromptNotice>,
    ): PrivatePromptNotice? {
        val cancelFn: (String) -> Unit
        val tokenToCancel: String?
        val matched: PrivatePromptNotice?
        synchronized(lock) {
            if (clearGeneration != tap.clearGeneration ||
                notifyRevokeGeneration != tap.notifyRevokeGeneration
            ) {
                return null
            }
            cancelFn = cancel
            val fgReplay = foregroundReplayedTokens.remove(token)
            val alias = replayedTokenAliases.remove(token)
            val direct = posted.remove(token)
            if (direct != null) {
                replayedTokenAliases.entries.removeAll { it.value == token }
                tokenToCancel = token
                matched =
                    if (direct.route?.current == false) {
                        null
                    } else {
                        direct.takeIf { it in now }
                            ?: now.firstOrNull { direct.sameRecreateIdentity(it) && it.route?.current != false }
                    }
            } else if (alias != null) {
                val swapped = posted.remove(alias)
                replayedTokenAliases.entries.removeAll { it.value == alias }
                tokenToCancel = if (swapped != null) alias else null
                matched =
                    if (swapped != null && swapped.route?.current != false) {
                        swapped.takeIf { it in now }
                            ?: now.firstOrNull { swapped.sameRecreateIdentity(it) && it.route?.current != false }
                    } else {
                        null
                    }
            } else if (fgReplay != null && fgReplay.route?.current != false) {
                tokenToCancel = null
                matched =
                    now.firstOrNull { candidate ->
                        fgReplay.sameRecreateIdentity(candidate) && candidate.route?.current != false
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
            foregroundReplayedTokens.clear()
            replayedTokenAliases.clear()
            baselineOrHandledKeys.clear()
            unreadForegroundPending.clear()
            observed = null
        }
        tokens.forEach(cancelFn)
    }
}
