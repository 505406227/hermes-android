package app.hermes.android

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.UUID

internal const val SESSION_SEARCH_DB_VERSION = 4
private const val SEARCH_STORAGE_LOG_TAG = "HermesSearch"
internal const val KEY_OWNER = "owner"
internal const val KEY_CLEARED_OWNERS = "cleared_owners"
private val UUID_OWNER_PATTERN = Regex("[a-f0-9-]{36}")

private fun readUuidOwner(prefs: SharedPreferences): String? =
    try {
        prefs.getString(KEY_OWNER, null)?.takeIf(UUID_OWNER_PATTERN::matches)
    } catch (_: ClassCastException) {
        null
    }

private fun readClearedOwners(prefs: SharedPreferences): Set<String> =
    try {
        prefs
            .getStringSet(KEY_CLEARED_OWNERS, null)
            ?.mapNotNull { it?.takeIf(UUID_OWNER_PATTERN::matches) }
            ?.toSet()
            .orEmpty()
    } catch (_: ClassCastException) {
        emptySet()
    }

/**
 * Deletes ONLY database UUIDs explicitly retired into [KEY_CLEARED_OWNERS].
 * Unreferenced UUID databases are intentionally preserved (#928) so a lost/rotated owner pointer
 * can never destroy recoverable user history.
 */
@SuppressLint("ApplySharedPref")
internal fun cleanupClearedSearchDatabases(
    prefs: SharedPreferences,
    lock: Any,
    hasDatabaseFiles: (String) -> Boolean,
    deleteDatabase: (String) -> Boolean,
    ownerPointer: SearchOwnerPointer? = null,
): Set<String> {
    val pending =
        if (ownerPointer != null) {
            ownerPointer.snapshotForCleanup() ?: return emptySet()
        } else {
            synchronized(lock) {
                val ownerNow = readUuidOwner(prefs)
                readClearedOwners(prefs).filter { it != ownerNow }
            }
        }
    if (pending.isEmpty()) return emptySet()
    val deleted = mutableSetOf<String>()
    for (retired in pending) {
        val canDelete =
            if (ownerPointer != null) {
                ownerPointer.canDeleteRetired(retired)
            } else {
                synchronized(lock) { retired != readUuidOwner(prefs) }
            }
        if (!canDelete) continue
        val removed =
            try {
                !hasDatabaseFiles(retired) || deleteDatabase(retired)
            } catch (_: RuntimeException) {
                false
            }
        if (removed) deleted += retired
    }
    if (deleted.isNotEmpty()) {
        val committed =
            if (ownerPointer != null) {
                ownerPointer.commitCleanup(deleted)
            } else {
                synchronized(lock) {
                    val remaining = readClearedOwners(prefs) - deleted
                    val editor = prefs.edit()
                    if (remaining.isEmpty()) {
                        editor.remove(KEY_CLEARED_OWNERS)
                    } else {
                        editor.putStringSet(KEY_CLEARED_OWNERS, remaining)
                    }
                    editor.commit().also { ok ->
                        if (!ok) {
                            Log.w(SEARCH_STORAGE_LOG_TAG, "Failed to commit cleared search owner cleanup")
                        }
                    }
                }
            }
        if (!committed) return emptySet()
    }
    return deleted
}

private fun SQLiteDatabase.tableHasColumn(
    schema: String,
    table: String,
    column: String,
): Boolean =
    rawQuery("PRAGMA $schema.table_info($table)", null).use { cols ->
        while (cols.moveToNext()) {
            if (cols.getString(1) == column) return true
        }
        false
    }

private fun addSessionSourceColumn(db: SQLiteDatabase) {
    if (!db.tableHasColumn("main", "sessions", "source")) {
        db.execSQL("ALTER TABLE sessions ADD COLUMN source TEXT NOT NULL DEFAULT ''")
    }
}

private val preserveCorruptSearchDatabase =
    DatabaseErrorHandler {
        // Preserve the corrupt file and avoid DefaultDatabaseErrorHandler, which may delete attached or sibling DBs.
        Log.w(SEARCH_STORAGE_LOG_TAG, "Search database corruption detected; preserving file")
    }

// Older Android releases expose close() without implementing AutoCloseable. Both .use sites need the interface.
private class SessionSearchDatabase(
    context: Context,
    name: String,
    errorHandler: DatabaseErrorHandler,
) : SQLiteOpenHelper(context, name, null, SESSION_SEARCH_DB_VERSION, errorHandler),
    Closeable {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE sessions (stored_id TEXT PRIMARY KEY, session_id TEXT NOT NULL, lineage TEXT NOT NULL,
                title TEXT NOT NULL, aliases TEXT NOT NULL, started INTEGER NOT NULL, active INTEGER NOT NULL,
                message_count INTEGER NOT NULL, from_directory INTEGER NOT NULL, source TEXT NOT NULL DEFAULT '',
                archived INTEGER NOT NULL DEFAULT 0, pinned INTEGER NOT NULL DEFAULT 0, project_id TEXT)""",
        )
        db.execSQL(
            """CREATE TABLE bodies (stored_id TEXT NOT NULL, body_key TEXT NOT NULL, server_id INTEGER, role TEXT NOT NULL,
                sent_at INTEGER NOT NULL, body TEXT NOT NULL, folded TEXT NOT NULL, PRIMARY KEY(stored_id,body_key))""",
        )
        createReadCache(db)
    }

    override fun onUpgrade(
        db: SQLiteDatabase,
        oldVersion: Int,
        newVersion: Int,
    ) {
        if (oldVersion < 2) createReadCache(db)
        if (oldVersion < 3) addSessionSourceColumn(db)
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE sessions ADD COLUMN archived INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE sessions ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE sessions ADD COLUMN project_id TEXT")
        }
    }

    private fun createReadCache(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE directory_preview (position INTEGER PRIMARY KEY, stored_id TEXT)")
        db.execSQL("CREATE TABLE transcript_previews (stored_id TEXT UNIQUE NOT NULL, page TEXT NOT NULL, bytes INTEGER NOT NULL)")
    }
}

/** Build an unpublished database through SQLite so committed WAL pages are included. */
internal fun copySearchIndex(
    context: Context,
    sources: List<File>,
    destination: String,
) {
    val prefs = context.getSharedPreferences(destination, Context.MODE_PRIVATE)
    if (sources.isEmpty()) {
        if (prefs.contains("owner") && !prefs.edit().remove("owner").commit()) throw LocalDataMigrationException()
        return
    }
    val owner = UUID.nameUUIDFromBytes(destination.encodeToByteArray()).toString()
    val target = context.getDatabasePath("$destination.$owner.db").canonicalFile
    if (sources.any { !it.isFile || it.canonicalFile == target }) throw LocalDataMigrationException()
    // The default corruption handler may delete attached files. The originals must survive every failure.
    SessionSearchDatabase(context, "$destination.$owner.db", DatabaseErrorHandler { }).use { helper ->
        val db = helper.writableDatabase
        val aliases =
            sources.mapIndexed { index, source ->
                val alias = "source$index"
                db.execSQL("ATTACH DATABASE ? AS $alias", arrayOf(source.absolutePath))
                val version = db.rawQuery("PRAGMA $alias.user_version", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }
                if (version !in 1..SESSION_SEARCH_DB_VERSION) throw LocalDataMigrationException()
                alias to version
            }
        db.beginTransaction()
        try {
            for (table in listOf("sessions", "bodies", "directory_preview", "transcript_previews")) {
                db.delete(table, null, null)
                for ((alias, version) in aliases) {
                    if (version == 1 && table in setOf("directory_preview", "transcript_previews")) continue
                    val exists =
                        db.rawQuery("SELECT 1 FROM $alias.sqlite_master WHERE type='table' AND name=?", arrayOf(table)).use {
                            it.moveToFirst()
                        }
                    if (!exists) throw LocalDataMigrationException()
                    if (table == "sessions") {
                        val hasSource = db.tableHasColumn(alias, "sessions", "source")
                        val incomingSource = if (hasSource) "incoming.source" else "''"
                        val metadata =
                            if (version >= 4) {
                                "incoming.archived, incoming.pinned, incoming.project_id"
                            } else {
                                "COALESCE(saved.archived, 0), COALESCE(saved.pinned, 0), saved.project_id"
                            }
                        db.execSQL(
                            """INSERT OR REPLACE INTO main.sessions
                                ($SEARCH_SESSION_COLUMNS)
                                SELECT incoming.stored_id,incoming.session_id,incoming.lineage,incoming.title,incoming.aliases,
                                    incoming.started,incoming.active,incoming.message_count,incoming.from_directory,
                                    COALESCE(NULLIF($incomingSource, ''), saved.source, ''), $metadata
                                FROM $alias.sessions incoming
                                LEFT JOIN main.sessions saved ON incoming.stored_id=saved.stored_id
                                WHERE saved.stored_id IS NULL OR incoming.active >= saved.active""",
                        )
                    } else if (table == "directory_preview") {
                        // Positions belong to one complete directory snapshot. The current account's latest snapshot wins.
                        val snapshot = db.rawQuery("SELECT 1 FROM $alias.directory_preview WHERE position=0", null).use { it.moveToFirst() }
                        if (!snapshot) continue
                        db.delete(table, null, null)
                        db.execSQL("INSERT INTO main.directory_preview SELECT * FROM $alias.directory_preview")
                    } else if (table == "transcript_previews") {
                        db.execSQL("INSERT OR REPLACE INTO main.transcript_previews SELECT * FROM $alias.transcript_previews")
                    } else {
                        // Message bodies are durable evidence. Never silently replace different text for the same message key.
                        db.execSQL("INSERT OR IGNORE INTO main.bodies SELECT * FROM $alias.bodies")
                        val missing = "SELECT * FROM $alias.bodies EXCEPT SELECT * FROM main.bodies LIMIT 1"
                        if (db.rawQuery(missing, null).use { it.moveToFirst() }) throw conflictingLegacyData()
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
    val editor = prefs.edit().putString(KEY_OWNER, owner)
    val cleared = readClearedOwners(prefs)
    if (owner in cleared) {
        val remaining = cleared - owner
        if (remaining.isEmpty()) editor.remove(KEY_CLEARED_OWNERS) else editor.putStringSet(KEY_CLEARED_OWNERS, remaining)
    }
    if (!editor.commit()) throw LocalDataMigrationException()
}

/**
 * Defers the initial owner `.commit()` (`fsync`) until the first background storage operation while
 * keeping in-process handles aligned on the same pending UUID and failing closed on pointer mismatch.
 *
 * Android's `SharedPreferencesImpl.Editor.commit()` mutates the in-memory map before writing to
 * disk and returns `false` on I/O failure. This class tracks confirmed disk state and failed
 * in-memory UUIDs so handles sharing this pointer (as enforced per path by
 * [LocalSessionSearchStorage]) never treat an unpersisted in-memory write as durable, never
 * delete or flush unconfirmed `cleared_owners` edits during cleanup, and never flush them during
 * recovery commits.
 *
 * External-write tradeoff: Android exposes no reload or dirty-state API, so if an external writer
 * commits a new `KEY_OWNER` after a failed `clear()` or `ensurePersisted()`, this pointer cannot
 * tell whether the external commit flushed the dirty in-memory `KEY_CLEARED_OWNERS` or replaced it.
 * It therefore updates `confirmedDiskOwner` to the new external owner while conservatively keeping
 * `hasDirtyInMemoryClearedOwners` and `failedInMemoryOwners` until its own next commit succeeds,
 * preventing unconfirmed owners from being deleted or prematurely retired.
 *
 * Process restart reloads `SharedPreferences` directly from disk, discarding failed in-memory
 * mutations. A separate [SearchOwnerPointer] constructed in the same process over the same
 * `SharedPreferences` instance cannot distinguish an uncommitted in-memory entry from disk state.
 */
@SuppressLint("ApplySharedPref")
internal class SearchOwnerPointer(
    private val prefs: SharedPreferences,
    private val lock: Any,
    private val onRevisionBump: () -> Unit,
    private val generateOwner: () -> String = { UUID.randomUUID().toString() },
) {
    private var pendingOwner: String? = null
    private var confirmedDiskOwner: String? = readUuidOwner(prefs)
    private var confirmedClearedOwners: Set<String> = readClearedOwners(prefs)
    private val failedInMemoryOwners = mutableSetOf<String>()
    private var hasDirtyInMemoryClearedOwners = false

    private fun isDirtyLocked(): Boolean = hasDirtyInMemoryClearedOwners || failedInMemoryOwners.isNotEmpty()

    private fun persistedOwnerLocked(raw: String? = readUuidOwner(prefs)): String? {
        if (raw != null && raw in failedInMemoryOwners) return null
        confirmedDiskOwner = raw
        return raw
    }

    private fun baseClearedOwnersLocked(): Set<String> =
        if (hasDirtyInMemoryClearedOwners) confirmedClearedOwners else readClearedOwners(prefs)

    private fun applyClearedOwners(
        editor: SharedPreferences.Editor,
        clearedOwners: Set<String>,
    ) {
        if (clearedOwners.isEmpty()) {
            editor.remove(KEY_CLEARED_OWNERS)
        } else {
            editor.putStringSet(KEY_CLEARED_OWNERS, clearedOwners)
        }
    }

    fun hasPendingClearedOwners(): Boolean =
        synchronized(lock) {
            if (isDirtyLocked()) return@synchronized false
            try {
                readClearedOwners(prefs).isNotEmpty()
            } catch (err: RuntimeException) {
                Log.w(SEARCH_STORAGE_LOG_TAG, "Failed to inspect cleared search owners: ${err.javaClass.simpleName}")
                false
            }
        }

    fun snapshotForCleanup(): List<String>? =
        synchronized(lock) {
            if (isDirtyLocked()) return@synchronized null
            val ownerNow = persistedOwnerLocked()
            baseClearedOwnersLocked().filter { it != ownerNow }
        }

    fun canDeleteRetired(retired: String): Boolean =
        synchronized(lock) {
            if (isDirtyLocked()) return@synchronized false
            val ownerNow = persistedOwnerLocked()
            retired != ownerNow && retired in baseClearedOwnersLocked()
        }

    fun commitCleanup(deleted: Set<String>): Boolean =
        synchronized(lock) {
            if (isDirtyLocked()) {
                // Never flush a dirty in-memory mMap (such as a failed clear()'s owner or cleared_owners) to disk.
                return@synchronized false
            }
            val clearedBefore = baseClearedOwnersLocked()
            val remaining = clearedBefore - deleted
            val editor = prefs.edit()
            applyClearedOwners(editor, remaining)
            if (editor.commit()) {
                confirmedClearedOwners = remaining
                true
            } else {
                // SharedPreferencesImpl mutates mMap before returning false; stay conservative until a commit succeeds.
                confirmedClearedOwners = clearedBefore
                hasDirtyInMemoryClearedOwners = true
                Log.w(SEARCH_STORAGE_LOG_TAG, "Failed to commit cleared search owner cleanup")
                false
            }
        }

    fun acquire(): Pair<String, Boolean> =
        synchronized(lock) {
            val persisted = persistedOwnerLocked()
            if (persisted != null) {
                pendingOwner = null
                persisted to true
            } else {
                val chosen = pendingOwner ?: generateOwner().also { pendingOwner = it }
                chosen to false
            }
        }

    fun ensurePersisted(owner: String): Boolean =
        synchronized(lock) {
            val persisted = persistedOwnerLocked()
            if (persisted != null) {
                pendingOwner = null
                return@synchronized persisted == owner
            }
            if (pendingOwner != owner) return@synchronized false
            val clearedBefore = baseClearedOwnersLocked()
            val editor = prefs.edit().putString(KEY_OWNER, owner)
            if (hasDirtyInMemoryClearedOwners) {
                // Prevent a recovery commit from flushing a failed clear()'s in-memory cleared_owners.
                applyClearedOwners(editor, clearedBefore)
            }
            if (editor.commit()) {
                confirmedDiskOwner = owner
                confirmedClearedOwners = clearedBefore
                failedInMemoryOwners.clear()
                hasDirtyInMemoryClearedOwners = false
                pendingOwner = null
                true
            } else {
                // Fail closed: record the unpersisted in-memory UUID so later reads never treat it as durable.
                failedInMemoryOwners += owner
                pendingOwner = null
                onRevisionBump()
                false
            }
        }

    fun clear(owner: String): Boolean =
        synchronized(lock) {
            val raw = readUuidOwner(prefs)
            val persisted = persistedOwnerLocked(raw)
            val ownsUnpersisted = persisted == null && pendingOwner == owner
            val ownsConfirmedAfterFailedClear =
                persisted == null && raw != null && raw in failedInMemoryOwners && confirmedDiskOwner == owner
            val retiresDurableOwner = persisted == owner || ownsConfirmedAfterFailedClear
            if (!retiresDurableOwner && !ownsUnpersisted) return@synchronized false
            val clearedBefore = baseClearedOwnersLocked()
            val nextOwner = generateOwner()
            val pendingCleared =
                if (retiresDurableOwner) {
                    (clearedBefore + owner) - nextOwner
                } else {
                    clearedBefore - nextOwner
                }
            val editor = prefs.edit().putString(KEY_OWNER, nextOwner)
            applyClearedOwners(editor, pendingCleared)
            if (!editor.commit()) {
                failedInMemoryOwners += nextOwner
                confirmedClearedOwners = clearedBefore
                hasDirtyInMemoryClearedOwners = true
                pendingOwner = null
                onRevisionBump()
                return@synchronized false
            }
            confirmedDiskOwner = nextOwner
            confirmedClearedOwners = pendingCleared
            failedInMemoryOwners.clear()
            hasDirtyInMemoryClearedOwners = false
            pendingOwner = null
            onRevisionBump()
            true
        }
}

/** A handle always addresses the database of the login that created it, including writes already waiting for IO. */
internal class LocalSessionSearchStorage(
    context: Context,
    private val name: String,
) {
    private class Access(
        prefs: SharedPreferences,
    ) {
        val io = Mutex()
        val revision = MutableStateFlow(0L)
        val ownerPointer = SearchOwnerPointer(prefs, this, onRevisionBump = { revision.update { it + 1 } })
    }

    private companion object {
        val stores = mutableMapOf<String, Access>()
        val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val access = synchronized(stores) { stores.getOrPut(app.getDatabasePath(name).absolutePath) { Access(prefs) } }
    val revision get() = access.revision

    @Volatile
    private var ownerPersisted: Boolean
    val owner: String

    init {
        val (resolvedOwner, alreadyPersisted) = access.ownerPointer.acquire()
        owner = resolvedOwner
        ownerPersisted = alreadyPersisted
    }

    private fun current(): Boolean = owner == readUuidOwner(prefs)

    private fun ensureOwner(): Boolean =
        if (ownerPersisted) {
            current()
        } else {
            access.ownerPointer.ensurePersisted(owner).also { persisted ->
                if (persisted) ownerPersisted = true
            }
        }

    private fun database(owner: String) = "$name.$owner.db"

    private fun hasDatabaseFiles(ownerId: String): Boolean {
        val dbName = database(ownerId)
        return app.getDatabasePath(dbName).exists() ||
            app.getDatabasePath("$dbName-wal").exists() ||
            app.getDatabasePath("$dbName-shm").exists() ||
            app.getDatabasePath("$dbName-journal").exists()
    }

    private fun removeClearedDatabases() {
        cleanupClearedSearchDatabases(
            prefs = prefs,
            lock = access,
            hasDatabaseFiles = ::hasDatabaseFiles,
            deleteDatabase = { retired -> app.deleteDatabase(database(retired)) },
            ownerPointer = access.ownerPointer,
        )
    }

    private fun hasPendingClearedOwners(): Boolean = access.ownerPointer.hasPendingClearedOwners()

    suspend fun <T> use(
        retired: T,
        action: (SQLiteDatabase) -> T,
    ): T =
        withContext(Dispatchers.IO) {
            access.io.withLock {
                if (!ensureOwner()) return@withLock retired
                if (hasPendingClearedOwners()) removeClearedDatabases()
                if (!current()) return@withLock retired
                val result =
                    SessionSearchDatabase(app, database(owner), preserveCorruptSearchDatabase).use {
                        action(it.writableDatabase)
                    }
                if (current()) result else retired
            }
        }

    fun clear() {
        if (!access.ownerPointer.clear(owner)) return
        if (!hasPendingClearedOwners()) return
        cleanupScope.launch {
            try {
                access.io.withLock { removeClearedDatabases() }
            } catch (err: RuntimeException) {
                Log.w(SEARCH_STORAGE_LOG_TAG, "Background cleared search DB cleanup failed: ${err.javaClass.simpleName}")
            }
        }
    }
}
