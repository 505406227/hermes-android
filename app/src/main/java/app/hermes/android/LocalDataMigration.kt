package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

internal fun accountPreferenceName(
    feature: String,
    account: UUID,
): String = "mo.$feature.$account"

internal fun Context.accountPreferences(
    feature: String,
    accountKey: String,
): SharedPreferences =
    getSharedPreferences(accountPreferenceName(feature, UUID.nameUUIDFromBytes(accountKey.encodeToByteArray())), Context.MODE_PRIVATE)

internal class LocalDataMigrationException(
    message: String = "本机数据未能完整保存，原有数据已保留，请检查手机存储后重试。",
) : IOException(message)

internal class LocalDataMigration(
    context: Context,
) {
    private val app = context.applicationContext
    private val index = prefs("mo_dashboard_local_spaces")

    private fun prefs(name: String): SharedPreferences {
        val raw = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        // Enumeration and pruning must see the same published draft table as the live account.
        return if (name.startsWith("mo.chat.") || name == SHARE_INBOX) ChatPreferences.of(raw) else raw
    }

    /** The last credential (and the old inference based on it) never identified the author of shared drafts. */
    fun discardLegacyLoginHint() {
        val old = prefs("mo")
        if (old.contains("cookies")) old.edit().remove("cookies").apply()
        if (index.contains("legacy-owner")) index.edit().remove("legacy-owner").apply()
    }

    fun open(
        origin: HttpUrl,
        account: NativeAccountIdentity,
        upgradeOwner: NativeAccountIdentity? = null,
    ): AccountStorageScope =
        synchronized(index) {
            val scope = AccountStorageScope.forAccount(origin, account)
            val old = requireNotNull(scope.previousIdentity)
            // Only a persisted credential from before the upgrade can nominate a claimant.
            // A new sign-in with the same subject never proves ownership of the old files.
            if (account == upgradeOwner && index.contains(old) && !index.contains(PREVIOUS_OWNER + old)) {
                saveIndex(PREVIOUS_OWNER + old, scope.identity)
            }
            when (index.getString(scope.identity, null)) {
                LEGACY_IMPORTED -> scope.recovering()
                RECOVERED -> scope.recovered()
                null -> scope.also { saveIndex(it.identity, PRIMARY) }
                PRIMARY -> scope
                else -> throw LocalDataMigrationException()
            }
        }

    fun openCompanionTermux(
        endpoint: TermuxEndpointValidation.Accepted,
        account: NativeAccountIdentity,
    ): AccountStorageScope =
        synchronized(index) {
            val scope = AccountStorageScope.forCompanionTermux(endpoint, account)
            when (index.getString(scope.identity, null)) {
                null -> scope.also { saveIndex(it.identity, PRIMARY) }
                PRIMARY -> scope
                else -> throw LocalDataMigrationException()
            }
        }

    internal fun <T> withMigrationLock(block: () -> T): T = synchronized(index) { block() }

    internal fun migratedSourceScopes(scope: AccountStorageScope): List<AccountStorageScope> =
        synchronized(index) {
            if (index.getString(scope.identity, null) != RECOVERED || scope.key != scope.recovered().key) {
                return@synchronized emptyList()
            }
            val raw = index.getString(RECOVERED_SOURCES + scope.identity, null) ?: return@synchronized emptyList()
            val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return@synchronized emptyList()
            val recorded =
                buildSet {
                    for (i in 0 until arr.length()) {
                        val value = arr.opt(i) as? String
                        if (value.isNullOrBlank()) return@synchronized emptyList()
                        add(value)
                    }
                }
            if (recorded.isEmpty()) return@synchronized emptyList()
            val allowed =
                buildList {
                    add(AccountStorageScope.registered(scope.identity))
                    add(scope.recovering())
                    previousAccount(scope)?.let { prev ->
                        add(prev)
                        add(prev.recovering())
                        add(prev.recovered())
                    }
                }
            allowed
                .filter {
                    it.key in recorded &&
                        it.key != scope.key &&
                        it.key != scope.legacyImport().key &&
                        !it.key.endsWith("-imported")
                }.distinctBy { it.key }
        }

    internal fun activeBotAvatarDir(scope: AccountStorageScope): File? =
        synchronized(index) {
            val portal = accountPortal(scope)
            val login = prefs(portal.file("bot-profiles")).all["login"] as? String ?: return@synchronized null
            if (!uuidPattern.matches(login)) return@synchronized null
            File(app.filesDir, "bot-avatars/${portal.hash}/$login")
        }

    internal fun migrationState(scope: AccountStorageScope): String? = synchronized(index) { index.getString(scope.identity, null) }

    internal fun namespacePrefMap(
        scope: AccountStorageScope,
        existingNames: Set<String>,
    ): Map<String, String> = accountPortal(scope).stores(existingNames)

    internal fun readPrefSnapshot(prefName: String): Map<String, Any?>? =
        synchronized(index) {
            try {
                prefs(prefName).all
            } catch (_: Exception) {
                null
            }
        }

    internal fun previousAccount(scope: AccountStorageScope): AccountStorageScope? =
        synchronized(index) {
            val id = scope.previousIdentity ?: return@synchronized null
            if (index.getString(PREVIOUS_OWNER + id, null) != scope.identity) return@synchronized null
            AccountStorageScope.registered(id)
        }

    // Never import the historical unlabelled shared store or a shadow that incorporated it.
    private fun claimSources(scope: AccountStorageScope): List<AccountStorageScope> {
        val state = index.getString(scope.identity, null)
        if (state == LEGACY_IMPORTED && scope.key == scope.recovering().key) {
            return listOf(AccountStorageScope.registered(scope.identity))
        }
        if (state != PRIMARY || scope.key != scope.identity) return emptyList()
        val previous = previousAccount(scope) ?: return emptyList()
        return when (index.getString(previous.identity, null)) {
            PRIMARY -> listOf(previous)
            RECOVERED -> listOf(previous.recovered())
            LEGACY_IMPORTED -> listOf(previous, previous.recovering())
            else -> emptyList()
        }
    }

    fun canClaimLegacy(scope: AccountStorageScope): Boolean =
        synchronized(index) {
            try {
                val sources = claimSources(scope).map(::accountPortal)
                if (sources.isEmpty()) return@synchronized false
                val searches = sources.mapNotNull(::searchFile)
                val names = preferenceNames()
                searches.isNotEmpty() ||
                    sources.any { source ->
                        source.stores(names).values.any { prefs(it).all.isNotEmpty() }
                    }
            } catch (_: Exception) {
                // A damaged legacy inventory cannot decide whether the current account may open.
                false
            }
        }

    /**
     * Called after stopping the live account. Only the last commit publishes the destination.
     * A failed attempt leaves both source spaces readable, and rebuilding staging is idempotent.
     */
    fun claimLegacy(scope: AccountStorageScope) {
        synchronized(index) {
            val state = index.getString(scope.identity, null)
            if (state == RECOVERED) return
            val previous = claimSources(scope)
            if (previous.isEmpty()) {
                throw LocalDataMigrationException("当前账号无法确认这份旧数据的归属，已隔离保存在本机。")
            }
            val destination = accountPortal(scope.recovered())
            val sources = (previous + scope).map(::accountPortal)
            try {
                val names = preferenceNames()

                fun snapshot(files: Set<String>) =
                    sources.associateWith { source ->
                        source.stores(files).mapValues { (_, name) -> prefs(name).all }
                    }
                val original = snapshot(names)
                val expected = mutableMapOf<String, MutableMap<String, Any?>>()
                for ((source, stores) in original) {
                    for ((kind, values) in stores) {
                        val entries = expected.getOrPut(kind) { linkedMapOf() }
                        val rows = if (kind == "chat") LegacySessionData.claimEntries(prefs(source.chat), values) else values
                        for ((oldKey, value) in rows) {
                            val key = source.rekey(kind, oldKey, destination)
                            val moved = source.migrateValue(kind, oldKey, value, destination)
                            entries[key] = mergeAccountPreference(kind, key, entries[key], moved)
                        }
                    }
                }
                // Also clear files left by an interrupted attempt whose source disappeared before retry.
                for (kind in expected.keys + destination.stores(names).keys) {
                    val wanted = expected[kind].orEmpty()
                    val target = prefs(destination.file(kind))
                    val editor = target.edit().clear()
                    for ((key, value) in wanted) editor.putValue(key, value)
                    if (!editor.commit() || target.all != wanted) throw LocalDataMigrationException()
                }
                copyAvatars(sources, destination)
                val searches = sources.mapNotNull(::searchFile)
                copySearchIndex(app, searches, destination.search)
                val expectedIds =
                    retainedComposerAttachmentIds(expected["chat"].orEmpty()) +
                        retainedPendingCameraCaptureAttachmentIds(expected["chat"].orEmpty()) +
                        groupAttachmentIds(expected["groups"].orEmpty()) +
                        workroomAttachmentIds(expected["workrooms"].orEmpty()) +
                        rewindAttachmentIds(expected["rewind_recovery"].orEmpty())
                if (attachmentIds(destination) != expectedIds) throw LocalDataMigrationException()
                if (snapshot(preferenceNames()) != original) {
                    throw LocalDataMigrationException("认领期间本机数据发生了变化，两份原件均已保留，请重试。")
                }
                saveRecovered(scope, (previous + scope).map { it.key })
            } catch (failure: LocalDataMigrationException) {
                throw failure
            } catch (_: Exception) {
                throw LocalDataMigrationException()
            }
        }
    }

    /** Includes the original unclaimed files, explicit external shares, and every registered account. */
    fun retainedAttachmentIds(): Set<String> =
        synchronized(index) {
            buildSet {
                addAll(retainedComposerAttachmentIds(prefs(SHARE_INBOX).all))
                addAll(retainedPendingCameraCaptureAttachmentIds(prefs(SHARE_INBOX).all))
                addAll(retainedComposerAttachmentIds(prefs("mo_prefs").all))
                addAll(retainedPendingCameraCaptureAttachmentIds(prefs("mo_prefs").all))
                for (id in index.all.keys) {
                    if (!id.startsWith("account-")) continue
                    val primary = AccountStorageScope.registered(id)
                    addAll(attachmentIds(accountPortal(primary)))
                    if (index.getString(id, null) in setOf(LEGACY_IMPORTED, RECOVERED)) {
                        addAll(attachmentIds(accountPortal(primary.legacyImport())))
                        addAll(attachmentIds(accountPortal(primary.recovering())))
                        addAll(attachmentIds(accountPortal(primary.recovered())))
                    }
                }
                // Protect unidentified historical feature files too, even when their owner cannot be claimed.
                for (name in preferenceNames()) {
                    when {
                        name.startsWith("mo.chat.") -> {
                            val chatAll = prefs(name).all
                            addAll(retainedComposerAttachmentIds(chatAll))
                            addAll(retainedPendingCameraCaptureAttachmentIds(chatAll))
                        }
                        GROUP_FILE.matches(name) -> addAll(groupAttachmentIds(prefs(name).all))
                        WORKROOM_FILE.matches(name) -> addAll(workroomAttachmentIds(prefs(name).all))
                        REWIND_FILE.matches(name) -> addAll(rewindAttachmentIds(prefs(name).all))
                    }
                }
            }
        }

    private fun attachmentIds(portal: PortalFiles): Set<String> {
        val chatAll = prefs(portal.chat).all
        return retainedComposerAttachmentIds(chatAll) +
            retainedPendingCameraCaptureAttachmentIds(chatAll) +
            groupAttachmentIds(prefs(portal.file("groups")).all) +
            workroomAttachmentIds(prefs(portal.file("workrooms")).all) +
            rewindAttachmentIds(prefs(portal.file("rewind_recovery")).all)
    }

    private fun preferenceNames(): Set<String> {
        val directory = File(app.dataDir, "shared_prefs")
        if (!directory.exists()) return emptySet()
        return (directory.list() ?: throw LocalDataMigrationException())
            .mapNotNullTo(mutableSetOf()) { name ->
                val xml = name.removeSuffix(".bak")
                if (xml.endsWith(".xml")) xml.removeSuffix(".xml") else null
            }
    }

    private fun searchFile(source: PortalFiles): File? {
        val owner = prefs(source.search).all["owner"] ?: return null
        if (owner !is String || !uuidPattern.matches(owner)) throw LocalDataMigrationException()
        return app.getDatabasePath("${source.search}.$owner.db").takeIf { it.isFile }
    }

    private fun copyAvatars(
        sources: List<PortalFiles>,
        destination: PortalFiles,
    ) {
        val login = prefs(destination.file("bot-profiles")).getString("login", null) ?: return
        require(uuidPattern.matches(login))
        val folder = File(app.filesDir, "bot-avatars/${destination.hash}/$login")
        val copied = mutableSetOf<String>()
        for (source in sources) {
            val sourceLogin = prefs(source.file("bot-profiles")).getString("login", null) ?: continue
            require(uuidPattern.matches(sourceLogin))
            val originals = File(app.filesDir, "bot-avatars/${source.hash}/$sourceLogin")
            if (!originals.exists()) continue
            for (avatar in originals.listFiles() ?: throw LocalDataMigrationException()) {
                if (!avatar.isFile || avatar.extension != "png" || !nativeProfileName.matches(avatar.nameWithoutExtension)) continue
                val target = File(folder, avatar.name)
                if (copied.add(avatar.name)) {
                    if (!folder.isDirectory && !folder.mkdirs()) throw LocalDataMigrationException()
                    avatar.copyTo(target, overwrite = true)
                }
                if (!avatar.readBytes().contentEquals(target.readBytes())) throw conflictingLegacyData()
            }
        }
        // Only this unpublished staging folder can contain leftovers from a previously interrupted copy.
        if (folder.isDirectory) {
            for (previous in folder.listFiles() ?: throw LocalDataMigrationException()) {
                if (previous.extension == "png" && previous.name !in copied && !previous.delete()) throw LocalDataMigrationException()
            }
        }
    }

    private fun saveRecovered(
        scope: AccountStorageScope,
        sourceKeys: List<String>,
    ) {
        val stateKey = scope.identity
        val sourcesKey = RECOVERED_SOURCES + scope.identity
        val oldState = index.getString(stateKey, null)
        val oldSources = index.getString(sourcesKey, null)
        val payload = JSONArray(sourceKeys.distinct()).toString()
        val committed =
            index
                .edit()
                .putString(stateKey, RECOVERED)
                .putString(sourcesKey, payload)
                .commit()
        if (!committed) {
            index
                .edit()
                .putString(stateKey, oldState)
                .putString(sourcesKey, oldSources)
                .commit()
            throw LocalDataMigrationException()
        }
    }

    private fun saveIndex(
        name: String,
        value: String,
    ) {
        val old = index.getString(name, null)
        if (!index.edit().putString(name, value).commit()) {
            // Android updates the in-memory view before reporting a failed disk write.
            index.edit().putString(name, old).commit()
            throw LocalDataMigrationException()
        }
    }

    companion object {
        const val SHARE_INBOX = "mo_dashboard_shared_inbox"

        private const val PREVIOUS_OWNER = "previous-owner:"
        private const val RECOVERED_SOURCES = "recovered-sources:"
        private const val PRIMARY = "primary"
        private const val LEGACY_IMPORTED = "imported"
        private const val RECOVERED = "recovered"
        private val uuidPattern = Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
        private val GROUP_FILE = Regex("mo\\.groups\\.$uuidPattern")
        private val WORKROOM_FILE = Regex("mo\\.workrooms\\.$uuidPattern")
        private val REWIND_FILE = Regex("mo\\.rewind_recovery\\.$uuidPattern")

        private fun accountPortal(scope: AccountStorageScope) =
            PortalFiles(scope.key, scope.chatFile, scope.avatarFile, scope.searchDatabaseName)
    }
}

private data class PortalFiles(
    val key: String,
    val chat: String,
    val avatars: String,
    val search: String,
) {
    val hash: UUID = UUID.nameUUIDFromBytes(key.encodeToByteArray())
    private val branchPrefix = "mo.branches.${key.replace('/', '_')}."

    fun file(kind: String): String =
        when {
            kind == "chat" -> chat
            kind == "avatars" -> avatars
            kind.startsWith("branch:") -> branchPrefix + kind.substringAfter(':')
            kind.startsWith("log:") -> "mo.groups.log.$hash." + kind.substringAfter(':')
            kind.startsWith("workspace:") -> "mo.workspaces.$hash." + kind.substringAfter(':')
            else -> accountPreferenceName(kind, hash)
        }

    fun stores(names: Set<String>): Map<String, String> =
        buildMap {
            for (kind in SIMPLE_STORES) put(kind, file(kind))
            for (name in names) {
                when {
                    name.startsWith(branchPrefix) -> put("branch:" + name.removePrefix(branchPrefix), name)
                    name.startsWith("mo.groups.log.$hash.") -> put("log:" + name.removePrefix("mo.groups.log.$hash."), name)
                    name.startsWith("mo.workspaces.$hash.") -> put("workspace:" + name.removePrefix("mo.workspaces.$hash."), name)
                }
            }
        }

    fun migrateValue(
        kind: String,
        entry: String,
        value: Any?,
        target: PortalFiles,
    ): Any? =
        when {
            kind == "rewind_recovery" -> {
                val raw = JSONObject(value as String)
                val record = PendingRewindResend.decode(raw) ?: throw LocalDataMigrationException()
                if (record.accountKey != key || record.key.rewindSlot != entry) throw LocalDataMigrationException()
                // Keep the submission id, uncertain phase and any fields introduced by another version.
                raw.put("account_key", target.key).toString()
            }
            kind == "chat" && entry == KEY_PENDING_CAMERA_CAPTURES ->
                migratePendingCameraCapturesValue(value, fromAccountKey = key, toAccountKey = target.key)
            else -> value
        }

    fun rekey(
        kind: String,
        entry: String,
        target: PortalFiles,
    ): String =
        when {
            kind == "readingPositions" -> entry.replaceFirst(readingPositionPrefix(key), readingPositionPrefix(target.key))
            kind in setOf("chat", "library_artifacts") && entry.startsWith(botPreferencePrefix(key)) ->
                botPreferencePrefix(target.key) + entry.removePrefix(botPreferencePrefix(key))
            kind == "chat" && entry in listOf("mo_current_room:$key", "mo_current_editor:$key") ->
                entry.substringBefore(':') + ":" +
                    target.key
            else -> entry
        }

    companion object {
        // Calendar registration stays with the stable identity, independent of the published storage key.
        private val SIMPLE_STORES =
            listOf(
                "chat",
                "avatars",
                "bot-profiles",
                "groups",
                "groups.index",
                "groups.history",
                "workrooms",
                "results",
                "workspaces",
                "listening",
                "shelves",
                "templates",
                "personalAccess",
                "readingPositions",
                "routineReplyDrafts",
                "subagentScrollAnchors",
                "deniedPhysicalSessions",
                "library_artifacts",
                "sessionDirectoryAccess",
                "sessionChoiceReviews",
                "scheduledDrafts",
                "rewind_recovery",
            )
    }
}

internal fun migratePendingCameraCapturesValue(
    value: Any?,
    fromAccountKey: String,
    toAccountKey: String,
): String {
    val raw = value as? String ?: throw LocalDataMigrationException()
    val array =
        try {
            JSONArray(raw)
        } catch (_: Exception) {
            throw LocalDataMigrationException()
        }
    for (i in 0 until array.length()) {
        val row = array.opt(i) as? JSONObject ?: throw LocalDataMigrationException()
        val requestId = row.opt("requestId") as? String
        val captureUri = row.opt("captureUri") as? String
        val targetSlot = row.opt("targetSlot") as? String
        if (requestId.isNullOrBlank() || captureUri.isNullOrBlank() || targetSlot.isNullOrBlank()) {
            throw LocalDataMigrationException()
        }
        if (row.has("stagedAttachment") && !row.isNull("stagedAttachment")) {
            val staged = row.opt("stagedAttachment") as? JSONObject ?: throw LocalDataMigrationException()
            val decoded = runCatching { decodeComposerAttachments(JSONArray().put(staged)).singleOrNull() }.getOrNull()
            if (decoded == null) throw LocalDataMigrationException()
        }
        if (row.has("accountKey") && !row.isNull("accountKey")) {
            val owner = row.opt("accountKey") as? String ?: throw LocalDataMigrationException()
            if (owner == fromAccountKey) {
                row.put("accountKey", toAccountKey)
            }
        }
    }
    return array.toString()
}

internal fun conflictingLegacyData() = LocalDataMigrationException("旧数据与当前账号中已有的记录冲突，两份数据均已保留。")

private fun SharedPreferences.Editor.putValue(
    key: String,
    value: Any?,
) {
    when (value) {
        is String -> putString(key, value)
        is Int -> putInt(key, value)
        is Long -> putLong(key, value)
        is Boolean -> putBoolean(key, value)
        is Float -> putFloat(key, value)
        is Set<*> -> putStringSet(key, value.map { it as String }.toSet())
        else -> throw LocalDataMigrationException()
    }
}

private fun rewindAttachmentIds(values: Map<String, *>): Set<String> =
    buildSet {
        for (raw in values.values) {
            val ids = JSONObject(raw as String).getJSONArray("attachment_ids")
            for (i in 0 until ids.length()) add((ids.get(i) as String).also { require(it.isNotBlank()) })
        }
    }

private fun groupAttachmentIds(values: Map<String, *>): Set<String> =
    buildSet {
        for ((key, value) in values) {
            if (!key.startsWith("send:")) continue
            val intent = JSONObject(value as String)
            if (intent.has("files")) decodeComposerAttachments(intent.getJSONArray("files")).mapTo(this) { it.id }
        }
    }

internal fun workroomAttachmentIds(values: Map<String, *>): Set<String> =
    buildSet {
        fun collect(files: JSONArray) {
            decodeComposerAttachments(files).mapTo(this) { it.id }
        }

        fun review(row: JSONObject) {
            if (row.has("files")) collect(row.getJSONArray("files"))
        }
        for ((key, value) in values) {
            when {
                key.startsWith("files:") || key.startsWith("originals:") -> collect(JSONArray(value as String))
                key.startsWith("reviewInput:") -> review(JSONObject(value as String))
                key.startsWith("reviews:") -> {
                    val rows = JSONArray(value as String)
                    for (i in 0 until rows.length()) review(rows.getJSONObject(i))
                }
            }
        }
    }

/** Older indexes used a single preference slot, then JSON rows with a shared draft slot. */
internal object LegacySessionData {
    private const val SESSION = "session_id"
    private const val LAST_RUN = "last_run_id"

    fun hasSingleSlot(prefs: SharedPreferences): Boolean = prefs.contains(SESSION) || prefs.contains(LAST_RUN)

    fun readSingleSlot(
        prefs: SharedPreferences,
        now: Long,
    ): SavedSession? {
        val sid = prefs.readStringOrQuarantine(SESSION, null)?.takeIf(String::isNotBlank) ?: return null
        var lastRunCorrupt = false
        val lastRun =
            if (prefs is ChatPreferences) {
                prefs.peekRawStringNoQuarantine(LAST_RUN) { lastRunCorrupt = true }
            } else {
                try {
                    prefs.getString(LAST_RUN, null)
                } catch (_: ClassCastException) {
                    lastRunCorrupt = true
                    null
                }
            }
        return SavedSession(sid = sid, localArchive = lastRunCorrupt || !lastRun.isNullOrBlank(), updatedAt = now)
    }

    fun claimEntries(
        prefs: SharedPreferences,
        values: Map<String, *>,
    ): Map<String, *> {
        val index = readSavedSessionIndex(prefs, now = 0)
        if (!index.hasLegacyKeys && index.legacyArchiveDraftSlots.isEmpty()) return values
        val records = values.toMutableMap()
        if (index.source == SavedSessionSource.LEGACY) {
            val run = records.remove(LAST_RUN) as? String
            records.remove(SESSION)
            val row = encodeSavedSession(index.entries.single())
            if (!run.isNullOrBlank()) row.put("rid", run)
            val arr = JSONArray().put(row)
            index.preservedUnparsedV2Rows.forEach { arr.put(it) }
            if (index.hasCorruptRawV2) {
                val corruptRaw = index.corruptRawV2 ?: throw conflictingLegacyData()
                val backupKey = "${KEY_SESSIONS_CORRUPT_BACKUP_PREFIX}legacy-${phoneTextDigest(corruptRaw).take(16)}"
                val existing = records[backupKey]
                if (existing != null && existing != corruptRaw) throw conflictingLegacyData()
                records[backupKey] = corruptRaw
            }
            records[KEY_SESSIONS] = arr.toString()
        }
        // Split in the original namespace: an archive must never move the other source's native draft on first open.
        for ((from, to) in index.legacyArchiveDraftSlots) {
            val marker = "mo_archive_split:$to"
            if (marker in records) continue
            for ((source, target) in ComposerDraftStore.archivePreferenceMoves(from, to)) {
                val unsplit = records.remove(source) ?: continue
                records[target] = mergeAccountPreference("chat", target, records[target], unsplit)
            }
            records[marker] = true
        }
        return records
    }

    fun clearSingleSlot(editor: SharedPreferences.Editor) {
        editor.remove(SESSION).remove(LAST_RUN)
    }

    fun isArchive(row: JSONObject): Boolean = row.optBoolean("archivedRun") || usesUnsplitDraftSlot(row)

    // Rows written with the boolean marker already have separate native and archive draft slots.
    fun usesUnsplitDraftSlot(row: JSONObject): Boolean = !(row.opt("rid") as? String).isNullOrBlank()
}
