package app.hermes.android

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import java.io.Closeable

internal interface SearchRowCursor : Closeable {
    val columnCount: Int
    val position: Int

    fun moveToFirst(): Boolean

    fun moveToNext(): Boolean

    fun isNull(columnIndex: Int): Boolean

    fun getString(columnIndex: Int): String

    fun getInt(columnIndex: Int): Int

    fun getLong(columnIndex: Int): Long
}

internal interface SessionSearchDb {
    fun rawQuery(
        sql: String,
        selectionArgs: Array<String>? = null,
    ): SearchRowCursor

    fun delete(
        table: String,
        whereClause: String?,
        whereArgs: Array<String>?,
    ): Int

    fun replaceOrThrow(
        table: String,
        values: Map<String, Any?>,
    )

    fun execSQL(
        sql: String,
        bindArgs: Array<Any> = emptyArray(),
    )

    fun beginTransaction()

    fun setTransactionSuccessful()

    fun endTransaction()
}

private class AndroidSearchRowCursor(
    private val cursor: Cursor,
) : SearchRowCursor {
    override val columnCount: Int get() = cursor.columnCount
    override val position: Int get() = cursor.position

    override fun moveToFirst(): Boolean = cursor.moveToFirst()

    override fun moveToNext(): Boolean = cursor.moveToNext()

    override fun isNull(columnIndex: Int): Boolean = cursor.isNull(columnIndex)

    override fun getString(columnIndex: Int): String = cursor.getString(columnIndex).orEmpty()

    override fun getInt(columnIndex: Int): Int = cursor.getInt(columnIndex)

    override fun getLong(columnIndex: Int): Long = cursor.getLong(columnIndex)

    override fun close() = cursor.close()
}

internal class AndroidSessionSearchDb(
    private val db: SQLiteDatabase,
) : SessionSearchDb {
    override fun rawQuery(
        sql: String,
        selectionArgs: Array<String>?,
    ): SearchRowCursor = AndroidSearchRowCursor(db.rawQuery(sql, selectionArgs))

    override fun delete(
        table: String,
        whereClause: String?,
        whereArgs: Array<String>?,
    ): Int = db.delete(table, whereClause, whereArgs)

    override fun replaceOrThrow(
        table: String,
        values: Map<String, Any?>,
    ) {
        val contentValues =
            ContentValues().apply {
                for ((key, value) in values) {
                    when (value) {
                        null -> putNull(key)
                        is String -> put(key, value)
                        is Int -> put(key, value)
                        is Long -> put(key, value)
                        is Boolean -> put(key, value)
                        else -> put(key, value.toString())
                    }
                }
            }
        db.replaceOrThrow(table, null, contentValues)
    }

    override fun execSQL(
        sql: String,
        bindArgs: Array<Any>,
    ) {
        if (bindArgs.isEmpty()) {
            db.execSQL(sql)
        } else {
            db.execSQL(sql, bindArgs)
        }
    }

    override fun beginTransaction() = db.beginTransaction()

    override fun setTransactionSuccessful() = db.setTransactionSuccessful()

    override fun endTransaction() = db.endTransaction()
}

internal const val SEARCH_SESSION_COLUMNS =
    "stored_id,session_id,lineage,title,aliases,started,active,message_count,from_directory,source,archived,pinned,project_id"

private fun SearchRowCursor.searchEntryOrNull(): DirectorySession? {
    val storedId = getString(0)
    val sessionId = getString(1)
    if (storedId.isBlank() || sessionId.isBlank()) return null
    val ids = runCatching { JSONArray(getString(4)) }.getOrNull() ?: return null
    val aliases =
        buildSet {
            for (i in 0 until ids.length()) {
                val value = ids.opt(i) as? String ?: return null
                add(value)
            }
        }
    val source = if (columnCount > 9 && !isNull(9)) getString(9).trim() else ""
    return DirectorySession(
        storedSessionId = storedId,
        sessionId = sessionId,
        lineageRootId = getString(2),
        title = getString(3),
        aliases = aliases,
        startedAt = getLong(5),
        lastActiveAt = getLong(6),
        messageCount = getInt(7),
        running = false,
        source = source,
        archived = columnCount > 10 && getInt(10) == 1,
        pinned = columnCount > 11 && getInt(11) == 1,
        projectId = if (columnCount > 12 && !isNull(12)) getString(12) else null,
    )
}

internal fun SessionSearchDb.searchEntries(): List<DirectorySession> =
    rawQuery("SELECT $SEARCH_SESSION_COLUMNS FROM sessions ORDER BY active DESC, started DESC, stored_id DESC", null).use { rows ->
        buildList { while (rows.moveToNext()) rows.searchEntryOrNull()?.let(::add) }
    }

internal fun SessionSearchDb.readDirectoryPreview(): List<DirectorySession> {
    val hasSnapshot = rawQuery("SELECT 1 FROM directory_preview WHERE position=0", null).use { it.moveToFirst() }
    val query =
        if (hasSnapshot) {
            "SELECT $SEARCH_SESSION_COLUMNS FROM sessions JOIN directory_preview USING (stored_id) ORDER BY position"
        } else {
            // Preserve all sessions indexed before saved directory snapshots were introduced.
            "SELECT $SEARCH_SESSION_COLUMNS FROM sessions ORDER BY active DESC, started DESC, stored_id DESC"
        }
    return rawQuery(query, null).use { rows -> buildList { while (rows.moveToNext()) rows.searchEntryOrNull()?.let(::add) } }
}

internal fun SessionSearchDb.saveDirectoryPreview(entries: List<DirectorySession>) {
    delete("directory_preview", null, null)
    execSQL("INSERT INTO directory_preview(position) VALUES(0)")
    entries.forEachIndexed { index, entry ->
        execSQL("INSERT INTO directory_preview(position,stored_id) VALUES(?,?)", arrayOf<Any>(index + 1, entry.storedSessionId))
    }
}

internal fun mergeSearchEntry(
    old: Pair<DirectorySession, Boolean>?,
    entry: DirectorySession,
    fromDirectory: Boolean,
): DirectorySession {
    val normalizedSource = entry.source.trim()
    val oldSource =
        old
            ?.first
            ?.source
            ?.trim()
            .orEmpty()
    val resolvedSource =
        when {
            fromDirectory -> normalizedSource.ifBlank { oldSource }
            old != null && old.second ->
                when {
                    oldSource.isNotEmpty() -> oldSource
                    isExternalChannelSource(normalizedSource) -> normalizedSource
                    else -> oldSource
                }
            isExternalChannelSource(oldSource) && !isExternalChannelSource(normalizedSource) -> oldSource
            else -> normalizedSource.ifBlank { oldSource }
        }
    return if (old != null && old.second && !fromDirectory) {
        old.first.copy(
            lastActiveAt = maxOf(old.first.lastActiveAt, entry.lastActiveAt),
            source = resolvedSource,
        )
    } else {
        entry.copy(
            running = false,
            aliases = entry.aliases + old?.first?.aliases.orEmpty(),
            source = resolvedSource,
        )
    }
}

internal fun SessionSearchDb.saveSearchEntry(
    entry: DirectorySession,
    fromDirectory: Boolean,
): Boolean {
    if (entry.title.isBlank() || entry.storedSessionId.isBlank() || entry.sessionId.isBlank()) return false
    val old =
        rawQuery("SELECT $SEARCH_SESSION_COLUMNS FROM sessions WHERE stored_id=?", arrayOf(entry.storedSessionId)).use {
            if (it.moveToFirst()) it.searchEntryOrNull()?.let { row -> row to (it.getInt(8) != 0) } else null
        }
    val merged = mergeSearchEntry(old, entry, fromDirectory)
    val trusted = fromDirectory || old?.second == true
    if (old != null && old.first == merged && old.second == trusted) return false
    replaceOrThrow(
        "sessions",
        mapOf(
            "stored_id" to merged.storedSessionId,
            "session_id" to merged.sessionId,
            "lineage" to merged.lineageRootId,
            "title" to merged.title,
            "aliases" to JSONArray(merged.aliases.sorted()).toString(),
            "started" to merged.startedAt,
            "active" to merged.lastActiveAt,
            "message_count" to merged.messageCount,
            "from_directory" to if (trusted) 1 else 0,
            "source" to merged.source,
            "archived" to if (merged.archived) 1 else 0,
            "pinned" to if (merged.pinned) 1 else 0,
            "project_id" to merged.projectId,
        ),
    )
    return true
}

internal fun SessionSearchDb.removeSearchRow(
    id: String,
    serverId: Long,
): Boolean = delete("bodies", "stored_id=? AND body_key=?", arrayOf(id, "server:$serverId")) > 0

internal fun localBodiesClearWhereClause(): String = "stored_id=? AND server_id IS NULL"

internal fun SessionSearchDb.clearLocalSessionBodies(storedId: String): Boolean =
    delete("bodies", localBodiesClearWhereClause(), arrayOf(storedId)) > 0

internal fun shouldPruneSearchBodyAfterRewind(
    serverId: Long?,
    targetMessageId: Long,
    newHeadId: Long?,
): Boolean {
    if (targetMessageId <= 0L && (newHeadId == null || newHeadId < 0L)) return false
    if (serverId == null) return true
    if (targetMessageId > 0L && serverId >= targetMessageId) return true
    if (newHeadId != null && newHeadId >= 0L && serverId > newHeadId) return true
    return false
}

internal fun rewindBodyPruneWhereClause(
    targetMessageId: Long,
    newHeadId: Long?,
): Pair<String, Array<String>>? {
    val conditions = mutableListOf("server_id IS NULL")
    val args = mutableListOf<String>()
    if (targetMessageId > 0L) {
        conditions += "server_id>=?"
        args += targetMessageId.toString()
    }
    if (newHeadId != null && newHeadId >= 0L) {
        conditions += "server_id>?"
        args += newHeadId.toString()
    }
    if (args.isEmpty()) return null
    return "stored_id=? AND (${conditions.joinToString(" OR ")})" to args.toTypedArray()
}

internal fun SessionSearchDb.pruneRewoundSession(
    storedId: String,
    targetMessageId: Long,
    newHeadId: Long?,
): Boolean {
    val (where, boundaryArgs) = rewindBodyPruneWhereClause(targetMessageId, newHeadId) ?: return false
    val args = arrayOf(storedId, *boundaryArgs)
    val bodies = delete("bodies", where, args)
    val previews = delete("transcript_previews", "stored_id=?", arrayOf(storedId))
    return bodies + previews > 0
}

internal fun isAuthoritativeEmptyHistoryPage(
    messages: List<SessionMessage>,
    latestPageHasMore: Boolean?,
    offset: Int = 0,
): Boolean = offset == 0 && messages.isEmpty() && latestPageHasMore == false

internal fun confirmedBodiesClearWhereClause(): String = "stored_id=?"

internal fun SessionSearchDb.clearConfirmedSessionBodies(storedId: String): Boolean {
    val args = arrayOf(storedId)
    val bodies = delete("bodies", confirmedBodiesClearWhereClause(), args)
    val previews = delete("transcript_previews", "stored_id=?", args)
    return bodies + previews > 0
}

// Keep a non-searchable receipt under the existing physical row key. REST sometimes omits the
// producer evidence supplied by WS; only the same bytes on that very row may inherit its proof.
private const val DELEGATION_RECEIPT = "delegation_receipt"

internal fun SessionSearchDb.recordSearchNotice(
    id: String,
    row: Long,
    notice: Part.DelegationNotice,
): Boolean = saveSearchBody(id, SessionSearchBody(DELEGATION_RECEIPT, sessionSearchDigest(notice.rawText), row, 0L))

internal fun SessionSearchDb.hasSearchNotice(
    id: String,
    row: Long,
    text: String,
): Boolean =
    rawQuery("SELECT body FROM bodies WHERE stored_id=? AND body_key=? AND role=?", arrayOf(id, "server:$row", DELEGATION_RECEIPT)).use {
        it.moveToFirst() && it.getString(0) == sessionSearchDigest(text)
    }

internal fun SessionSearchDb.saveSearchBody(
    id: String,
    body: SessionSearchBody,
): Boolean {
    val key = body.key()
    if (body.role == "user" && body.row != null && hasSearchNotice(id, body.row, body.text)) return false
    if (rawQuery(
            "SELECT 1 FROM bodies WHERE stored_id=? AND role=? AND body=? AND ((body_key=? AND sent_at=?) OR (?='local' AND server_id IS NOT NULL)) LIMIT 1",
            arrayOf(id, body.role, body.text, key, body.sentAt.toString(), if (body.row == null) "local" else "server"),
        ).use { it.moveToFirst() }
    ) {
        return false
    }
    if (body.row != null) delete("bodies", "stored_id=? AND server_id IS NULL AND role=? AND body=?", arrayOf(id, body.role, body.text))
    replaceOrThrow(
        "bodies",
        mapOf(
            "stored_id" to id,
            "body_key" to key,
            "server_id" to body.row,
            "role" to body.role,
            "sent_at" to body.sentAt,
            "body" to body.text,
            "folded" to if (body.role == DELEGATION_RECEIPT) "" else foldSessionSearchText(body.text),
        ),
    )
    return true
}
