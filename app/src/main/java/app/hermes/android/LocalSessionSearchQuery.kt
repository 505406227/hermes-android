package app.hermes.android

internal data class SessionSearchSourceRow(
    val owner: String,
    val storedId: String,
    val key: String,
)

internal data class LocalSessionSearchHit(
    val entry: DirectorySession,
    val snippet: String?,
    val messageId: Long?,
    internal val source: SessionSearchSourceRow? = null,
)

private data class BodyMatch(
    val entry: DirectorySession,
    val key: String,
    val serverId: Long?,
    val term: String,
    val position: Int,
)

private class SearchCandidate(
    val newest: DirectorySession,
    val titleTerms: Set<String>,
    var body: BodyMatch? = null,
)

internal fun SessionSearchDb.findSessionHits(
    owner: String,
    terms: List<String>,
    checkActive: () -> Unit,
): List<LocalSessionSearchHit> {
    val entries = searchEntries()
    val physical = entries.associateBy { it.storedSessionId }
    val candidates =
        entries
            .distinctBy { it.lineageRootId }
            .associate { entry ->
                val title = foldSessionSearchText(entry.title)
                entry.lineageRootId to SearchCandidate(entry, terms.filterTo(mutableSetOf(), title::contains))
            }.toMutableMap()
    for (term in terms.sortedWith(compareByDescending<String> { it.length }.thenBy { it })) {
        checkActive()
        if (candidates.isEmpty()) break
        val missing = candidates.filterValues { term !in it.titleTerms }.keys.toMutableSet()
        if (missing.isEmpty()) continue
        rawQuery(
            """SELECT stored_id,body_key,server_id,instr(folded,?) FROM bodies WHERE instr(folded,?)>0
                ORDER BY (server_id IS NULL),sent_at DESC,server_id DESC,stored_id,body_key""",
            arrayOf(term, term),
        ).use { rows ->
            while (missing.isNotEmpty() && rows.moveToNext()) {
                checkActive()
                val entry = physical[rows.getString(0)] ?: continue
                if (!missing.remove(entry.lineageRootId)) continue
                val candidate = candidates.getValue(entry.lineageRootId)
                if (candidate.body == null) {
                    candidate.body =
                        BodyMatch(entry, rows.getString(1), if (rows.isNull(2)) null else rows.getLong(2), term, rows.getInt(3))
                }
            }
        }
        missing.forEach(candidates::remove)
    }
    return candidates.values
        .sortedWith(
            compareByDescending<SearchCandidate> {
                it.titleTerms.size
            }.thenByDescending { it.newest.lastActiveAt },
        ).map {
            checkActive()
            val body = it.body
            if (body == null) {
                LocalSessionSearchHit(it.newest, null, null)
            } else {
                val entry = body.entry.copy(title = it.newest.title)
                val source = SessionSearchSourceRow(owner, entry.storedSessionId, body.key)
                LocalSessionSearchHit(entry, excerpt(source, body), body.serverId, source)
            }
        }
}

private fun SessionSearchDb.excerpt(
    source: SessionSearchSourceRow,
    match: BodyMatch,
): String? {
    val start = (match.position - 64).coerceAtLeast(1)
    rawQuery(
        "SELECT substr(body,?,192),length(body) FROM bodies WHERE stored_id=? AND body_key=?",
        arrayOf(start.toString(), source.storedId, source.key),
    ).use {
        if (!it.moveToFirst()) return null
        val sample = it.getString(0)
        if (match.term in
            foldSessionSearchText(sample)
        ) {
            return sessionSearchSnippet(sample, match.term, start > 1, start + 191 < it.getInt(1))
        }
    }
    // Compatibility folding can shift the original text farther than the initial sample.
    return readSearchMessage(source.storedId, source.key, resolvePreviewAttachments = false)?.plainText?.let {
        sessionSearchSnippet(it, match.term)
    }
}

private val activePreviewAttachmentLookups =
    object : ThreadLocal<MutableSet<String>>() {
        override fun initialValue(): MutableSet<String> = hashSetOf()
    }

private fun SessionSearchDb.lookupPreviewUserMessage(
    storedId: String,
    serverId: Long,
): SessionMessage? {
    val active = activePreviewAttachmentLookups.get() ?: return null
    if (!active.add(storedId)) return null
    return try {
        readTranscriptPreview(storedId)?.messages?.lastOrNull { it.role == "user" && it.serverId == serverId }
    } finally {
        active.remove(storedId)
        if (active.isEmpty()) activePreviewAttachmentLookups.remove()
    }
}

/** Read large replies in code-point windows so an individual row fits the Android cursor window. */
internal fun SessionSearchDb.readSearchMessage(source: SessionSearchSourceRow): ChatMsg? = readSearchMessage(source.storedId, source.key)

internal fun SessionSearchDb.readSearchMessage(
    storedId: String,
    key: String,
    resolvePreviewAttachments: Boolean = true,
): ChatMsg? {
    val chunk = 16_384
    val identity = arrayOf(storedId, key)
    return rawQuery(
        "SELECT role,server_id,sent_at,length(body),substr(body,1,$chunk) FROM bodies WHERE stored_id=? AND body_key=?",
        identity,
    ).use { first ->
        if (!first.moveToFirst() || first.getString(0) !in setOf("user", "assistant")) return null
        val role = first.getString(0)
        val serverId = if (first.isNull(1)) null else first.getLong(1)
        val sentAt = first.getLong(2)
        val text =
            buildString {
                append(first.getString(4))
                for (offset in chunk + 1..first.getInt(3) step chunk) {
                    rawQuery(
                        "SELECT substr(body,?,$chunk) FROM bodies WHERE stored_id=? AND body_key=?",
                        arrayOf(offset.toString(), *identity),
                    ).use {
                        if (!it.moveToFirst()) return null
                        append(it.getString(0))
                    }
                }
            }
        val attachmentNames: List<String>
        val attachmentIds: List<String>
        val hasHiddenOriginalAttachments: Boolean
        if (role == "user") {
            val previewMatch =
                if (resolvePreviewAttachments && serverId != null && serverId > 0L) {
                    lookupPreviewUserMessage(storedId, serverId)
                } else {
                    null
                }
            if (previewMatch != null) {
                attachmentNames = previewMatch.attachmentNames
                attachmentIds = previewMatch.attachmentIds
                hasHiddenOriginalAttachments = previewMatch.hasHiddenOriginalAttachments
            } else {
                attachmentNames = emptyList()
                attachmentIds = emptyList()
                hasHiddenOriginalAttachments = true
            }
        } else {
            attachmentNames = emptyList()
            attachmentIds = emptyList()
            hasHiddenOriginalAttachments = false
        }
        ChatMsg(
            role = role,
            parts = listOf(Part.Text(text)),
            serverId = serverId,
            sentAt = sentAt,
            attachmentNames = attachmentNames,
            attachmentIds = attachmentIds,
            hasHiddenOriginalAttachments = hasHiddenOriginalAttachments,
        )
    }
}
