package app.hermes.android

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

private class TypedTestPrefs(
    private val backing: LinkedHashMap<String, Any?> = LinkedHashMap(),
) : SharedPreferences {
    fun putRaw(
        key: String,
        value: Any?,
    ) {
        backing[key] = value
    }

    fun rawSnapshot(): Map<String, Any?> = LinkedHashMap(backing)

    override fun getAll(): MutableMap<String, *> = LinkedHashMap(backing)

    override fun getString(
        key: String?,
        defValue: String?,
    ): String? {
        val value = backing[key] ?: return defValue
        if (value !is String) throw ClassCastException("Wrong type for $key: ${value::class.java}")
        return value
    }

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(
        key: String?,
        defValues: MutableSet<String>?,
    ): MutableSet<String>? {
        val value = backing[key] ?: return defValues
        if (value !is Set<*>) throw ClassCastException("Wrong type for $key")
        return (value as Set<String>).toMutableSet()
    }

    override fun getInt(
        key: String?,
        defValue: Int,
    ): Int {
        val value = backing[key] ?: return defValue
        if (value !is Int) throw ClassCastException("Wrong type for $key")
        return value
    }

    override fun getLong(
        key: String?,
        defValue: Long,
    ): Long {
        val value = backing[key] ?: return defValue
        if (value !is Long) throw ClassCastException("Wrong type for $key")
        return value
    }

    override fun getFloat(
        key: String?,
        defValue: Float,
    ): Float {
        val value = backing[key] ?: return defValue
        if (value !is Float) throw ClassCastException("Wrong type for $key")
        return value
    }

    override fun getBoolean(
        key: String?,
        defValue: Boolean,
    ): Boolean {
        val value = backing[key] ?: return defValue
        if (value !is Boolean) throw ClassCastException("Wrong type for $key")
        return value
    }

    override fun contains(key: String?): Boolean = backing.containsKey(key)

    override fun edit(): SharedPreferences.Editor =
        object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearRequested = false

            override fun putString(
                key: String?,
                value: String?,
            ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

            override fun putStringSet(
                key: String?,
                values: MutableSet<String>?,
            ): SharedPreferences.Editor = apply { if (key != null) pending[key] = values?.toSet() }

            override fun putInt(
                key: String?,
                value: Int,
            ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

            override fun putLong(
                key: String?,
                value: Long,
            ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

            override fun putFloat(
                key: String?,
                value: Float,
            ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

            override fun putBoolean(
                key: String?,
                value: Boolean,
            ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

            override fun remove(key: String?): SharedPreferences.Editor = apply { if (key != null) pending[key] = null }

            override fun clear(): SharedPreferences.Editor = apply { clearRequested = true }

            override fun commit(): Boolean {
                flush()
                return true
            }

            override fun apply() {
                flush()
            }

            private fun flush() {
                if (clearRequested) backing.clear()
                pending.forEach { (k, v) -> if (v == null) backing.remove(k) else backing[k] = v }
            }
        }

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
}

private class FakeGrantStorageBackend(
    var rawJson: String? = null,
) : StorageGrantBackend {
    val osPermissions = LinkedHashMap<String, PersistedUriPermissionState>()

    override fun loadRawJson(): String? = rawJson

    override fun saveRawJson(serialized: String): Boolean {
        rawJson = serialized
        return true
    }

    override fun persistedUriPermissions(): List<PersistedUriPermissionState> = osPermissions.values.toList()

    override fun takePersistablePermission(
        treeUri: String,
        writable: Boolean,
    ) {
        val prev = osPermissions[treeUri]
        osPermissions[treeUri] = PersistedUriPermissionState(treeUri, read = true, write = writable || prev?.write == true)
    }

    override fun releasePersistablePermission(
        treeUri: String,
        releaseRead: Boolean,
        releaseWrite: Boolean,
    ) {
        val prev = osPermissions[treeUri] ?: return
        val read = if (releaseRead) false else prev.read
        val write = if (releaseWrite) false else prev.write
        if (!read && !write) osPermissions.remove(treeUri) else osPermissions[treeUri] = prev.copy(read = read, write = write)
    }

    override fun isAllFilesAccessGranted(): Boolean = false
}

class LegacyStorageProtectionTest {
    @Test
    fun mergeSessionsPreservesHeldEditsConcurrentReceiptsAndDedupedFutureRows() {
        val liveOld =
            encodeSavedSession(
                SavedSession(
                    sid = "sid-1",
                    botProfile = "bot-a",
                    updatedAt = 100L,
                    createKey = "ck-live-old",
                    nativePending = NativeCheckpoint(admissionId = "adm-old", maybeAccepted = true),
                ),
            )
        val liveCur =
            encodeSavedSession(
                SavedSession(
                    sid = "sid-1",
                    botProfile = "bot-a",
                    updatedAt = 200L,
                    createKey = "ck-live-cur",
                    nativePending = NativeCheckpoint(admissionId = "adm-cur", maybeAccepted = true),
                ),
            )
        val heldOld =
            encodeSavedSession(
                SavedSession(
                    sid = "sid-1",
                    botProfile = "bot-a",
                    updatedAt = 90L,
                    createKey = "ck-held-old",
                    pendingText = "old unsent edit",
                ),
            ).put("heldEdit", true)
        val heldCur =
            encodeSavedSession(
                SavedSession(
                    sid = "sid-1",
                    botProfile = "bot-a",
                    updatedAt = 150L,
                    createKey = "ck-held-cur",
                    pendingText = "cur unsent edit",
                ),
            ).put("heldEdit", true)
        val heldDupOld =
            encodeSavedSession(
                SavedSession(
                    sid = "sid-1",
                    botProfile = "bot-a",
                    updatedAt = 120L,
                    createKey = "ck-held-cur",
                    pendingText = "cur unsent edit",
                ),
            ).put("heldEdit", true)
        val futureOld = JSONObject().put("future_schema", 9).put("payload", "keep")
        val futureCur = JSONObject().put("payload", "keep").put("future_schema", 9)

        val mergedRaw =
            mergeAccountPreference(
                kind = "chat",
                key = KEY_SESSIONS,
                old =
                    JSONArray()
                        .put(liveOld)
                        .put(heldOld)
                        .put(heldDupOld)
                        .put(futureOld)
                        .toString(),
                current =
                    JSONArray()
                        .put(liveCur)
                        .put(heldCur)
                        .put(futureCur)
                        .toString(),
            ) as String
        val arr = JSONArray(mergedRaw)
        val objects = (0 until arr.length()).map { arr.getJSONObject(it) }

        val admissions =
            objects
                .filter { !it.optBoolean("heldEdit") && !it.has("future_schema") }
                .mapNotNull { decodeSavedSession(it)?.nativePending?.admissionId }
                .toSet()
        assertEquals(setOf("adm-old", "adm-cur"), admissions)

        val heldKeys =
            objects
                .filter { it.optBoolean("heldEdit") }
                .map { it.getString("ck") }
        assertEquals(listOf("ck-held-cur", "ck-held-old"), heldKeys)

        val futureRows = objects.filter { it.has("future_schema") }
        assertEquals(1, futureRows.size)
        assertEquals("keep", futureRows.single().getString("payload"))
    }

    @Test
    fun mergeSessionsPreservesDisplacedNonCheckpointEditAlongsideLiveReceipt() {
        val live =
            encodeSavedSession(
                SavedSession(
                    sid = "sid-2",
                    botProfile = "bot-a",
                    updatedAt = 200L,
                    createKey = "ck-live",
                    nativePending = NativeCheckpoint(admissionId = "adm-1"),
                ),
            )
        val draftOnly =
            encodeSavedSession(
                SavedSession(
                    sid = "sid-2",
                    botProfile = "bot-a",
                    updatedAt = 250L,
                    createKey = "ck-draft",
                    pendingText = "saved draft",
                ),
            )

        val merged =
            JSONArray(
                mergeAccountPreference(
                    kind = "chat",
                    key = KEY_SESSIONS,
                    old = JSONArray().put(draftOnly).toString(),
                    current = JSONArray().put(live).toString(),
                ) as String,
            )
        val rows = (0 until merged.length()).map { merged.getJSONObject(it) }
        assertEquals(2, rows.size)
        assertEquals(1, rows.count { !it.optBoolean("heldEdit") && decodeSavedSession(it)?.nativePending?.admissionId == "adm-1" })
        assertEquals(1, rows.count { it.optBoolean("heldEdit") && it.getString("pt") == "saved draft" })
    }

    @Test
    fun mergeFailsClosedOnDifferingCorruptBackupAndUnknownLibraryArtifactKeys() {
        assertEquals(
            "same-raw",
            mergeAccountPreference("chat", "${KEY_SESSIONS_CORRUPT_BACKUP_PREFIX}123", "same-raw", "same-raw"),
        )
        assertTrue(
            runCatching {
                mergeAccountPreference("chat", "${KEY_SESSIONS_CORRUPT_BACKUP_PREFIX}123", "old-raw", "cur-raw")
            }.exceptionOrNull() is LocalDataMigrationException,
        )

        val itemOld =
            JSONArray().put(
                JSONObject()
                    .put("profile", "bot-a")
                    .put("session_id", "s1")
                    .put("id", "a1")
                    .put("timestamp_ms", 10L),
            )
        val itemCur =
            JSONArray().put(
                JSONObject()
                    .put("profile", "bot-a")
                    .put("session_id", "s1")
                    .put("id", "a2")
                    .put("timestamp_ms", 20L),
            )
        val mergedItems =
            JSONArray(
                mergeAccountPreference("library_artifacts", "bot:items_v1", itemOld.toString(), itemCur.toString()) as String,
            )
        assertEquals(2, mergedItems.length())

        val mergedDismissed =
            JSONArray(
                mergeAccountPreference(
                    "library_artifacts",
                    "bot:dismissed_v1",
                    JSONArray().put("d1").toString(),
                    JSONArray().put("d2").toString(),
                ) as String,
            )
        assertEquals(2, mergedDismissed.length())

        assertTrue(
            runCatching {
                mergeAccountPreference("library_artifacts", "bot:unknown_v1", "v1", "v2")
            }.exceptionOrNull() is LocalDataMigrationException,
        )
    }

    @Test
    fun mergeAttachmentOnlyV1DraftsUsesFilesIdentityKeyAndDoesNotCollideOnTextZero() {
        val draftA =
            PendingDraft(
                text = "",
                attachments = listOf(ComposerAttachment(id = "att-1", name = "a.png", mime = "image/png", size = 100L)),
                updatedAt = 100L,
            )
        val draftB =
            PendingDraft(
                text = "",
                attachments = listOf(ComposerAttachment(id = "att-2", name = "b.png", mime = "image/png", size = 200L)),
                updatedAt = 200L,
            )
        val expectedKeyA = "files:" + phoneTextDigest("pending-draft\u0000" + encodeDraft(draftA.copy(updatedAt = 0L)).toString()).take(32)
        val expectedKeyB = "files:" + phoneTextDigest("pending-draft\u0000" + encodeDraft(draftB.copy(updatedAt = 0L)).toString()).take(32)

        val merged =
            JSONObject(
                mergeAccountPreference(
                    kind = "chat",
                    key = KEY_DRAFT,
                    old = encodeDraft(draftA).toString(),
                    current = encodeDraft(draftB).toString(),
                ) as String,
            )
        val slots = merged.getJSONObject("slots")
        assertFalse(slots.has("text:0"))
        assertTrue(slots.has(expectedKeyA))
        assertTrue(slots.has(expectedKeyB))
    }

    @Test
    fun claimEntriesPreservesCorruptRawV2BeforeOverwritingKeySessions() {
        val corruptRaw = "{corrupt-v2-payload"
        val prefs = TypedTestPrefs()
        prefs
            .edit()
            .putString(KEY_SESSIONS, corruptRaw)
            .putString("session_id", "legacy-sid")
            .putString("last_run_id", "legacy-run")
            .commit()

        val claimed = LegacySessionData.claimEntries(prefs, prefs.all)
        val backupKey = "${KEY_SESSIONS_CORRUPT_BACKUP_PREFIX}legacy-${phoneTextDigest(corruptRaw).take(16)}"
        assertEquals(corruptRaw, claimed[backupKey])
        assertEquals("legacy-sid", JSONArray(claimed[KEY_SESSIONS] as String).getJSONObject(0).getString("sid"))

        val conflicting = prefs.all.toMutableMap().apply { put(backupKey, "different-raw") }
        assertTrue(
            runCatching { LegacySessionData.claimEntries(prefs, conflicting) }.exceptionOrNull() is LocalDataMigrationException,
        )
    }

    @Test
    fun claimEntriesFailsClosedOnWrongTypedKeySessions() {
        val prefs = TypedTestPrefs()
        prefs.putRaw(KEY_SESSIONS, 999)
        prefs.putRaw("session_id", "legacy-sid")
        val snapshot = prefs.rawSnapshot()

        assertTrue(
            runCatching { LegacySessionData.claimEntries(prefs, snapshot) }.exceptionOrNull() is LocalDataMigrationException,
        )
    }

    @Test
    fun mergeSessionsPreservesHeldEditWithoutBotProfileAndKeepsFutureFieldsWhenClearingConflictingAlias() {
        val heldWithoutBot =
            JSONObject()
                .put("sid", "sid-no-bot")
                .put("heldEdit", true)
                .put("pt", "orphan-held")
                .put("future_tag", "stay")
        val aliasOld =
            encodeSavedSession(
                SavedSession(
                    sid = "sid-a",
                    botProfile = "bot-a",
                    createKey = "ck-1",
                    unmovedDraftSlot = "pending:ck-1",
                    unmovedDraftSource = "ck-1",
                    updatedAt = 100L,
                ),
            ).put("future_ext", "preserve-a")
        val aliasCur =
            encodeSavedSession(
                SavedSession(
                    sid = "sid-b",
                    botProfile = "bot-a",
                    createKey = "ck-1",
                    unmovedDraftSlot = "pending:ck-1",
                    unmovedDraftSource = "ck-1",
                    updatedAt = 200L,
                ),
            ).put("future_ext", "preserve-b")

        val merged =
            JSONArray(
                mergeAccountPreference(
                    kind = "chat",
                    key = KEY_SESSIONS,
                    old = JSONArray().put(aliasOld).put(heldWithoutBot).toString(),
                    current = JSONArray().put(aliasCur).toString(),
                ) as String,
            )
        val rows = (0 until merged.length()).map { merged.getJSONObject(it) }
        val rowA = rows.single { it.getString("sid") == "sid-a" }
        val rowB = rows.single { it.getString("sid") == "sid-b" }
        assertFalse(rowA.has("unmovedDraftSlot"))
        assertFalse(rowA.has("unmovedDraftSource"))
        assertEquals("preserve-a", rowA.getString("future_ext"))
        assertFalse(rowB.has("unmovedDraftSlot"))
        assertFalse(rowB.has("unmovedDraftSource"))
        assertEquals("preserve-b", rowB.getString("future_ext"))

        val preservedHeld = rows.single { it.getString("sid") == "sid-no-bot" }
        assertTrue(preservedHeld.getBoolean("heldEdit"))
        assertEquals("orphan-held", preservedHeld.getString("pt"))
        assertEquals("stay", preservedHeld.getString("future_tag"))
    }

    @Test
    fun mobileStorageAccessGuardsWrongTypedPrefWithoutDeletingKey() {
        val prefs = TypedTestPrefs()
        prefs.putRaw("folders_v1", 42)
        val ctx =
            object : ContextWrapper(null) {
                override fun getApplicationContext(): Context = this

                override fun getContentResolver(): ContentResolver? = null

                override fun getSharedPreferences(
                    name: String,
                    mode: Int,
                ): SharedPreferences = prefs
            }
        val backend = AndroidStorageGrantBackend(ctx)
        assertTrue(runCatching { backend.loadRawJson() }.exceptionOrNull() is IllegalStateException)
        assertEquals(42, prefs.rawSnapshot()["folders_v1"])

        val manager = MultiFolderStorageManager(backend)
        assertTrue(manager.listFolders("owner", "bot").isEmpty())
        assertTrue(runCatching { manager.downgradeFolderToReadOnly("id-1") }.isFailure)
        assertTrue(runCatching { manager.revokeFolder("id-1") }.isFailure)
        assertTrue(runCatching { manager.reconcile("owner", "bot") }.isFailure)
        assertEquals(42, prefs.rawSnapshot()["folders_v1"])
    }

    @Test
    fun mobileStorageAccessSingleBadRowDoesNotBlindSiblingAndPreservesUnparsedRow() {
        val grantA =
            PersistedFolderGrant(
                id = "grant-a",
                owner = "owner-1",
                profile = "bot-a",
                treeUri = "content://provider/tree/a",
                label = "Folder A",
                writable = true,
                siteKey = "https://example.invalid",
                grantedAt = Instant.parse("2026-06-01T00:00:00Z"),
            )
        val futureOtherUri = JSONObject().put("future_schema", 9).put("tree_uri", "content://provider/tree/future")
        val backend = FakeGrantStorageBackend(JSONArray().put(grantA.toJson()).put(futureOtherUri).toString())
        backend.takePersistablePermission(grantA.treeUri, writable = true)
        val manager = MultiFolderStorageManager(backend)

        assertEquals(listOf("grant-a"), manager.listFolders("owner-1", "bot-a").map { it.id })

        val reconciled = manager.reconcile("owner-1", "bot-a")
        assertEquals(listOf("grant-a"), reconciled.activeFolders.map { it.id })

        val downgraded = manager.downgradeFolderToReadOnly("grant-a")
        assertEquals(false, downgraded?.writable)
        val afterDowngrade = JSONArray(backend.rawJson)
        assertEquals(2, afterDowngrade.length())
        assertEquals(9, afterDowngrade.getJSONObject(1).getInt("future_schema"))

        assertTrue(manager.revokeFolder("grant-a"))
        val afterRevoke = JSONArray(backend.rawJson)
        assertEquals(1, afterRevoke.length())
        assertEquals(9, afterRevoke.getJSONObject(0).getInt("future_schema"))
        assertFalse(backend.osPermissions.containsKey(grantA.treeUri))

        // Corrupt row without tree_uri prevents releasing OS permission prematurely.
        val missingUriRow = JSONObject().put("corrupt", true)
        backend.rawJson = JSONArray().put(grantA.toJson()).put(missingUriRow).toString()
        backend.takePersistablePermission(grantA.treeUri, writable = true)
        assertTrue(manager.revokeFolder("grant-a"))
        assertEquals(1, JSONArray(backend.rawJson).length())
        assertTrue(backend.osPermissions.containsKey(grantA.treeUri))

        // Non-array corrupt ledger still fails closed without modifying raw storage.
        backend.rawJson = "damaged"
        assertTrue(runCatching { manager.downgradeFolderToReadOnly("grant-a") }.isFailure)
        assertTrue(runCatching { manager.revokeFolder("grant-a") }.isFailure)
        assertTrue(runCatching { manager.reconcile("owner-1", "bot-a") }.isFailure)
        assertEquals("damaged", backend.rawJson)
    }

    @Test
    fun dashboardServerStoreHandlesWrongTypedPrefsWithoutCrashingOrDeletingData() {
        val lanHttp = DashboardServer("http://192.168.1.10/".toHttpUrl())
        val httpsServer = DashboardServer("https://example.invalid/".toHttpUrl())

        val prefs = TypedTestPrefs()
        prefs.putRaw("confirmed_http", 123)
        prefs.putRaw("servers", "${lanHttp.originKey}\n${httpsServer.originKey}")
        prefs.putRaw("active", true)
        prefs.putRaw("label.${httpsServer.originKey}", setOf("bad"))
        prefs.putRaw("last-provider.${httpsServer.originKey}", 99L)
        val before = prefs.rawSnapshot()

        val store = DashboardServerStore(prefs)
        assertFalse(store.isHttpConfirmed(lanHttp))
        assertEquals(listOf(httpsServer), store.servers)
        assertNull(store.active)
        assertNull(store.label(httpsServer))
        assertNull(store.lastProvider(httpsServer))
        assertEquals(before, prefs.rawSnapshot())

        val badServersPrefs = TypedTestPrefs()
        badServersPrefs.putRaw("servers", 7)
        val beforeBadServers = badServersPrefs.rawSnapshot()
        assertTrue(DashboardServerStore(badServersPrefs).servers.isEmpty())
        assertEquals(beforeBadServers, badServersPrefs.rawSnapshot())
    }
}
