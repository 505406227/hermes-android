package app.hermes.android

import android.annotation.SuppressLint
import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

// Older Android releases expose close() without implementing AutoCloseable. Both .use sites need the interface.
private class SessionSearchDatabase(
    context: Context,
    name: String,
    errorHandler: DatabaseErrorHandler? = null,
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
    if (!prefs.edit().putString("owner", owner).commit()) throw LocalDataMigrationException()
}

/** A handle always addresses the database of the login that created it, including writes already waiting for IO. */
internal class LocalSessionSearchStorage(
    context: Context,
    private val name: String,
) {
    private class Access {
        val io = Mutex()
        val revision = MutableStateFlow(0L)
        var verifiedFilesFor: String? = null
    }

    private companion object {
        val stores = mutableMapOf<String, Access>()
    }

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val access = synchronized(stores) { stores.getOrPut(app.getDatabasePath(name).absolutePath) { Access() } }
    val revision get() = access.revision

    @SuppressLint("ApplySharedPref")
    val owner: String =
        synchronized(access) {
            prefs.getString("owner", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("owner", it).commit() }
        }

    private fun current(): Boolean = owner == prefs.getString("owner", null)

    private fun database(owner: String) = "$name.$owner.db"

    private fun removeOldDatabases() {
        val ownerNow = prefs.getString("owner", null) ?: return
        if (access.verifiedFilesFor == ownerNow) return
        val databasePattern = Regex("${Regex.escape(name)}\\.[a-f0-9-]{36}\\.db")
        val stale = app.databaseList().filter { databasePattern.matches(it) && it != database(ownerNow) }
        if (stale.all(app::deleteDatabase)) access.verifiedFilesFor = ownerNow
    }

    suspend fun <T> use(
        retired: T,
        action: (SQLiteDatabase) -> T,
    ): T =
        withContext(Dispatchers.IO) {
            access.io.withLock {
                if (!current()) return@withLock retired
                removeOldDatabases()
                val result = SessionSearchDatabase(app, database(owner)).use { action(it.writableDatabase) }
                if (current()) result else retired
            }
        }

    @SuppressLint("ApplySharedPref")
    fun clear() {
        synchronized(access) {
            if (!current()) return
            prefs.edit().putString("owner", UUID.randomUUID().toString()).commit()
            access.revision.update { it + 1 }
        }
        CoroutineScope(Dispatchers.IO).launch { access.io.withLock { removeOldDatabases() } }
    }
}
