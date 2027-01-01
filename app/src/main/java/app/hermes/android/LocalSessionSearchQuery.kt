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
    internal val role: String? = null,
)

internal fun LocalSessionSearchHit.isMessageHit(): Boolean = messageId != null || source != null || snippet != null

internal fun LocalSessionSearchHit.stableKey(): String {
    val profile = entry.sessionId.sessionProfile().orEmpty()
    return when {
        source != null -> "msg:$profile:${source.owner}:${source.storedId}:${source.key}"
        messageId != null -> "msg:$profile:${entry.storedSessionId}:server:$messageId"
        snippet != null -> "msg:$profile:${entry.storedSessionId}:snippet:${sessionSearchDigest(snippet)}"
        else -> "session:$profile:${entry.lineageRootId}:${entry.storedSessionId}"
    }
}

private class BodyMatch(
    val entry: DirectorySession,
    val source: SessionSearchSourceRow,
    val serverId: Long?,
    val sentAt: Long,
    val role: String?,
    val termPositions: MutableMap<String, Int> = linkedMapOf(),
)

/** Compressed history can share terms and titles. Independently linked branches cannot. */
internal fun DirectorySession.searchAnchor(children: Set<String>): String {
    val owner = storedSessionId.sessionProfile() ?: sessionId.sessionProfile()
    val root = if (lineageRootId.sessionProfile() == null) profileSessionKey(owner, lineageRootId) else lineageRootId
    return if (isRealFork(children) || root in children || lineageRootId.isBlank()) storedSessionId else root
}

internal fun DirectorySession.searchLineage(children: Set<String>): String =
    "${sessionId.sessionProfile().orEmpty()}\u0000${searchAnchor(children)}"

internal fun RemoteSessionSearchHit.searchAnchor(children: Set<String>): String {
    val physical = profileSessionKey(profile, sessionId)
    val root = profileSessionKey(profile, lineageRootId.ifBlank { sessionId })
    return if (physical in children || root in children) physical else root
}

internal fun LocalSessionSearchHit.physicalBranchAccessKeys(index: SessionIdentityIndex?): Set<String>? {
    val profile = entry.sessionId.sessionProfile() ?: return null
    if (source != null && source.storedId != entry.storedSessionId) return null
    if (entry.storedSessionId.isBlank()) return null
    val routed = index?.normalizedForRouting(entry) ?: entry
    val keys = entry.branchAccessKeys(routed, index?.forkChildKeys.orEmpty(), index?.forkParentsByChild.orEmpty())
    if (keys.isEmpty()) return null
    val valid =
        keys.all { key ->
            (key.sessionProfile() == null || key.sessionProfile() == profile) &&
                key.rawSessionId().let { it.isNotBlank() && it.sessionProfile() == null }
        }
    return keys.takeIf { valid }
}

internal fun LocalSessionSearchHit.canReadPhysicalHit(
    index: SessionIdentityIndex?,
    allowed: (String) -> Boolean,
): Boolean = physicalBranchAccessKeys(index)?.all { key -> allowed(key.rawSessionId()) } == true

internal fun SessionSearchDb.findSessionHits(
    owner: String,
    terms: List<String>,
    forkChildKeys: Set<String> = emptySet(),
    checkActive: () -> Unit,
): List<LocalSessionSearchHit> {
    if (terms.isEmpty()) return emptyList()
    val orderedTerms = terms.sortedWith(compareByDescending<String> { it.length }.thenBy { it })
    val allTerms = orderedTerms.toSet()
    val entries = searchEntries()
    if (entries.isEmpty()) return emptyList()
    val physical = entries.associateBy { it.storedSessionId }
    val titleTermsByStoredId = HashMap<String, Set<String>>(entries.size)
    val foldedTitlesByStoredId = HashMap<String, String>(entries.size)
    for (entry in entries) {
        val foldedTitle = foldSessionSearchText(entry.title)
        foldedTitlesByStoredId[entry.storedSessionId] = foldedTitle
        titleTermsByStoredId[entry.storedSessionId] = orderedTerms.filterTo(mutableSetOf(), foldedTitle::contains)
    }
    // Legacy indexes can predate the history projection. A short excerpt can start halfway
    // through a path. Inspect only candidate user rows with the full marker, once per search.
    // Cache both visible text and its folded form, plus per-session decoded preview user rows.
    val checkedBodies = mutableMapOf<SessionSearchSourceRow, Pair<String, String>>()
    val bodyHitsBySource = linkedMapOf<SessionSearchSourceRow, BodyMatch>()
    val hadPreviewCache = activePreviewCache.get() != null
    val previewCache = activePreviewCache.get() ?: HashMap<String, Map<Long, SessionMessage>>().also { activePreviewCache.set(it) }
    try {
        for (term in orderedTerms) {
            checkActive()
            rawQuery(
                """SELECT stored_id,body_key,server_id,instr(folded,?),
                    CASE WHEN role='user' AND server_id IS NOT NULL THEN instr(body,?) ELSE 0 END,
                    role,sent_at
                    FROM bodies WHERE instr(folded,?)>0""",
                arrayOf(term, STEER_IMAGE_PREFIX, term),
            ).use { rows ->
                while (rows.moveToNext()) {
                    checkActive()
                    val entry = physical[rows.getString(0)] ?: continue
                    val bodyKey = rows.getString(1)
                    val source = SessionSearchSourceRow(owner, entry.storedSessionId, bodyKey)
                    if (rows.getInt(4) > 0) {
                        val (_, foldedVisible) =
                            checkedBodies.getOrPut(source) {
                                val visible = readSearchMessage(source)?.plainText.orEmpty()
                                visible to foldSessionSearchText(visible)
                            }
                        if (term !in foldedVisible) continue
                    }
                    val match =
                        bodyHitsBySource.getOrPut(source) {
                            BodyMatch(
                                entry = entry,
                                source = source,
                                serverId = if (rows.isNull(2)) null else rows.getLong(2),
                                sentAt = if (rows.columnCount > 6 && !rows.isNull(6)) rows.getLong(6) else 0L,
                                role = if (rows.columnCount > 5 && !rows.isNull(5)) rows.getString(5).ifBlank { null } else null,
                            )
                        }
                    match.termPositions.putIfAbsent(term, rows.getInt(3))
                }
            }
        }
        val bodyHitsByStoredId = bodyHitsBySource.values.groupBy { it.entry.storedSessionId }
        val lineages = entries.groupBy { it.searchLineage(forkChildKeys) }

        data class MatchedLineage(
            val key: String,
            val entries: List<DirectorySession>,
            val bestTitleMatches: Int,
            val hasFullTitleMatch: Boolean,
            val newestActiveAt: Long,
            val entryCovered: Map<String, Set<String>>,
        )
        val matchedLineages =
            lineages.entries
                .mapNotNull { (lKey, groupEntries) ->
                    checkActive()
                    val entryCovered = mutableMapOf<String, Set<String>>()
                    val lineageCovered = mutableSetOf<String>()
                    var bestTitleMatches = 0
                    var hasFullTitleMatch = false
                    for (entry in groupEntries) {
                        val tMatches = titleTermsByStoredId[entry.storedSessionId].orEmpty()
                        if (tMatches.size > bestTitleMatches) bestTitleMatches = tMatches.size
                        if (tMatches.containsAll(allTerms)) hasFullTitleMatch = true
                        val covered = tMatches.toMutableSet()
                        bodyHitsByStoredId[entry.storedSessionId].orEmpty().forEach { covered.addAll(it.termPositions.keys) }
                        entryCovered[entry.storedSessionId] = covered
                        lineageCovered.addAll(covered)
                    }
                    if (!lineageCovered.containsAll(allTerms)) return@mapNotNull null
                    MatchedLineage(
                        key = lKey,
                        entries = groupEntries,
                        bestTitleMatches = bestTitleMatches,
                        hasFullTitleMatch = hasFullTitleMatch,
                        newestActiveAt = groupEntries.maxOfOrNull { it.lastActiveAt } ?: 0L,
                        entryCovered = entryCovered,
                    )
                }.sortedWith(
                    compareByDescending<MatchedLineage> { it.hasFullTitleMatch }
                        .thenByDescending { it.bestTitleMatches }
                        .thenByDescending { it.newestActiveAt }
                        .thenBy { it.key },
                )
        return buildList {
            for (lineage in matchedLineages) {
                checkActive()
                val seenTitles = mutableSetOf<String>()
                for (entry in lineage.entries) {
                    val tMatches = titleTermsByStoredId[entry.storedSessionId].orEmpty()
                    val foldedTitle = foldedTitlesByStoredId[entry.storedSessionId].orEmpty()
                    if (tMatches.containsAll(allTerms) && seenTitles.add(foldedTitle)) {
                        add(LocalSessionSearchHit(entry, null, null))
                    }
                }
                val fullEntries = lineage.entries.filter { lineage.entryCovered[it.storedSessionId]?.containsAll(allTerms) == true }
                val activeEntries = if (fullEntries.isNotEmpty()) fullEntries else lineage.entries
                val messageHits =
                    activeEntries
                        .flatMap { entry ->
                            val bodyHits = bodyHitsByStoredId[entry.storedSessionId].orEmpty()
                            if (bodyHits.isEmpty()) return@flatMap emptyList()
                            val tMatches = titleTermsByStoredId[entry.storedSessionId].orEmpty()
                            val remaining = orderedTerms.filterNot { it in tMatches }
                            val required = if (remaining.isEmpty()) orderedTerms else remaining
                            val exactRows = bodyHits.filter { hit -> required.all { it in hit.termPositions } }
                            val chosen = if (exactRows.isNotEmpty()) exactRows else bodyHits
                            chosen.map { Triple(entry, it, remaining) }
                        }.sortedWith(
                            compareByDescending<Triple<DirectorySession, BodyMatch, List<String>>> { (_, hit, _) ->
                                hit.termPositions.size
                            }.thenBy { (_, hit, _) -> hit.serverId == null }
                                .thenByDescending { (_, hit, _) -> hit.sentAt }
                                .thenByDescending { (_, hit, _) -> hit.serverId ?: Long.MIN_VALUE }
                                .thenBy { (_, hit, _) -> hit.source.storedId }
                                .thenBy { (_, hit, _) -> hit.source.key },
                        )
                for ((entry, match, remaining) in messageHits) {
                    checkActive()
                    val term =
                        remaining.firstOrNull { it in match.termPositions }
                            ?: orderedTerms.firstOrNull { it in match.termPositions }
                            ?: match.termPositions.keys.first()
                    val pos = match.termPositions[term] ?: 1
                    val snippet =
                        checkedBodies[match.source]?.let { (text, _) -> sessionSearchSnippet(text, term) }
                            ?: excerpt(match.source, pos, term)
                    add(LocalSessionSearchHit(entry, snippet, match.serverId, match.source, match.role))
                }
            }
        }
    } finally {
        if (!hadPreviewCache) {
            previewCache.clear()
            activePreviewCache.remove()
        }
    }
}

private fun SessionSearchDb.excerpt(
    source: SessionSearchSourceRow,
    position: Int,
    term: String,
): String? {
    val window = maxOf(192, term.length + 128).coerceAtMost(16_384)
    val start = (position - 64).coerceAtLeast(1)
    rawQuery(
        "SELECT substr(body,?,$window),length(body) FROM bodies WHERE stored_id=? AND body_key=?",
        arrayOf(start.toString(), source.storedId, source.key),
    ).use {
        if (!it.moveToFirst()) return null
        val sample = it.getString(0)
        if (term in
            foldSessionSearchText(sample)
        ) {
            return sessionSearchSnippet(sample, term, start > 1, start + window - 1 < it.getInt(1))
        }
    }
    // Compatibility folding can shift the original text farther than the initial sample.
    return readSearchMessage(source.storedId, source.key, resolvePreviewAttachments = false)?.plainText?.let {
        sessionSearchSnippet(it, term)
    }
}

private val activePreviewAttachmentLookups =
    object : ThreadLocal<MutableSet<String>>() {
        override fun initialValue(): MutableSet<String> = hashSetOf()
    }

private val activePreviewCache = ThreadLocal<MutableMap<String, Map<Long, SessionMessage>>>()

private fun SessionSearchDb.lookupPreviewUserMessage(
    storedId: String,
    serverId: Long,
): SessionMessage? {
    val active = activePreviewAttachmentLookups.get() ?: return null
    if (!active.add(storedId)) return null
    return try {
        val cache = activePreviewCache.get()
        val byServerId =
            if (cache != null) {
                cache.getOrPut(storedId) {
                    val messages = readTranscriptPreview(storedId)?.messages.orEmpty()
                    if (messages.isEmpty()) {
                        emptyMap()
                    } else {
                        HashMap<Long, SessionMessage>().apply {
                            for (msg in messages) {
                                if (msg.role == "user" && msg.serverId != null) {
                                    put(msg.serverId, msg)
                                }
                            }
                        }
                    }
                }
            } else {
                null
            }
        if (byServerId != null) {
            byServerId[serverId]
        } else {
            readTranscriptPreview(storedId)?.messages?.lastOrNull { it.role == "user" && it.serverId == serverId }
        }
    } finally {
        active.remove(storedId)
        if (active.isEmpty()) activePreviewAttachmentLookups.remove()
    }
}

/** Read large replies in code-point windows so an individual row fits the Android cursor window. */
internal fun SessionSearchDb.readSearchMessage(source: SessionSearchSourceRow): ChatMsg? = readSearchMessage(source.storedId, source.key)

/** An exact server annotation may outlive its cached preview. A known ordinary row always wins. */
internal fun visibleSteerSearchText(
    text: String,
    preview: SessionMessage?,
): String {
    if (preview != null && (preview.role != "user" || preview.displayKind != "steer")) return text
    if (!text.contains(STEER_IMAGE_PREFIX)) return text
    val body = storedInterjection(text) ?: text
    val projected = steerImageHistory(body, preview?.truncated == true) ?: return text
    return if (preview != null || projected.steerFilesDigest != null) projected.text else text
}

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
        val totalLength = first.getInt(3)
        val firstChunk = first.getString(4)
        val text =
            if (totalLength <= chunk) {
                firstChunk
            } else {
                buildString(totalLength.coerceAtMost(2 * 1024 * 1024)) {
                    append(firstChunk)
                    for (offset in chunk + 1..totalLength step chunk) {
                        rawQuery(
                            "SELECT substr(body,?,$chunk) FROM bodies WHERE stored_id=? AND body_key=?",
                            arrayOf(offset.toString(), *identity),
                        ).use {
                            if (!it.moveToFirst()) return null
                            append(it.getString(0))
                        }
                    }
                }
            }
        val attachmentNames: List<String>
        val attachmentIds: List<String>
        val hasHiddenOriginalAttachments: Boolean
        var visible = text
        if (role == "user") {
            val previewMatch =
                if (resolvePreviewAttachments && serverId != null && serverId > 0L) {
                    lookupPreviewUserMessage(storedId, serverId)
                } else {
                    null
                }
            if (serverId != null && resolvePreviewAttachments) visible = visibleSteerSearchText(text, previewMatch)
            if (previewMatch != null) {
                attachmentNames = previewMatch.attachmentNames
                attachmentIds = previewMatch.attachmentIds
                hasHiddenOriginalAttachments = previewMatch.hasHiddenOriginalAttachments || visible != text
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
            parts = listOf(Part.Text(visible)),
            serverId = serverId,
            sentAt = sentAt,
            attachmentNames = attachmentNames,
            attachmentIds = attachmentIds,
            hasHiddenOriginalAttachments = hasHiddenOriginalAttachments,
        )
    }
}
