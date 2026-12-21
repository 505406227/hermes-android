package app.hermes.android

/** One instance per authorized sync, across all its pages. Only an already
 * verified physical row can be offered. Equality of connector envelopes is
 * supporting evidence, never an identifier for an entire conversation. */
internal class RelayResultOrder {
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
            return answers.filterValues { it.at.toLong() == second }.keys.toList()
        }
        val subjects = answers.keys.associateWith { resultSubject(event.session, it) }
        hint.subject?.let { known -> return subjects.filterValues { it == known }.keys.toList() }
        if (hint.closed) return emptyList()
        val peers =
            bySession.getValue(event.session).filter {
                it.event.kind == event.kind && it !== hint &&
                    it.event.created in event.created - RELAY_HISTORY_SECONDS..event.created + RELAY_HISTORY_SECONDS
            }
        val occupied = subjects.mapValues { owners[it.value] }
        // A partially visible transcript must not assign an older physical
        // row to a later distinct hook while the newest answer is missing.
        val batch = peers.filter { it.event.created == event.created && it.subject == null && !it.closed && !it.postponed }
        if (batch.any { it.event.sequence > event.sequence }) return emptyList()
        val required = batch.mapTo(mutableSetOf(hint.alias)) { it.alias }.size
        val available = occupied.values.takeWhile { it == null || it.event.sequence > event.sequence }.count { it == null }
        if (available < required) return emptyList()
        var pendingNewer = occupied.values.count { it != null && it.event.sequence > event.sequence }
        for ((stamp, candidate) in answers) {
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
                val previous = peer.subject ?: continue
                val other = subjects.entries.singleOrNull { it.value == previous }?.key
                if (other != null && !candidate.sameAnswer(answers.getValue(other))) return emptyList()
                if (other == null && peer.event.sequence < event.sequence) return emptyList()
            }
            // Multiple freshly sealed copies of one hook can precede the
            // first poll. Without distinct equal physical rows, keep the
            // earlier hint and leave this extra envelope unconsumed.
            val earlier = equivalent.count { it.event.sequence < event.sequence && it.subject == null && !it.closed }
            if (earlier > 0) {
                val copies = answers.count { (id, row) -> occupied[id] == null && candidate.sameAnswer(row) }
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
