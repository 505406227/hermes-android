package app.hermes.android

import android.content.Context
import android.database.sqlite.SQLiteException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.UUID

// Local-only drafts and delegation receipts are not rebuildable search text.
private const val SEARCHABLE_SERVER_ROWS =
    "server_id IS NOT NULL AND body_key = ('server:' || server_id) AND role IN ('user','assistant')"

internal enum class OfflinePart(
    val label: String,
    val description: String,
) {
    Transcripts("会话离线预览", "清理后，离线时可能只能看到会话标题。再次联网打开会话可以重新缓存。"),
    Photos("已发图片预览记录", "清理后，这个账号重新载入历史时将不再关联本机图片。保留手机相册、附件草稿和服务器消息。"),
    Search("本机搜索索引", "仅移除可重新获取的消息正文索引，未同步内容与目录保留。再次读取历史时逐步重建。"),
    Workspace("工作台离线预览", "清理后，工作台需要联网重新读取。已保留的成果、草稿和待发消息不受影响。"),
}

internal class OfflineContent(
    private val owner: String,
    private val revision: Long,
    val previews: Int,
    val bodies: Int,
) {
    fun current(
        user: String,
        version: Long,
    ): Boolean = owner == user && revision == version
}

internal class SessionSearchInvalidationEpochs {
    private val lock = Any()
    private var nextInvalidationSeq: Long = 0L
    private var globalInvalidationSeq: Long = 0L
    private var clearAllSeq: Long = 0L
    private var nextLocalSupersedeSeq: Long = 0L
    private val sessionInvalidationSeq = HashMap<String, Long>()
    private val sessionLocalSupersedeSeq = HashMap<String, Long>()
    private val profileRetainEvents = ArrayList<Pair<Long, Set<String>>>()
    private val previewWrittenSeq = HashMap<String, Long>()

    private fun profileRevocationEpochLocked(storedId: String): Long {
        val profile = storedId.sessionProfile() ?: return 0L
        return profileRetainEvents.lastOrNull { (_, allowed) -> profile !in allowed }?.first ?: 0L
    }

    fun epoch(storedId: String): Long =
        synchronized(lock) {
            maxOf(globalInvalidationSeq, profileRevocationEpochLocked(storedId), sessionInvalidationSeq[storedId] ?: 0L)
        }

    fun revocationEpoch(storedId: String): Long = synchronized(lock) { maxOf(clearAllSeq, profileRevocationEpochLocked(storedId)) }

    fun markPreviewWritten(storedId: String): Long {
        if (storedId.isBlank()) return 0L
        return synchronized(lock) {
            val seq = ++nextInvalidationSeq
            previewWrittenSeq[storedId] = seq
            seq
        }
    }

    fun markPreviewWrittenIfUnrevoked(
        storedId: String,
        expectedRevocationEpoch: Long,
    ): Boolean {
        if (storedId.isBlank()) return false
        return synchronized(lock) {
            val currentRevocation = maxOf(clearAllSeq, profileRevocationEpochLocked(storedId))
            if (currentRevocation != expectedRevocationEpoch) return false
            val seq = ++nextInvalidationSeq
            previewWrittenSeq[storedId] = seq
            true
        }
    }

    fun previewWrittenEpoch(storedId: String): Long = synchronized(lock) { previewWrittenSeq[storedId] ?: 0L }

    fun isPreviewEligible(storedId: String): Boolean =
        synchronized(lock) {
            val revocationSeq = maxOf(clearAllSeq, profileRevocationEpochLocked(storedId))
            if (revocationSeq == 0L) return true
            (previewWrittenSeq[storedId] ?: 0L) > revocationSeq
        }

    fun invalidateSession(storedId: String): Long {
        if (storedId.isBlank()) return epoch(storedId)
        return synchronized(lock) {
            val seq = ++nextInvalidationSeq
            sessionInvalidationSeq[storedId] = seq
            seq
        }
    }

    fun invalidateProfilesNotIn(allowed: Set<String>): Long =
        synchronized(lock) {
            val seq = ++nextInvalidationSeq
            val snapshot = allowed.toSet()
            if (snapshot.isEmpty()) {
                profileRetainEvents.clear()
            } else {
                profileRetainEvents.removeAll { (_, oldAllowed) -> oldAllowed.containsAll(snapshot) }
            }
            profileRetainEvents.add(seq to snapshot)
            seq
        }

    fun localSupersedeEpoch(storedId: String): Long =
        synchronized(lock) {
            maxOf(globalInvalidationSeq, sessionLocalSupersedeSeq[storedId] ?: 0L)
        }

    fun markLocalSuperseded(storedId: String): Long {
        if (storedId.isBlank()) return localSupersedeEpoch(storedId)
        return synchronized(lock) {
            val seq = ++nextLocalSupersedeSeq
            sessionLocalSupersedeSeq[storedId] = seq
            seq
        }
    }

    fun invalidateAll(): Long =
        synchronized(lock) {
            val seq = ++nextInvalidationSeq
            globalInvalidationSeq = seq
            sessionInvalidationSeq.clear()
            sessionLocalSupersedeSeq.clear()
            seq
        }

    fun markCleared(): Long =
        synchronized(lock) {
            val seq = ++nextInvalidationSeq
            globalInvalidationSeq = seq
            clearAllSeq = seq
            sessionInvalidationSeq.clear()
            sessionLocalSupersedeSeq.clear()
            profileRetainEvents.clear()
            previewWrittenSeq.clear()
            seq
        }

    companion object {
        private val stores = mutableMapOf<String, WeakReference<SessionSearchInvalidationEpochs>>()

        @Synchronized
        fun forOwner(databasePath: String): SessionSearchInvalidationEpochs {
            stores[databasePath]?.get()?.let { return it }
            stores.entries.removeAll { it.value.get() == null }
            return SessionSearchInvalidationEpochs().also { stores[databasePath] = WeakReference(it) }
        }
    }
}

internal interface LocalSessionSearchSource {
    val revision: StateFlow<Long>

    suspend fun search(
        query: String,
        forkChildKeys: Set<String> = emptySet(),
    ): List<LocalSessionSearchHit>
}

internal interface SearchDbBackend {
    suspend fun <T> use(
        retired: T,
        action: (SessionSearchDb) -> T,
    ): T

    fun clear()
}

private class StorageSearchDbBackend(
    private val storage: LocalSessionSearchStorage,
) : SearchDbBackend {
    override suspend fun <T> use(
        retired: T,
        action: (SessionSearchDb) -> T,
    ): T = storage.use(retired) { db -> action(AndroidSessionSearchDb(db)) }

    override fun clear() = storage.clear()
}

internal class LocalSessionSearch private constructor(
    private val ownerId: String,
    private val backend: SearchDbBackend?,
    private val previewReads: TranscriptPreviewReads,
    private val invalidations: SessionSearchInvalidationEpochs,
    private val revisionState: MutableStateFlow<Long>,
    private val readMessageOverride: (suspend (SessionSearchSourceRow) -> ChatMsg?)? = null,
    private val removeRowOverride: ((storedId: String, serverId: Long) -> Boolean)? = null,
    private val clearLocalRowsOverride: ((storedId: String) -> Boolean)? = null,
) : LocalSessionSearchSource {
    override val revision: StateFlow<Long>
        get() = revisionState

    constructor(
        context: Context,
        databaseName: String = "mo_local_session_search",
    ) : this(
        context = context,
        databaseName = databaseName,
        storage = LocalSessionSearchStorage(context, databaseName),
    )

    private constructor(
        context: Context,
        databaseName: String,
        storage: LocalSessionSearchStorage,
    ) : this(
        ownerId = storage.owner,
        backend = StorageSearchDbBackend(storage),
        previewReads = TranscriptPreviewReads.forOwner(context.getDatabasePath("$databaseName.${storage.owner}.db").absolutePath),
        invalidations =
            SessionSearchInvalidationEpochs.forOwner(context.getDatabasePath("$databaseName.${storage.owner}.db").absolutePath),
        revisionState = storage.revision,
    )

    internal val databaseOwner: String
        get() = ownerId

    internal fun sessionInvalidationEpoch(storedSessionId: String): Long = invalidations.epoch(storedSessionId)

    internal fun sessionLocalSupersedeEpoch(storedSessionId: String): Long = invalidations.localSupersedeEpoch(storedSessionId)

    suspend fun recordDirectory(
        entries: List<DirectorySession>,
        snapshot: Boolean = false,
    ): Boolean =
        update { db ->
            var changed = false
            for (entry in entries) if (db.saveSearchEntry(entry, fromDirectory = true)) changed = true
            if (snapshot) db.saveDirectoryPreview(entries)
            changed
        }

    suspend fun directoryPreview(): List<DirectorySession> = preview(emptyList()) { it.readDirectoryPreview() }

    suspend fun historyPreview(storedId: String): HistoryPage? {
        if (!invalidations.isPreviewEligible(storedId)) return null
        val startEpoch = invalidations.epoch(storedId)
        val page = preview(null) { it.readTranscriptPreview(storedId) } ?: return null
        if (!invalidations.isPreviewEligible(storedId) || invalidations.epoch(storedId) != startEpoch) return null
        return page
    }

    fun beginHistoryRead(
        storedId: String,
        offset: Int,
    ): TranscriptPreviewRead = previewReads.begin(storedId, offset)

    internal fun revokeProfilesSynchronously(
        scope: CoroutineScope,
        allowed: Set<String>,
    ) {
        val revocationSeq = invalidations.invalidateProfilesNotIn(allowed)
        previewReads.invalidate { id -> id.sessionProfile()?.let { it !in allowed } == true }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            purgeProfilesNotIn(allowed, revocationSeq)
        }
    }

    suspend fun retainProfiles(allowed: Set<String>): Boolean {
        val revocationSeq = invalidations.invalidateProfilesNotIn(allowed)
        previewReads.invalidate { id -> id.sessionProfile()?.let { it !in allowed } == true }
        return purgeProfilesNotIn(allowed, revocationSeq)
    }

    private suspend fun purgeProfilesNotIn(
        allowed: Set<String>,
        revocationSeq: Long,
    ): Boolean =
        update(alwaysBumpRevision = { true }) { db ->
            val removed =
                db
                    .rawQuery(
                        "SELECT stored_id FROM sessions WHERE stored_id LIKE 'mo-bot/%' " +
                            "UNION SELECT stored_id FROM transcript_previews WHERE stored_id LIKE 'mo-bot/%' " +
                            "UNION SELECT stored_id FROM bodies WHERE stored_id LIKE 'mo-bot/%'",
                        null,
                    ).use { ids ->
                        buildList {
                            while (ids.moveToNext()) {
                                val id = ids.getString(0)
                                if (id.sessionProfile()?.let { it !in allowed } == true &&
                                    invalidations.previewWrittenEpoch(id) <= revocationSeq
                                ) {
                                    add(id)
                                }
                            }
                        }
                    }
            for (id in removed) {
                deleteSession(db, id)
                invalidations.invalidateSession(id)
            }
            removed.isNotEmpty()
        }

    private suspend fun <T> preview(
        fallback: T,
        read: (SessionSearchDb) -> T,
    ): T {
        val backing = backend ?: return fallback
        return try {
            backing.use(fallback, read)
        } catch (_: SQLiteException) {
            fallback
        }
    }

    suspend fun restoreKnownNotices(
        storedId: String,
        rows: List<SessionMessage>,
    ): List<SessionMessage> {
        if (storedId.isBlank() || rows.none(SessionMessage::mayHaveDelegationReceipt)) return rows
        if (!invalidations.isPreviewEligible(storedId)) return rows
        val backing = backend ?: return rows
        return try {
            backing.use(rows) { db ->
                rows.map { row ->
                    if (row.mayHaveDelegationReceipt() && db.hasSearchNotice(storedId, requireNotNull(row.serverId), row.content)) {
                        row.withVerifiedDelegationReceipt()
                    } else {
                        row
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            rows
        }
    }

    suspend fun recordHistory(
        storedSessionId: String,
        messages: List<SessionMessage>,
        latestPageHasMore: Boolean? = null,
        read: TranscriptPreviewRead? = null,
    ): Boolean {
        if (storedSessionId.isBlank() || (messages.isEmpty() && latestPageHasMore == null)) return false
        val request = read ?: latestPageHasMore?.let { beginHistoryRead(storedSessionId, 0) }
        val authoritativeEmpty =
            isAuthoritativeEmptyHistoryPage(
                messages = messages,
                latestPageHasMore = latestPageHasMore,
                offset = request?.offset ?: 0,
            )
        val isLatestAuthoritativePage = latestPageHasMore != null && (request?.offset ?: 0) == 0
        val hasHiddenRow =
            messages.any { message ->
                message.delegationNotice == null &&
                    message.sessionSearchBody() == null &&
                    (message.serverId != null || message.role == "hidden")
            }
        if (backend == null) {
            if (request != null && (request.storedId != storedSessionId || !previewReads.current(request))) {
                return false
            }
            if (authoritativeEmpty) {
                clearLocalRowsOverride?.invoke(storedSessionId)
                previewReads.invalidate { it == storedSessionId }
                invalidations.invalidateSession(storedSessionId)
                revisionState.update { it + 1 }
                return true
            }
            var removedHidden = false
            if ((isLatestAuthoritativePage || hasHiddenRow) && clearLocalRowsOverride?.invoke(storedSessionId) == true) {
                invalidations.invalidateSession(storedSessionId)
                removedHidden = true
            }
            val removeRow = removeRowOverride
            if (removeRow != null) {
                for (message in messages) {
                    val body = message.sessionSearchBody()
                    if (message.delegationNotice == null && body == null) {
                        val serverId = message.serverId
                        if (serverId != null && removeRow(storedSessionId, serverId)) {
                            invalidations.invalidateSession(storedSessionId)
                            removedHidden = true
                        }
                    }
                }
            }
            if (removedHidden) {
                revisionState.update { it + 1 }
            }
            return removedHidden
        }
        if (authoritativeEmpty) {
            if (request != null && (request.storedId != storedSessionId || !previewReads.current(request))) {
                return false
            }
            invalidations.invalidateSession(storedSessionId)
        }
        val expectedRevocationEpoch = invalidations.revocationEpoch(storedSessionId)
        var advancePreview: (() -> Unit)? = null
        var forceBumpRevision = false
        return update(
            afterCommit = { advancePreview?.invoke() },
            alwaysBumpRevision = { forceBumpRevision },
        ) { db ->
            if (request != null) {
                if (request.storedId != storedSessionId || !previewReads.current(request)) return@update false
                if (authoritativeEmpty) {
                    forceBumpRevision = true
                    invalidations.invalidateSession(storedSessionId)
                    invalidations.markLocalSuperseded(storedSessionId)
                    advancePreview = {
                        if (previewReads.current(request)) {
                            previewReads.invalidate { it == storedSessionId }
                            invalidations.invalidateSession(storedSessionId)
                        }
                    }
                    return@update db.clearConfirmedSessionBodies(storedSessionId)
                }
                if (latestPageHasMore != null) {
                    val reuseExisting = invalidations.isPreviewEligible(storedSessionId)
                    if (isLatestAuthoritativePage && !reuseExisting) {
                        db.clearConfirmedSessionBodies(storedSessionId)
                    }
                    val next =
                        db.recordTranscriptPage(
                            request,
                            messages,
                            latestPageHasMore,
                            reuseExistingPreview = reuseExisting,
                        )
                    advancePreview = {
                        if (previewReads.current(request)) {
                            request.pass.next = next
                            if (isLatestAuthoritativePage) {
                                invalidations.markPreviewWrittenIfUnrevoked(storedSessionId, expectedRevocationEpoch)
                            }
                        }
                    }
                }
            } else if (authoritativeEmpty) {
                forceBumpRevision = true
                invalidations.invalidateSession(storedSessionId)
                invalidations.markLocalSuperseded(storedSessionId)
                advancePreview = {
                    previewReads.invalidate { it == storedSessionId }
                    invalidations.invalidateSession(storedSessionId)
                }
                return@update db.clearConfirmedSessionBodies(storedSessionId)
            }
            var changed = false
            var invalidatedRow = false
            if (isLatestAuthoritativePage || hasHiddenRow) {
                invalidations.markLocalSuperseded(storedSessionId)
                if (db.clearLocalSessionBodies(storedSessionId)) {
                    changed = true
                    invalidations.invalidateSession(storedSessionId)
                    invalidatedRow = true
                }
            }
            for (message in messages) {
                val body = message.sessionSearchBody()
                val written =
                    when {
                        message.serverId != null && message.delegationNotice != null ->
                            db.recordSearchNotice(storedSessionId, message.serverId, message.delegationNotice).also { replaced ->
                                if (replaced) {
                                    invalidations.invalidateSession(storedSessionId)
                                    invalidatedRow = true
                                }
                            }
                        body != null -> db.saveSearchBody(storedSessionId, body)
                        else ->
                            message.serverId?.let { serverId ->
                                db.removeSearchRow(storedSessionId, serverId).also { removed ->
                                    if (removed) {
                                        invalidations.invalidateSession(storedSessionId)
                                        invalidatedRow = true
                                    }
                                }
                            }
                    }
                if (written == true) changed = true
            }
            if (invalidatedRow) {
                val previousAdvance = advancePreview
                advancePreview = {
                    previousAdvance?.invoke()
                    invalidations.invalidateSession(storedSessionId)
                }
            }
            changed
        }
    }

    suspend fun clearConfirmedMessages(storedId: String): Boolean {
        if (storedId.isBlank()) return false
        previewReads.invalidate { it == storedId }
        invalidations.invalidateSession(storedId)
        return update(alwaysBumpRevision = { true }) { db -> db.clearConfirmedSessionBodies(storedId) }
    }

    suspend fun recordLocal(
        entry: DirectorySession,
        messages: List<ChatMsg>,
        expectedInvalidationEpoch: Long? = null,
        expectedLocalSupersedeEpoch: Long? = null,
    ): Boolean {
        if (entry.storedSessionId.isBlank() || entry.sessionId.isBlank() || entry.title.isBlank()) return false
        val targetEpoch = expectedInvalidationEpoch ?: invalidations.epoch(entry.storedSessionId)
        val targetLocalSupersede = expectedLocalSupersedeEpoch ?: invalidations.localSupersedeEpoch(entry.storedSessionId)
        return update { db ->
            if (invalidations.epoch(entry.storedSessionId) != targetEpoch ||
                invalidations.localSupersedeEpoch(entry.storedSessionId) != targetLocalSupersede
            ) {
                return@update false
            }
            var changed = db.saveSearchEntry(entry, fromDirectory = false)
            for (message in messages) {
                val notice = message.delegationNoticePart()
                if (message.serverId != null && notice != null) {
                    if (db.recordSearchNotice(entry.storedSessionId, message.serverId, notice)) changed = true
                    continue
                }
                if (message.serverId != null && message.nativeAdmissionId.isNullOrBlank()) continue
                val body = message.sessionSearchBody() ?: continue
                if (db.saveSearchBody(entry.storedSessionId, body)) changed = true
            }
            changed
        }
    }

    suspend fun pruneAfterRewind(
        storedId: String,
        targetMessageId: Long,
        newHeadId: Long?,
    ): Boolean {
        if (storedId.isBlank()) return false
        if (rewindBodyPruneWhereClause(targetMessageId, newHeadId) == null) return false
        previewReads.invalidate { it == storedId }
        invalidations.invalidateSession(storedId)
        return update(alwaysBumpRevision = { true }) { db -> db.pruneRewoundSession(storedId, targetMessageId, newHeadId) }
    }

    suspend fun forget(storedSessionId: String): Boolean {
        if (storedSessionId.isBlank()) return false
        previewReads.invalidate { it == storedSessionId }
        invalidations.invalidateSession(storedSessionId)
        return update(alwaysBumpRevision = { true }) { db -> deleteSession(db, storedSessionId) }
    }

    private fun deleteSession(
        db: SessionSearchDb,
        id: String,
    ): Boolean {
        val args = arrayOf(id)
        db.delete("directory_preview", "stored_id=?", args)
        db.delete("transcript_previews", "stored_id=?", args)
        val bodies = db.delete("bodies", "stored_id=?", args)
        return db.delete("sessions", "stored_id=?", args) + bodies > 0
    }

    private suspend fun update(
        afterCommit: () -> Unit = {},
        alwaysBumpRevision: () -> Boolean = { false },
        action: (SessionSearchDb) -> Boolean,
    ): Boolean {
        val backing =
            backend ?: run {
                afterCommit()
                if (alwaysBumpRevision()) revisionState.update { it + 1 }
                return false
            }
        var committed = false
        val changed =
            try {
                backing.use(false) { db ->
                    db.beginTransaction()
                    val written =
                        try {
                            action(db).also { db.setTransactionSuccessful() }
                        } finally {
                            db.endTransaction()
                        }
                    committed = true
                    afterCommit()
                    written
                }
            } catch (_: SQLiteException) {
                // A full or unavailable local cache must not interrupt the real chat or history delivery.
                false
            }
        if (changed || (committed && alwaysBumpRevision())) revisionState.update { it + 1 }
        return changed
    }

    override suspend fun search(
        query: String,
        forkChildKeys: Set<String>,
    ): List<LocalSessionSearchHit> {
        val terms = sessionSearchTerms(query)
        if (terms.isEmpty()) return emptyList()
        val backing = backend ?: return emptyList()
        val caller = currentCoroutineContext()
        return backing.use(emptyList()) { db -> db.findSessionHits(ownerId, terms, forkChildKeys) { caller.ensureActive() } }
    }

    suspend fun cachedMessage(hit: LocalSessionSearchHit): ChatMsg? {
        val source = hit.source ?: return null
        if (source.owner != ownerId || source.storedId != hit.entry.storedSessionId) return null
        val epochBefore = sessionInvalidationEpoch(source.storedId)
        val loaded =
            try {
                if (readMessageOverride != null) {
                    readMessageOverride.invoke(source)?.takeIf { message -> message.serverId == hit.messageId }
                } else {
                    val backing = backend ?: return null
                    backing.use(null) { it.readSearchMessage(source)?.takeIf { message -> message.serverId == hit.messageId } }
                }
            } catch (_: SQLiteException) {
                null
            }
        if (loaded == null || sessionInvalidationEpoch(source.storedId) != epochBefore) return null
        return loaded
    }

    suspend fun offlineContent(): OfflineContent? =
        preview<OfflineContent?>(null) { db ->
            val previews =
                db.rawQuery("SELECT count(*) FROM transcript_previews").use {
                    check(it.moveToFirst())
                    it.getInt(0)
                }
            val bodies =
                db.rawQuery("SELECT count(*) FROM bodies WHERE $SEARCHABLE_SERVER_ROWS").use {
                    check(it.moveToFirst())
                    it.getInt(0)
                }
            OfflineContent(ownerId, revisionState.value, previews, bodies)
        }

    suspend fun removeOffline(
        reviewed: OfflineContent,
        part: OfflinePart,
        current: () -> Boolean = { true },
    ): Boolean {
        if (part == OfflinePart.Workspace ||
            part == OfflinePart.Photos ||
            !current() ||
            !reviewed.current(ownerId, revisionState.value)
        ) {
            return false
        }
        var removed = false
        return update(
            afterCommit = {
                if (removed) {
                    previewReads.invalidate { true }
                    if (part == OfflinePart.Search) invalidations.invalidateAll()
                }
            },
        ) { db ->
            if (!current() || !reviewed.current(ownerId, revisionState.value)) return@update false
            val deleted =
                when (part) {
                    OfflinePart.Transcripts -> db.delete("transcript_previews", null, null)
                    OfflinePart.Search -> db.delete("bodies", SEARCHABLE_SERVER_ROWS, null)
                    OfflinePart.Workspace, OfflinePart.Photos -> return@update false
                }
            removed = deleted > 0
            removed
        }
    }

    fun clear() {
        previewReads.invalidate { true }
        invalidations.markCleared()
        val backing = backend
        if (backing != null) {
            backing.clear()
        } else {
            revisionState.update { it + 1 }
        }
    }

    companion object {
        internal fun forTesting(
            owner: String = "test-owner",
            removeRow: ((storedId: String, serverId: Long) -> Boolean)? = null,
            clearLocalRows: ((storedId: String) -> Boolean)? = null,
            readMessage: suspend (SessionSearchSourceRow) -> ChatMsg? = { null },
        ): LocalSessionSearch =
            LocalSessionSearch(
                ownerId = owner,
                backend = null,
                previewReads = TranscriptPreviewReads.forOwner("test-preview-${UUID.randomUUID()}"),
                invalidations = SessionSearchInvalidationEpochs(),
                revisionState = MutableStateFlow(0L),
                readMessageOverride = readMessage,
                removeRowOverride = removeRow,
                clearLocalRowsOverride = clearLocalRows,
            )

        internal fun forTestingDatabase(
            db: SessionSearchDb,
            owner: String = "test-owner",
            onClear: () -> Unit = {},
            beforeUse: suspend () -> Unit = {},
        ): LocalSessionSearch {
            val revision = MutableStateFlow(0L)
            return LocalSessionSearch(
                ownerId = owner,
                backend =
                    object : SearchDbBackend {
                        override suspend fun <T> use(
                            retired: T,
                            action: (SessionSearchDb) -> T,
                        ): T {
                            beforeUse()
                            return action(db)
                        }

                        override fun clear() {
                            onClear()
                            revision.update { it + 1 }
                        }
                    },
                previewReads = TranscriptPreviewReads.forOwner("test-preview-${UUID.randomUUID()}"),
                invalidations = SessionSearchInvalidationEpochs(),
                revisionState = revision,
            )
        }
    }
}
