package app.hermes.android

import kotlinx.coroutines.delay

/** A single serial connector can be between two POSTs while Android reads
 * the first hint. For a live, unbound result allow the queue to settle once,
 * then replace the full paged view before making any irreversible decision.
 * Old backlog, queued receipts and prompt-only syncs have no such delay. */
internal suspend fun settledRelayPages(
    first: RelayPage,
    fetch: suspend (Long) -> RelayPage,
): List<RelayPage> {
    suspend fun pages(start: RelayPage): List<RelayPage> {
        val result = mutableListOf(start)
        while (result.last().after != 0L) {
            val cursor = result.last().after
            val next = fetch(cursor)
            require(next.after == 0L || next.after > cursor)
            result.add(next)
        }
        return result
    }
    val initial = pages(first)
    val incoming =
        initial.any { page ->
            page.associations.any { (event, registration) ->
                registration.binding == null &&
                    page.events[event] == RelayDisposition.Ready &&
                    page.serverTime - event.created in 0L..1L
            }
        }
    if (!incoming) return initial
    delay(2000L)
    return pages(fetch(0L))
}

/** One instance per authorized sync, across all its pages. Only an already
 * verified physical row can be offered. Equality of connector envelopes is
 * supporting evidence, never an identifier for an entire conversation. */
internal class RelayResultOrder(
    private val registeredAt: Double = 0.0,
) {
    var incomplete = false
        private set

    private class Hint(
        val event: RelayEvent,
        val alias: String,
        var subject: String?,
        val closed: Boolean,
    ) {
        var postponed = false
    }

    private val byEvent = mutableMapOf<RelayEvent, Hint>()
    private val bySession = mutableMapOf<String, MutableList<Hint>>()
    private val owners = mutableMapOf<String, Hint>()
    private val snapshots = linkedMapOf<String, Pair<Long, List<RelayRow>>>()

    /** A split history response must never serve as an independent view of
     * the same queue. Keep only physical ids, times and ephemeral equality
     * checks in this authorized poll. No transcript text leaves the reader. */
    suspend fun answers(
        event: RelayEvent,
        load: suspend (RelayEvent) -> List<RelayRow>,
    ): List<RelayRow> {
        val previous = snapshots[event.session]
        if (previous != null && previous.first <= event.created) return event.answerHistory(previous.second)
        val earliest =
            bySession[event.session]
                .orEmpty()
                .map { it.event }
                .filter { it.created in event.created - RELAY_HISTORY_SECONDS..event.created }
                .minByOrNull { it.created } ?: event
        val rows = load(earliest)
        if (snapshots.size >= 8) snapshots.remove(snapshots.keys.first())
        snapshots[event.session] = earliest.created to rows
        return event.answerHistory(rows)
    }

    fun add(page: RelayPage) {
        for ((event, association) in page.associations) {
            val closed = page.events.getValue(event) == RelayDisposition.Read
            val hint = Hint(event, association.alias, association.binding, closed)
            require(byEvent.put(event, hint) == null)
            bySession.getOrPut(event.session) { mutableListOf() }.add(hint)
            association.binding?.let { require(owners.put(it, hint) == null) }
        }
    }

    fun assigned(
        event: RelayEvent,
        stamp: String,
    ) {
        val hint = byEvent[event] ?: return
        val key = resultSubject(event.session, stamp)
        check(hint.subject == null || hint.subject == key)
        check(owners[key] == null || owners[key] === hint)
        hint.subject = key
        owners[key] = hint
    }

    /** The server rejects a new binding if another result arrived after
     * this authorized snapshot. No extra data for legacy ledgers or prompts. */
    fun through(event: RelayEvent): Long? {
        val hint = byEvent[event] ?: return null
        if (hint.subject != null) return null
        return bySession.getValue(event.session).filter { it.event.kind == event.kind }.maxOf { it.event.sequence }
    }

    /** Called newest-first. Crossing a previously assigned row is only
     * valid if its owner is a later hint in the same ordered delivery queue.
     * A reseal arriving after a read must not walk back into older history. */
    fun candidates(
        item: RelayItem,
        answers: Map<String, RelayRow>,
    ): List<String> {
        val event = item.event
        if (answers.isEmpty()) return emptyList()
        item.stamp?.let { return listOf(it).filter(answers::containsKey) }
        val hint = byEvent[event]
        if (hint == null) {
            // Legacy relay: no proof about other deliveries. Keep the
            // original nearest-second behavior, never widen its search.
            val second = answers.values.first().at.toLong()
            return answers.filterValues { it.at >= registeredAt && it.at.toLong() == second }.keys.toList()
        }
        val subjects = answers.keys.associateWith { resultSubject(event.session, it) }
        hint.subject?.let { known -> return subjects.filterValues { it == known }.keys.toList() }
        if (hint.closed) return emptyList()
        val peers =
            bySession.getValue(event.session).filter {
                it.event.kind == event.kind && it !== hint &&
                    it.event.created in event.created - RELAY_HISTORY_SECONDS..event.created + RELAY_HISTORY_SECONDS
            }
        val eligible = answers.filterValues { it.at >= registeredAt }
        val occupied = eligible.keys.associateWith { owners[subjects.getValue(it)] }
        val free =
            occupied.keys
                .takeWhile { (occupied[it]?.event?.sequence ?: Long.MAX_VALUE) > event.sequence }
                .filter { occupied[it] == null }
        if (free.isEmpty()) return emptyList()
        // Count the still-unresolved signals which can refer to these rows,
        // even across receipt seconds. A late partial page must not cause a
        // read of the only visible row on behalf of a different result.
        val unresolved =
            peers.filter { peer ->
                peer.subject == null && !peer.closed &&
                    free.any { eligible.getValue(it).at < peer.event.created + 1 }
            }
        // The Dashboard can already contain several completed turns when
        // the worker is still posting the first one. An interval or the
        // nearest row cannot establish which turn that one alert is for.
        if (free.size > unresolved.size + 1) {
            incomplete = true
            return emptyList()
        }
        val waiting = unresolved.filterNot { it.postponed }
        val previous = peers.filter { it.subject != null && it.event.sequence < event.sequence }.mapTo(mutableSetOf()) { it.alias }
        val distinct = (waiting + hint).mapTo(mutableSetOf()) { it.alias } - previous
        if (free.size < distinct.size) {
            incomplete = true
            return emptyList()
        }
        // A fresh signal has priority over a possible re-seal of a known
        // row. The displaced signal stays unconsumed on both devices.
        val repeated = hint.alias in previous || waiting.any { it.alias == hint.alias && it.event.sequence < event.sequence }
        if (repeated && free.size == distinct.size) {
            hint.postponed = true
            return emptyList()
        }
        if (waiting.any { it.event.sequence > event.sequence }) return emptyList()
        var pendingNewer = occupied.values.count { it != null && it.event.sequence > event.sequence }
        for ((stamp, candidate) in eligible) {
            val owner = occupied[stamp]
            if (owner != null) {
                if (owner.event.kind != event.kind || owner.event.sequence < event.sequence) return emptyList()
                pendingNewer--
                continue
            }
            // Never reverse an existing binding when a previously missing
            // row appears ahead of an already committed newer result.
            if (pendingNewer != 0) return emptyList()
            val equivalent = peers.filter { it.alias == hint.alias }
            for (peer in equivalent) {
                val binding = peer.subject ?: continue
                val other = subjects.entries.singleOrNull { it.value == binding }?.key?.let(answers::getValue)
                // The connector strips formatting and truncates its preview.
                // An independently stored new answer after the prior signal
                // is a separate result even if their previews are identical.
                val earlier = peer.event.sequence < event.sequence
                if (earlier && candidate.at >= peer.event.created + 1 && other == null) continue
                if (!earlier && (other == null || other.at >= event.created + 1)) continue
                if (other == null || !candidate.sameAnswer(other)) return emptyList()
            }
            // Multiple freshly sealed copies of one hook can precede the
            // first poll. Without distinct equal physical rows, keep the
            // earlier hint and leave this extra envelope unconsumed.
            val earlier =
                equivalent.count {
                    it.event.sequence < event.sequence && it.subject == null && !it.closed && candidate.at < it.event.created + 1
                }
            if (earlier > 0) {
                val copies = eligible.count { (id, row) -> occupied[id] == null && candidate.sameAnswer(row) }
                if (copies <= earlier) {
                    hint.postponed = true
                    return emptyList()
                }
            }
            return listOf(stamp)
        }
        return emptyList()
    }
}

/** The same domain separation as ledger.subject. The input stamp is
 * already scoped to the authorized installation, profile and physical row. */
internal fun resultSubject(
    session: String,
    stamp: String,
): String = phoneTextDigest("subject:result\u0000$session\u0000$stamp")
