package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private class StrictInMemoryPrefs(
    private val initial: Map<String, Any?> = emptyMap(),
    private val onCommit: (() -> Boolean)? = null,
) : SharedPreferences {
    private val data = LinkedHashMap<String, Any?>(initial)

    override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

    override fun getString(
        key: String?,
        defValue: String?,
    ): String? {
        val value = data[key] ?: return defValue
        if (value !is String) throw ClassCastException("Expected String for $key")
        return value
    }

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(
        key: String?,
        defValues: MutableSet<String>?,
    ): MutableSet<String>? {
        val value = data[key] ?: return defValues
        if (value !is Set<*>) throw ClassCastException("Expected Set for $key")
        return (value as Set<String>).toMutableSet()
    }

    override fun getInt(
        key: String?,
        defValue: Int,
    ): Int {
        val value = data[key] ?: return defValue
        if (value !is Int) throw ClassCastException("Expected Int for $key")
        return value
    }

    override fun getLong(
        key: String?,
        defValue: Long,
    ): Long {
        val value = data[key] ?: return defValue
        if (value !is Long) throw ClassCastException("Expected Long for $key")
        return value
    }

    override fun getFloat(
        key: String?,
        defValue: Float,
    ): Float {
        val value = data[key] ?: return defValue
        if (value !is Float) throw ClassCastException("Expected Float for $key")
        return value
    }

    override fun getBoolean(
        key: String?,
        defValue: Boolean,
    ): Boolean {
        val value = data[key] ?: return defValue
        if (value !is Boolean) throw ClassCastException("Expected Boolean for $key")
        return value
    }

    override fun contains(key: String?): Boolean = data.containsKey(key)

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
                if (onCommit != null && !onCommit.invoke()) return false
                flush()
                return true
            }

            override fun apply() {
                flush()
            }

            private fun flush() {
                if (clearRequested) data.clear()
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
}

private class CleanerTestContext(
    private val rootDir: File,
    private val deletePrefAction: (String, File) -> Boolean = { _, xml -> xml.delete() },
) : ContextWrapper(null) {
    val stores = LinkedHashMap<String, StrictInMemoryPrefs>()
    val deletedPrefCalls = mutableListOf<String>()

    override fun getApplicationContext(): Context = this

    override fun getDataDir(): File = rootDir

    override fun getFilesDir(): File = File(rootDir, "files").also { it.mkdirs() }

    override fun getCacheDir(): File = File(rootDir, "cache").also { it.mkdirs() }

    override fun getPackageName(): String = "app.hermes.android.test"

    override fun getSharedPreferences(
        name: String,
        mode: Int,
    ): SharedPreferences = stores.getOrPut(name) { StrictInMemoryPrefs() }

    override fun deleteSharedPreferences(name: String): Boolean {
        deletedPrefCalls += name
        val xml = File(File(rootDir, "shared_prefs"), "$name.xml")
        return deletePrefAction(name, xml)
    }

    fun writePrefXml(
        name: String,
        values: Map<String, Any?>,
    ): File {
        val prefs = stores.getOrPut(name) { StrictInMemoryPrefs() }
        val editor = prefs.edit().clear()
        values.forEach { (k, v) ->
            when (v) {
                is String -> editor.putString(k, v)
                is Int -> editor.putInt(k, v)
                is Long -> editor.putLong(k, v)
                is Boolean -> editor.putBoolean(k, v)
                is Float -> editor.putFloat(k, v)
            }
        }
        check(editor.commit())
        val dir = File(rootDir, "shared_prefs").also { it.mkdirs() }
        return File(dir, "$name.xml").also { it.writeText("<map><string name=\"k\">v</string></map>") }
    }
}

private class RecordingSearchDb(
    private val previewCount: Int = 2,
    private val bodyCount: Int = 3,
) : SessionSearchDb {
    val deleteCalls = mutableListOf<String>()

    override fun rawQuery(
        sql: String,
        selectionArgs: Array<String>?,
    ): SearchRowCursor {
        val count = if ("transcript_previews" in sql) previewCount else bodyCount
        return object : SearchRowCursor {
            private var pos = -1
            override val columnCount: Int = 1
            override val position: Int get() = pos

            override fun moveToFirst(): Boolean {
                pos = 0
                return true
            }

            override fun moveToNext(): Boolean {
                pos++
                return false
            }

            override fun isNull(columnIndex: Int): Boolean = false

            override fun getString(columnIndex: Int): String = count.toString()

            override fun getInt(columnIndex: Int): Int = count

            override fun getLong(columnIndex: Int): Long = count.toLong()

            override fun close() = Unit
        }
    }

    override fun delete(
        table: String,
        whereClause: String?,
        whereArgs: Array<String>?,
    ): Int {
        deleteCalls += table
        return if (table == "transcript_previews") previewCount else bodyCount
    }

    override fun replaceOrThrow(
        table: String,
        values: Map<String, Any?>,
    ) = Unit

    override fun execSQL(
        sql: String,
        bindArgs: Array<Any>,
    ) = Unit

    override fun beginTransaction() = Unit

    override fun setTransactionSuccessful() = Unit

    override fun endTransaction() = Unit
}

class StorageCleanupAccountSwitchTest {
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("storage-cleanup-switch-test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun scopeFor(userId: String): AccountStorageScope =
        AccountStorageScope.forAccount(
            origin = "https://example.invalid/".toHttpUrl(),
            account = NativeAccountIdentity(provider = "native", userId = userId),
        )

    private fun prefName(
        kind: String,
        scopeKey: String,
    ): String = accountPreferenceName(kind, UUID.nameUUIDFromBytes(scopeKey.encodeToByteArray()))

    @Test
    fun removeOfflineAbortsWhenAccountSwitchesBeforeOrDuringBeforeUse() =
        runBlocking {
            val dbA = RecordingSearchDb()
            val dbB = RecordingSearchDb()
            var activeAccount = "account-a"
            val searchA =
                LocalSessionSearch.forTestingDatabase(
                    db = dbA,
                    owner = "owner-a",
                    beforeUse = { activeAccount = "account-b" },
                )
            val searchB = LocalSessionSearch.forTestingDatabase(db = dbB, owner = "owner-b")

            val reviewedA = OfflineContent("owner-a", 0L, previews = 2, bodies = 3)
            assertFalse(searchA.removeOffline(reviewedA, OfflinePart.Transcripts) { activeAccount == "account-a" })
            assertTrue(dbA.deleteCalls.isEmpty())
            assertTrue(dbB.deleteCalls.isEmpty())

            activeAccount = "account-b"
            assertFalse(searchA.removeOffline(reviewedA, OfflinePart.Search) { activeAccount == "account-a" })
            assertTrue(dbA.deleteCalls.isEmpty())
            assertTrue(dbB.deleteCalls.isEmpty())

            val reviewedB = OfflineContent("owner-b", 0L, previews = 2, bodies = 3)
            assertFalse(searchB.removeOffline(reviewedB, OfflinePart.Transcripts) { false })
            assertTrue(dbB.deleteCalls.isEmpty())
        }

    @Test
    fun sentPhotoStoreClearRespectsAccountSwitchBeforeConfirmAndBeforeCommit() {
        val ctx = CleanerTestContext(tempDir)
        val prefsA = StrictInMemoryPrefs(mapOf("k-a" to "receipt-a"))
        val prefsB = StrictInMemoryPrefs(mapOf("k-b" to "receipt-b"))
        val storeA = SentPhotoStore("account-a", prefsA, ComposerAttachmentStore(ctx))
        val storeB = SentPhotoStore("account-b", prefsB, ComposerAttachmentStore(ctx))
        val reviewA = storeA.review()

        assertFalse(storeA.clear(reviewA) { false })
        assertEquals("receipt-a", prefsA.getString("k-a", null))
        assertEquals("receipt-b", prefsB.getString("k-b", null))

        var checks = 0
        assertFalse(storeA.clear(reviewA) { ++checks == 1 })
        assertEquals("receipt-a", prefsA.getString("k-a", null))
        assertEquals("receipt-b", prefsB.getString("k-b", null))

        assertTrue(storeB.clear(storeB.review()) { true })
        assertEquals("receipt-a", prefsA.getString("k-a", null))
        assertTrue(prefsB.all.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun workspaceReadCacheClearOfflinePreservesCachesDenialsAndInFlightReadWhenNotCurrent() =
        runBlocking {
            val prefsA =
                StrictInMemoryPrefs(
                    mapOf(
                        "workspace.data.a" to "payload-a",
                        "workspace.time.a" to 100L,
                        "workspace.denied.secret" to true,
                    ),
                )
            val prefsB =
                StrictInMemoryPrefs(
                    mapOf(
                        "workspace.data.b" to "payload-b",
                        "workspace.time.b" to 200L,
                    ),
                )
            val cacheA = WorkspaceReadCache(prefsA)
            val cacheB = WorkspaceReadCache(prefsB)
            val gate = CompletableDeferred<String>()
            val pending =
                async(UnconfinedTestDispatcher(), start = CoroutineStart.UNDISPATCHED) {
                    cacheA.read("live", force = true) { gate.await() }
                }

            val revisionBefore = cacheA.accessRevision.value
            assertFalse(cacheA.clearOffline { false })
            assertEquals(revisionBefore, cacheA.accessRevision.value)
            assertEquals("payload-a", cacheA.peek("a"))
            assertEquals(100L, cacheA.confirmedAt("a"))
            assertTrue(cacheA.isBlocked("secret"))
            assertEquals("payload-b", cacheB.peek("b"))
            assertEquals(200L, cacheB.confirmedAt("b"))
            assertTrue(pending.isActive)

            gate.complete("fresh-a")
            assertEquals("fresh-a", pending.await())
            assertEquals("payload-b", cacheB.peek("b"))
        }

    @Test
    fun cleanDraftCopiesLeavesBothAccountsDraftsAndCopiesUntouchedOnSwitch() {
        val ctx = CleanerTestContext(tempDir)
        val scopeA = scopeFor("user-a")
        val scopeB = scopeFor("user-b")
        val chatA = ChatPreferences.of(ctx.getSharedPreferences(scopeA.chatFile, Context.MODE_PRIVATE))
        val chatB = ChatPreferences.of(ctx.getSharedPreferences(scopeB.chatFile, Context.MODE_PRIVATE))
        val brokenA = "{broken-draft-a"
        val brokenB = "{broken-draft-b"
        val activeDraftA = encodeDraftTable(listOf(PendingDraft(text = "active-a", createKey = "ck-a", updatedAt = 10L))).toString()
        val activeDraftB = encodeDraftTable(listOf(PendingDraft(text = "active-b", createKey = "ck-b", updatedAt = 20L))).toString()
        chatA
            .edit()
            .putString(KEY_DRAFT, activeDraftA)
            .putString(draftBackupKey(brokenA), brokenA)
            .commit()
        chatB
            .edit()
            .putString(KEY_DRAFT, activeDraftB)
            .putString(draftBackupKey(brokenB), brokenB)
            .commit()

        val reviewedA = inspectDraftCopies(scopeA.chatFile, chatA.all)
        assertEquals(1, reviewedA.size)

        // Wrong chatFile (account B) and flipped current() both preserve everything.
        assertEquals(0, chatB.cleanDraftCopies(scopeB.chatFile, reviewedA) { true }.removedItems)
        assertEquals(0, chatA.cleanDraftCopies(scopeA.chatFile, reviewedA) { false }.removedItems)
        var calls = 0
        assertEquals(0, chatA.cleanDraftCopies(scopeA.chatFile, reviewedA) { ++calls == 1 }.removedItems)

        assertEquals(activeDraftA, chatA.peekDraftRaw())
        assertEquals(brokenA, chatA.getString(draftBackupKey(brokenA), null))
        assertEquals(activeDraftB, chatB.peekDraftRaw())
        assertEquals(brokenB, chatB.getString(draftBackupKey(brokenB), null))
    }

    @Test
    fun legacyRecordsCleanerFailsClosedOnOwnerKeyMismatchAndCurrentFlips() =
        runBlocking {
            val ctx = CleanerTestContext(tempDir)
            val scopeA = scopeFor("user-a")
            val recoveredA = scopeA.recovered()
            val scopeB = scopeFor("user-b")
            val recoveredB = scopeB.recovered()

            val indexPrefs = ctx.getSharedPreferences("mo_dashboard_local_spaces", Context.MODE_PRIVATE)
            indexPrefs
                .edit()
                .putString(scopeA.identity, "recovered")
                .putString("recovered-sources:${scopeA.identity}", JSONArray(listOf(scopeA.identity)).toString())
                .putString(scopeB.identity, "recovered")
                .putString("recovered-sources:${scopeB.identity}", JSONArray(listOf(scopeB.identity)).toString())
                .commit()

            val sourceShelvesA = prefName("shelves", scopeA.key)
            val destShelvesA = prefName("shelves", recoveredA.key)
            val sourceXmlA = ctx.writePrefXml(sourceShelvesA, mapOf("s1" to "same"))
            val destXmlA = ctx.writePrefXml(destShelvesA, mapOf("s1" to "same"))

            val sourceShelvesB = prefName("shelves", scopeB.key)
            val destShelvesB = prefName("shelves", recoveredB.key)
            val sourceXmlB = ctx.writePrefXml(sourceShelvesB, mapOf("s2" to "same-b"))
            ctx.writePrefXml(destShelvesB, mapOf("s2" to "same-b"))

            val chatA = ChatPreferences.of(ctx.getSharedPreferences(recoveredA.chatFile, Context.MODE_PRIVATE))
            val brokenA = "{broken-legacy-a"
            val activeDraftA = encodeDraftTable(listOf(PendingDraft(text = "draft-a", createKey = "ck-a", updatedAt = 1L))).toString()
            chatA
                .edit()
                .putString(KEY_DRAFT, activeDraftA)
                .putString(draftBackupKey(brokenA), brokenA)
                .putString("last_run_id", "orphan-a")
                .commit()

            val chatB = ChatPreferences.of(ctx.getSharedPreferences(recoveredB.chatFile, Context.MODE_PRIVATE))
            val activeDraftB = encodeDraftTable(listOf(PendingDraft(text = "draft-b", createKey = "ck-b", updatedAt = 2L))).toString()
            chatB
                .edit()
                .putString(KEY_DRAFT, activeDraftB)
                .putString("last_run_id", "orphan-b")
                .commit()

            val migration = LocalDataMigration(ctx)
            val cleanerA = LegacyRecordsCleaner(ctx, recoveredA, migration)
            val cleanerB = LegacyRecordsCleaner(ctx, recoveredB, migration)

            val reviewedA = cleanerA.inspect()
            assertEquals(recoveredA.key, reviewedA.ownerKey)
            assertTrue(reviewedA.totalItems >= 3)

            // 1. Account switch before confirm: cleanerB receives reviewedA -> fail closed.
            val mismatchResult = cleanerB.clean(reviewedA) { true }
            assertEquals(0, mismatchResult.removedItems)
            assertEquals(reviewedA.totalItems, mismatchResult.protectedOrChangedItems)
            assertTrue(ctx.deletedPrefCalls.isEmpty())
            assertTrue(sourceXmlA.exists())
            assertTrue(destXmlA.exists())
            assertTrue(sourceXmlB.exists())
            assertEquals("orphan-a", chatA.getString("last_run_id", null))
            assertEquals("orphan-b", chatB.getString("last_run_id", null))
            assertEquals(activeDraftA, chatA.peekDraftRaw())
            assertEquals(activeDraftB, chatB.peekDraftRaw())
            assertEquals(brokenA, chatA.getString(draftBackupKey(brokenA), null))

            // 2. current() = false at entry -> nothing touched.
            val entryFalseResult = cleanerA.clean(reviewedA) { false }
            assertEquals(0, entryFalseResult.removedItems)
            assertEquals(reviewedA.totalItems, entryFalseResult.protectedOrChangedItems)
            assertTrue(ctx.deletedPrefCalls.isEmpty())
            assertTrue(sourceXmlA.exists())

            // 3. current() flips false right before deleteSharedPreferences (after snapshot checks) -> pref untouched.
            var flipBeforePref = 0
            val midPrefResult =
                cleanerA.clean(reviewedA) {
                    flipBeforePref++
                    flipBeforePref <= 2
                }
            assertEquals(0, midPrefResult.removedItems)
            assertTrue(ctx.deletedPrefCalls.isEmpty())
            assertTrue(sourceXmlA.exists())

            // 4. current() flips false after deleteSharedPreferences no-op -> fallback item.file.delete() skipped.
            var allowCleanup = true
            val noOpCtx =
                CleanerTestContext(tempDir) { name, _ ->
                    if (name == sourceShelvesA) allowCleanup = false
                    false
                }
            noOpCtx
                .getSharedPreferences("mo_dashboard_local_spaces", Context.MODE_PRIVATE)
                .edit()
                .putString(scopeA.identity, "recovered")
                .putString("recovered-sources:${scopeA.identity}", JSONArray(listOf(scopeA.identity)).toString())
                .commit()
            noOpCtx.writePrefXml(sourceShelvesA, mapOf("s1" to "same"))
            noOpCtx.writePrefXml(destShelvesA, mapOf("s1" to "same"))
            val noOpCleaner = LegacyRecordsCleaner(noOpCtx, recoveredA, LocalDataMigration(noOpCtx))
            val noOpInspected = noOpCleaner.inspect()
            val prefOnlyReview =
                LegacyRecordsReview(
                    groups = listOf(LegacyRecordGroup(LegacyRecordCategory.CompletedMigrationSources, 1, sourceXmlA.length())),
                    files = noOpInspected.files,
                    emptyDirs = emptyList(),
                    orphanedLastRun = null,
                    incomplete = false,
                    ownerKey = recoveredA.key,
                )
            val fallbackResult = noOpCleaner.clean(prefOnlyReview) { allowCleanup }
            assertEquals(listOf(sourceShelvesA), noOpCtx.deletedPrefCalls)
            assertEquals(0, fallbackResult.removedItems)
            assertEquals(1, fallbackResult.protectedOrChangedItems)
            assertTrue(sourceXmlA.exists())
        }

    @Test
    fun legacyRecordsCleanerEmptyDirsOnlyDeletesAllowedSourceDirsAndStopsWhenNotCurrent() =
        runBlocking {
            val ctx = CleanerTestContext(tempDir)
            val scopeA = scopeFor("user-a")
            val recoveredA = scopeA.recovered()
            val loginUuid = "11111111-2222-3333-4444-555555555555"

            ctx
                .getSharedPreferences("mo_dashboard_local_spaces", Context.MODE_PRIVATE)
                .edit()
                .putString(scopeA.identity, "recovered")
                .putString("recovered-sources:${scopeA.identity}", JSONArray(listOf(scopeA.identity)).toString())
                .commit()
            ctx
                .getSharedPreferences(prefName("bot-profiles", scopeA.key), Context.MODE_PRIVATE)
                .edit()
                .putString("login", loginUuid)
                .commit()
            ctx
                .getSharedPreferences(prefName("bot-profiles", recoveredA.key), Context.MODE_PRIVATE)
                .edit()
                .putString("login", loginUuid)
                .commit()

            val sourceHash = UUID.nameUUIDFromBytes(scopeA.key.encodeToByteArray()).toString()
            val activeHash = UUID.nameUUIDFromBytes(recoveredA.key.encodeToByteArray()).toString()
            val sourceAvatarParent = File(ctx.filesDir, "bot-avatars/$sourceHash")
            val sourceAvatarDir = File(sourceAvatarParent, loginUuid).also { it.mkdirs() }
            val activeAvatarDir = File(ctx.filesDir, "bot-avatars/$activeHash/$loginUuid").also { it.mkdirs() }
            val unrelatedDir = File(ctx.filesDir, "bot-avatars/unrelated-hash/empty").also { it.mkdirs() }

            val sourceXml = ctx.writePrefXml(prefName("shelves", scopeA.key), mapOf("k" to "v"))
            ctx.writePrefXml(prefName("shelves", recoveredA.key), mapOf("k" to "v"))

            val cleaner = LegacyRecordsCleaner(ctx, recoveredA, LocalDataMigration(ctx))
            val inspected = cleaner.inspect()
            assertNotNull(inspected)

            val forgedReview =
                LegacyRecordsReview(
                    groups = inspected.groups,
                    files = inspected.files,
                    emptyDirs = listOf(unrelatedDir, activeAvatarDir, sourceAvatarDir, sourceAvatarParent),
                    orphanedLastRun = null,
                    incomplete = false,
                    ownerKey = recoveredA.key,
                )
            cleaner.clean(forgedReview) { true }
            assertTrue(unrelatedDir.exists())
            assertTrue(activeAvatarDir.exists())
            assertFalse(sourceAvatarDir.exists())
            assertFalse(sourceAvatarParent.exists())
            assertFalse(sourceXml.exists())

            // Recreate source empty dirs and verify !current stops deletion immediately.
            sourceAvatarDir.mkdirs()
            val stopReview =
                LegacyRecordsReview(
                    groups = listOf(LegacyRecordGroup(LegacyRecordCategory.CompletedMigrationSources, 1)),
                    files = inspected.files,
                    emptyDirs = listOf(sourceAvatarDir, sourceAvatarParent),
                    orphanedLastRun = null,
                    incomplete = false,
                    ownerKey = recoveredA.key,
                )
            cleaner.clean(stopReview) { false }
            assertTrue(sourceAvatarDir.exists())
            assertTrue(sourceAvatarParent.exists())
        }

    @Test
    fun clearOfflinePartPhotosAbortsInsideLockWhenRevokedAfterConfirmStarts() =
        runBlocking {
            val ctx = CleanerTestContext(tempDir)
            var commitCallsA = 0
            val prefsA =
                StrictInMemoryPrefs(
                    initial = mapOf("k-a" to "receipt-a"),
                    onCommit = {
                        commitCallsA++
                        true
                    },
                )
            val prefsB = StrictInMemoryPrefs(mapOf("k-b" to "receipt-b"))
            val storeA = SentPhotoStore("account-a", prefsA, ComposerAttachmentStore(ctx))
            val storeB = SentPhotoStore("account-b", prefsB, ComposerAttachmentStore(ctx))
            val reviewA = storeA.review()
            val reviewB = storeB.review()
            val search = LocalSessionSearch.forTesting(owner = "owner-a")
            val workbench = WorkspaceReadStores(ctx, "account-a")

            var checks = 0
            var lockHeldOnRevokedCheck = false
            val revoked =
                clearOfflinePart(
                    part = OfflinePart.Photos,
                    chat = null,
                    workspaceRows = null,
                    photos = reviewA,
                    search = search,
                    workbench = workbench,
                    photoStore = storeA,
                    current = {
                        val call = ++checks
                        if (call == 2) lockHeldOnRevokedCheck = Thread.holdsLock(prefsA)
                        call == 1
                    },
                )
            assertFalse(revoked)
            assertEquals(2, checks)
            assertTrue(lockHeldOnRevokedCheck)
            assertEquals(0, commitCallsA)
            assertEquals("receipt-a", prefsA.getString("k-a", null))

            assertTrue(
                clearOfflinePart(
                    part = OfflinePart.Photos,
                    chat = null,
                    workspaceRows = null,
                    photos = reviewB,
                    search = search,
                    workbench = workbench,
                    photoStore = storeB,
                    current = { true },
                ),
            )
            assertEquals("receipt-a", prefsA.getString("k-a", null))
            assertTrue(prefsB.all.isEmpty())
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun clearOfflinePartWorkspaceChecksCurrentInsideLockAndPreservesDataOnRevocation() =
        runBlocking {
            val ctx = CleanerTestContext(tempDir)
            val workbenchA = WorkspaceReadStores(ctx, "account-a")
            val beforeA = ctx.stores.keys.toSet()
            val cacheA = workbenchA.forProfile("default")
            val prefsA = ctx.stores.getValue((ctx.stores.keys - beforeA).single { it.endsWith(".default") })
            prefsA
                .edit()
                .putString("workspace.data.a", "payload-a")
                .putLong("workspace.time.a", 100L)
                .putBoolean("workspace.denied.secret", true)
                .commit()

            val workbenchB = WorkspaceReadStores(ctx, "account-b")
            val beforeB = ctx.stores.keys.toSet()
            val cacheB = workbenchB.forProfile("default")
            val prefsB = ctx.stores.getValue((ctx.stores.keys - beforeB).single { it.endsWith(".default") })
            prefsB
                .edit()
                .putString("workspace.data.b", "payload-b")
                .putLong("workspace.time.b", 200L)
                .commit()

            val search = LocalSessionSearch.forTesting(owner = "owner-a")
            val gate = CompletableDeferred<String>()
            val pending =
                async(UnconfinedTestDispatcher(), start = CoroutineStart.UNDISPATCHED) {
                    cacheA.read("live", force = true) { gate.await() }
                }

            val revisionBefore = cacheA.accessRevision.value
            var checks = 0
            val lockHeldDuringRevokedCheck = AtomicBoolean(false)
            var probe: Thread? = null
            val cleared =
                clearOfflinePart(
                    part = OfflinePart.Workspace,
                    chat = null,
                    workspaceRows = 1,
                    photos = null,
                    search = search,
                    workbench = workbenchA,
                    photoStore = null,
                    current = {
                        val call = ++checks
                        if (call == 2) {
                            val started = CountDownLatch(1)
                            val waiter =
                                Thread {
                                    started.countDown()
                                    cacheA.offlineCount()
                                }.apply {
                                    isDaemon = true
                                    start()
                                }
                            probe = waiter
                            assertTrue(started.await(2, TimeUnit.SECONDS))
                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                            while (waiter.isAlive && System.nanoTime() < deadline) {
                                if (waiter.state == Thread.State.BLOCKED) break
                                Thread.yield()
                            }
                            lockHeldDuringRevokedCheck.set(waiter.state == Thread.State.BLOCKED)
                            false
                        } else {
                            call == 1
                        }
                    },
                )
            val waiter = checkNotNull(probe)
            waiter.join(2_000L)
            assertFalse(waiter.isAlive)
            assertFalse(cleared)
            assertEquals(2, checks)
            assertTrue(lockHeldDuringRevokedCheck.get())
            assertEquals(revisionBefore, cacheA.accessRevision.value)
            assertEquals("payload-a", cacheA.peek("a"))
            assertEquals(100L, cacheA.confirmedAt("a"))
            assertTrue(cacheA.isBlocked("secret"))
            assertTrue(pending.isActive)

            gate.complete("fresh-a")
            assertEquals("fresh-a", pending.await())

            assertTrue(
                clearOfflinePart(
                    part = OfflinePart.Workspace,
                    chat = null,
                    workspaceRows = 1,
                    photos = null,
                    search = search,
                    workbench = workbenchB,
                    photoStore = null,
                    current = { true },
                ),
            )
            assertEquals("payload-a", cacheA.peek("a"))
            assertEquals(null, cacheB.peek("b"))
        }

    @Test
    fun clearOfflinePartSearchAndTranscriptsAbortWhenRevokedBeforeSqliteTx() =
        runBlocking {
            val ctx = CleanerTestContext(tempDir)
            val workbench = WorkspaceReadStores(ctx, "account-a")
            val reviewedA = OfflineContent("owner-a", 0L, previews = 2, bodies = 3)

            val dbTranscripts = RecordingSearchDb()
            var activeTranscripts = true
            var checksTranscripts = 0
            val searchTranscripts =
                LocalSessionSearch.forTestingDatabase(
                    db = dbTranscripts,
                    owner = "owner-a",
                    beforeUse = { activeTranscripts = false },
                )
            assertFalse(
                clearOfflinePart(
                    part = OfflinePart.Transcripts,
                    chat = reviewedA,
                    workspaceRows = null,
                    photos = null,
                    search = searchTranscripts,
                    workbench = workbench,
                    photoStore = null,
                    current = {
                        checksTranscripts++
                        activeTranscripts
                    },
                ),
            )
            assertEquals(3, checksTranscripts)
            assertTrue(dbTranscripts.deleteCalls.isEmpty())

            val dbSearch = RecordingSearchDb()
            var activeSearch = true
            var checksSearch = 0
            val searchBodies =
                LocalSessionSearch.forTestingDatabase(
                    db = dbSearch,
                    owner = "owner-a",
                    beforeUse = { activeSearch = false },
                )
            assertFalse(
                clearOfflinePart(
                    part = OfflinePart.Search,
                    chat = reviewedA,
                    workspaceRows = null,
                    photos = null,
                    search = searchBodies,
                    workbench = workbench,
                    photoStore = null,
                    current = {
                        checksSearch++
                        activeSearch
                    },
                ),
            )
            assertEquals(3, checksSearch)
            assertTrue(dbSearch.deleteCalls.isEmpty())

            val dbB = RecordingSearchDb()
            val searchB = LocalSessionSearch.forTestingDatabase(db = dbB, owner = "owner-b")
            val reviewedB = OfflineContent("owner-b", 0L, previews = 2, bodies = 3)
            assertTrue(
                clearOfflinePart(
                    part = OfflinePart.Transcripts,
                    chat = reviewedB,
                    workspaceRows = null,
                    photos = null,
                    search = searchB,
                    workbench = workbench,
                    photoStore = null,
                    current = { true },
                ),
            )
            assertEquals(listOf("transcript_previews"), dbB.deleteCalls)
            assertTrue(dbTranscripts.deleteCalls.isEmpty())
            assertTrue(dbSearch.deleteCalls.isEmpty())
        }

    @Test
    fun manualStorageCleanupRemovesEligibleLegacyRecordsAndPreservesUnindexedAndActiveDrafts() =
        runBlocking {
            val ctx = CleanerTestContext(tempDir)
            val scope = scopeFor("synth-u52")
            val chat = ChatPreferences.of(ctx.getSharedPreferences(scope.chatFile, Context.MODE_PRIVATE))
            // Unindexed drafts are intentionally preserved rather than guessed or auto-deleted.
            val unindexedDraftKey = "mo_composer_draft:session:mo-bot/synth-bot/sess-u52-001"
            val unindexedDraftText =
                "Sample-B line 1: keep draft context\n" +
                    "Sample-B line 2: multi-line note\n" +
                    "Sample-B line 3: verify UTF-8 中文草稿 🧪\n" +
                    "Sample-B line 4: do not auto-delete"
            val activeDraftKey = "mo_composer_draft:new"
            val activeDraftText = "active composer draft"
            val orphanRunId = "run-orphan-u52-001"
            val corruptText = "{corrupt-draft-backup-u52"
            val corruptKey = draftBackupKey(corruptText)
            val expectedOrphanBytes =
                "last_run_id".encodeToByteArray().size.toLong() +
                    orphanRunId.encodeToByteArray().size.toLong()
            val expectedCorruptBytes =
                corruptKey.encodeToByteArray().size.toLong() +
                    corruptText.encodeToByteArray().size.toLong()

            chat
                .edit()
                .putString(unindexedDraftKey, unindexedDraftText)
                .putString(activeDraftKey, activeDraftText)
                .putString("last_run_id", orphanRunId)
                .putString(corruptKey, corruptText)
                .commit()
            assertFalse(chat.contains(KEY_SESSIONS))
            assertFalse(chat.contains("session_id"))

            val db = RecordingSearchDb(previewCount = 2, bodyCount = 3)
            val search = LocalSessionSearch.forTestingDatabase(db = db, owner = scope.key)
            val offlineBeforeTranscripts = requireNotNull(search.offlineContent())

            val workbench = WorkspaceReadStores(ctx, scope.key)
            val beforeStores = ctx.stores.keys.toSet()
            val workspaceCache = workbench.forProfile("default")
            val workspaceKey = (ctx.stores.keys - beforeStores).single { it.endsWith(".default") }
            val workspacePrefs = ctx.stores.getValue(workspaceKey)
            workspacePrefs
                .edit()
                .putString("workspace.data.sess-u52-001", "cached-workspace-preview")
                .putLong("workspace.time.sess-u52-001", 100L)
                .putBoolean("workspace.denied.secret", true)
                .commit()
            assertEquals(1, workspaceCache.offlineCount())

            val cleaner = LegacyRecordsCleaner(ctx, scope, LocalDataMigration(ctx))
            val reviewed = cleaner.inspect()
            assertFalse(reviewed.incomplete)
            assertEquals(scope.key, reviewed.ownerKey)
            assertEquals(
                listOf(LegacyRecordCategory.OrphanedLastRunKey, LegacyRecordCategory.DamagedDraftCopies),
                reviewed.groups.map { it.category },
            )
            assertEquals(2, reviewed.totalItems)
            assertEquals(expectedOrphanBytes + expectedCorruptBytes, reviewed.totalLogicalBytes)

            val removal = cleaner.clean(reviewed) { true }
            assertEquals(2, removal.removedItems)
            assertEquals(0, removal.protectedOrChangedItems)
            assertEquals(0, removal.failedItems)
            assertEquals(0L, removal.removedFileBytes)
            assertEquals(expectedOrphanBytes + expectedCorruptBytes, removal.removedLogicalBytes)

            assertTrue(
                clearOfflinePart(
                    part = OfflinePart.Transcripts,
                    chat = offlineBeforeTranscripts,
                    workspaceRows = null,
                    photos = null,
                    search = search,
                    workbench = workbench,
                    photoStore = null,
                    current = { true },
                ),
            )
            val offlineBeforeSearch = requireNotNull(search.offlineContent())
            assertTrue(
                clearOfflinePart(
                    part = OfflinePart.Search,
                    chat = offlineBeforeSearch,
                    workspaceRows = null,
                    photos = null,
                    search = search,
                    workbench = workbench,
                    photoStore = null,
                    current = { true },
                ),
            )
            assertTrue(
                clearOfflinePart(
                    part = OfflinePart.Workspace,
                    chat = null,
                    workspaceRows = 1,
                    photos = null,
                    search = search,
                    workbench = workbench,
                    photoStore = null,
                    current = { true },
                ),
            )

            assertEquals(listOf("transcript_previews", "bodies"), db.deleteCalls)
            assertEquals(0, workspaceCache.offlineCount())
            assertEquals(null, workspaceCache.peek("sess-u52-001"))
            assertEquals(0L, workspaceCache.confirmedAt("sess-u52-001"))
            assertTrue(workspaceCache.isBlocked("secret"))

            assertFalse(chat.contains("last_run_id"))
            assertFalse(chat.contains(corruptKey))
            assertFalse(chat.contains(KEY_SESSIONS))
            assertEquals(setOf(unindexedDraftKey, activeDraftKey), chat.all.keys)
            assertEquals(unindexedDraftText, chat.getString(unindexedDraftKey, null))
            assertEquals(activeDraftText, chat.getString(activeDraftKey, null))
        }
}
