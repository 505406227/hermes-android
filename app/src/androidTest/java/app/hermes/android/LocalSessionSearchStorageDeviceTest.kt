package app.hermes.android

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class LocalSessionSearchStorageDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private fun testScope(tag: String): AccountStorageScope =
        AccountStorageScope.forAccount(
            "https://$tag.example.invalid/".toHttpUrl(),
            NativeAccountIdentity("user-$tag", "local"),
        )

    private fun storageAccess(
        context: Context,
        scope: AccountStorageScope,
        search: LocalSessionSearch,
        suffix: String,
    ): StorageAccess =
        StorageAccess(
            owner = scope.key,
            personal =
                PersonalSettingsStore(
                    BotProfilePreferences(scope.chatPreferences(context), scope.key),
                    TranscriptDisplaySettings(scope.chatPreferences(context)),
                    HermesThemePreferences(scope.chatPreferences(context)),
                ),
            search = search,
            workbench = WorkspaceReadStores(context, scope.key),
            temporary = TemporaryFiles(context.cacheDir.resolve(suffix), context.filesDir.resolve(suffix)),
            legacyRecords = LegacyRecordsCleaner(context, scope, LocalDataMigration(context)),
            current = { true },
        )

    private fun countBodies(
        context: Context,
        dbName: String,
    ): Int =
        SQLiteDatabase
            .openDatabase(context.getDatabasePath(dbName).absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            .use { db ->
                db.rawQuery("SELECT count(*) FROM bodies", null).use { cursor ->
                    check(cursor.moveToFirst())
                    cursor.getInt(0)
                }
            }

    @Test
    fun missingOwnerPointerReadAndDataStorageOpenCancelReopenPreserveExistingDatabase() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val scope = testScope("missing-owner-$suffix")
        val dbNamespace = scope.searchDatabaseName
        val original = LocalSessionSearch(context, dbNamespace)
        val originalOwner = original.databaseOwner
        val originalDb = "$dbNamespace.$originalOwner.db"
        var reopenedOwner: String? = null
        val previewKey = profileSessionKey("default", "sess-missing-owner")
        try {
            runBlocking {
                val read = original.beginHistoryRead(previewKey, 0)
                original.recordHistory(
                    storedSessionId = previewKey,
                    messages = listOf(SessionMessage("assistant", "preserved-body-after-missing-owner", serverId = 101L)),
                    latestPageHasMore = false,
                    read = read,
                )
            }
            assertTrue(context.getDatabasePath(originalDb).exists())
            assertEquals(1, countBodies(context, originalDb))

            // Simulate a lost owner pointer while the original UUID database remains on disk.
            val pointerPrefs = context.getSharedPreferences(dbNamespace, Context.MODE_PRIVATE)
            assertTrue(pointerPrefs.edit().remove("owner").commit())

            val reopened = LocalSessionSearch(context, dbNamespace)
            reopenedOwner = reopened.databaseOwner
            assertNotEquals(originalOwner, reopenedOwner)
            runBlocking {
                reopened.directoryPreview()
                reopened.historyPreview(previewKey)
                reopened.offlineContent()
            }

            val pageEpoch = mutableIntStateOf(0)
            val access = storageAccess(context, scope, reopened, suffix)
            ui.setContent {
                HermesTheme {
                    when (pageEpoch.intValue) {
                        0, 2 -> DataAndStorage(access = access, onBack = {})
                        else -> Unit
                    }
                }
            }
            ui.waitUntil(5_000L) {
                runCatching { ui.onNodeWithTag("legacy-records-empty").fetchSemanticsNode() }.isSuccess
            }
            ui.onNodeWithTag("legacy-records-empty").performScrollTo().assertIsDisplayed()

            // Close/cancel page composition, then reopen DataAndStorage again.
            ui.runOnIdle { pageEpoch.intValue = 1 }
            ui.waitForIdle()
            ui.runOnIdle { pageEpoch.intValue = 2 }
            ui.waitUntil(5_000L) {
                runCatching { ui.onNodeWithTag("legacy-records-empty").fetchSemanticsNode() }.isSuccess
            }

            assertTrue(context.getDatabasePath(originalDb).exists())
            assertEquals(1, countBodies(context, originalDb))

            // Also verify owner pointer pointing to B neither deletes A nor reads A's rows as B (#928).
            val ownerB = reopened.databaseOwner
            assertTrue(pointerPrefs.edit().putString("owner", ownerB).commit())
            val readAsB = LocalSessionSearch(context, dbNamespace)
            assertEquals(ownerB, readAsB.databaseOwner)
            runBlocking {
                assertNull(readAsB.historyPreview(previewKey))
                assertEquals(0, readAsB.offlineContent()?.bodies ?: 0)
            }
            ui.runOnIdle { pageEpoch.intValue = 1 }
            ui.waitForIdle()
            ui.runOnIdle { pageEpoch.intValue = 2 }
            ui.waitUntil(5_000L) {
                runCatching { ui.onNodeWithTag("legacy-records-empty").fetchSemanticsNode() }.isSuccess
            }
            assertTrue(context.getDatabasePath(originalDb).exists())
            assertEquals(1, countBodies(context, originalDb))

            // Corrupt non-UUID owner string must also fail closed without deleting originalDb.
            assertTrue(pointerPrefs.edit().putString("owner", "not-a-valid-uuid").commit())
            val readAfterCorrupt = LocalSessionSearch(context, dbNamespace)
            assertNotEquals(originalOwner, readAfterCorrupt.databaseOwner)
            runBlocking {
                assertNull(readAfterCorrupt.historyPreview(previewKey))
                assertEquals(0, readAfterCorrupt.offlineContent()?.bodies ?: 0)
            }
            assertTrue(context.getDatabasePath(originalDb).exists())
            assertEquals(1, countBodies(context, originalDb))
        } finally {
            context.deleteDatabase(originalDb)
            reopenedOwner?.let { context.deleteDatabase("$dbNamespace.$it.db") }
            val currentOwner = context.getSharedPreferences(dbNamespace, Context.MODE_PRIVATE).getString("owner", null)
            if (currentOwner != null && currentOwner != originalOwner && currentOwner != reopenedOwner) {
                context.deleteDatabase("$dbNamespace.$currentOwner.db")
            }
            context.deleteSharedPreferences(dbNamespace)
            context.deleteSharedPreferences(scope.chatFile)
            context.cacheDir.resolve(suffix).deleteRecursively()
            context.filesDir.resolve(suffix).deleteRecursively()
        }
    }

    @Test
    fun explicitClearDeletesOnlyExplicitlyClearedOwnerAndPreservesUnprovenSibling() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val scope = testScope("explicit-clear-$suffix")
        val dbNamespace = scope.searchDatabaseName
        val search = LocalSessionSearch(context, dbNamespace)
        val ownerA = search.databaseOwner
        val dbA = "$dbNamespace.$ownerA.db"
        val siblingDb = "$dbNamespace.${UUID.randomUUID()}.db"
        var ownerB: String? = null
        val previewKey = profileSessionKey("default", "sess-explicit-clear")
        try {
            runBlocking {
                val read = search.beginHistoryRead(previewKey, 0)
                search.recordHistory(
                    storedSessionId = previewKey,
                    messages = listOf(SessionMessage("assistant", "owner-a-message", serverId = 202L)),
                    latestPageHasMore = false,
                    read = read,
                )
            }
            context.openOrCreateDatabase(siblingDb, Context.MODE_PRIVATE, null).use { db ->
                db.execSQL("CREATE TABLE keep_marker (v TEXT NOT NULL)")
                db.execSQL("INSERT INTO keep_marker (v) VALUES ('preserve-me')")
            }
            assertTrue(context.getDatabasePath(dbA).exists())
            assertTrue(context.getDatabasePath(siblingDb).exists())

            runBlocking {
                search.offlineContent()
                search.directoryPreview()
            }
            assertTrue(context.getDatabasePath(dbA).exists())
            assertTrue(context.getDatabasePath(siblingDb).exists())

            search.clear()
            assertNull(runBlocking { search.offlineContent() })

            val fresh = LocalSessionSearch(context, dbNamespace)
            ownerB = fresh.databaseOwner
            assertNotEquals(ownerA, ownerB)
            assertTrue(runBlocking { fresh.directoryPreview().isEmpty() })

            val deadline = System.currentTimeMillis() + 5_000L
            while (context.getDatabasePath(dbA).exists() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50L)
            }
            assertTrue("Cleared owner DB should be removed asynchronously", !context.getDatabasePath(dbA).exists())
            assertTrue("Unproven sibling DB must survive explicit clear", context.getDatabasePath(siblingDb).exists())
            SQLiteDatabase
                .openDatabase(context.getDatabasePath(siblingDb).absolutePath, null, SQLiteDatabase.OPEN_READONLY)
                .use { db ->
                    db.rawQuery("SELECT v FROM keep_marker", null).use { cursor ->
                        assertTrue(cursor.moveToFirst())
                        assertEquals("preserve-me", cursor.getString(0))
                    }
                }
            val clearedSet = context.getSharedPreferences(dbNamespace, Context.MODE_PRIVATE).getStringSet("cleared_owners", null)
            assertTrue(clearedSet == null || ownerA !in clearedSet)
        } finally {
            context.deleteDatabase(dbA)
            context.deleteDatabase(siblingDb)
            ownerB?.let { context.deleteDatabase("$dbNamespace.$it.db") }
            context.deleteSharedPreferences(dbNamespace)
            context.deleteSharedPreferences(scope.chatFile)
            context.cacheDir.resolve(suffix).deleteRecursively()
            context.filesDir.resolve(suffix).deleteRecursively()
        }
    }

    private fun removeDbSidecars(
        context: Context,
        dbName: String,
    ) {
        for (ext in listOf("-wal", "-shm", "-journal")) {
            context.getDatabasePath("$dbName$ext").delete()
        }
    }

    private suspend fun assertSearchThrowsSqliteException(
        search: LocalSessionSearch,
        query: String,
        vararg forbiddenTokens: String,
    ) {
        try {
            search.search(query)
            fail("Expected SQLiteException for corrupt search database")
        } catch (err: SQLiteException) {
            val detail = err.message.orEmpty()
            for (token in listOf(query) + forbiddenTokens) {
                assertFalse("SQLiteException message must not leak search content", detail.contains(token, ignoreCase = true))
            }
        }
    }

    @Test
    fun corruptedGarbageDatabaseFailsClosedWithoutDeletingOrLeakingSiblingDatabases() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val corruptScope = testScope("corrupt-garbage-$suffix")
        val siblingScope = testScope("sibling-intact-$suffix")
        val corruptNamespace = corruptScope.searchDatabaseName
        val siblingNamespace = siblingScope.searchDatabaseName
        val corruptSearch = LocalSessionSearch(context, corruptNamespace)
        val siblingSearch = LocalSessionSearch(context, siblingNamespace)
        val corruptOwner = corruptSearch.databaseOwner
        val siblingOwner = siblingSearch.databaseOwner
        val corruptDb = "$corruptNamespace.$corruptOwner.db"
        val siblingDb = "$siblingNamespace.$siblingOwner.db"
        val siblingUuidDb = "$corruptNamespace.${UUID.randomUUID()}.db"
        var recoveredOwner: String? = null
        val corruptKey = profileSessionKey("default", "sess-corrupt-garbage")
        val siblingKey = profileSessionKey("default", "sess-sibling-intact")
        val recoveredKey = profileSessionKey("default", "sess-recovered-garbage")
        val corruptEntry =
            DirectorySession(
                sessionId = corruptKey,
                aliases = emptySet(),
                title = "corruptgarbageentry",
                startedAt = 100L,
                running = false,
            )
        val siblingEntry =
            DirectorySession(
                sessionId = siblingKey,
                aliases = emptySet(),
                title = "siblingintactentry",
                startedAt = 200L,
                running = false,
            )
        val recoveredEntry =
            DirectorySession(
                sessionId = recoveredKey,
                aliases = emptySet(),
                title = "recoveredgarbageentry",
                startedAt = 300L,
                running = false,
            )
        try {
            runBlocking {
                val corruptRead = corruptSearch.beginHistoryRead(corruptKey, 0)
                assertTrue(corruptSearch.recordDirectory(listOf(corruptEntry), snapshot = true))
                assertTrue(
                    corruptSearch.recordHistory(
                        storedSessionId = corruptKey,
                        messages = listOf(SessionMessage("assistant", "corruptneedlealpha", serverId = 301L)),
                        latestPageHasMore = false,
                        read = corruptRead,
                    ),
                )
                assertTrue(corruptSearch.search("corruptneedlealpha").isNotEmpty())

                val siblingRead = siblingSearch.beginHistoryRead(siblingKey, 0)
                assertTrue(siblingSearch.recordDirectory(listOf(siblingEntry), snapshot = true))
                assertTrue(
                    siblingSearch.recordHistory(
                        storedSessionId = siblingKey,
                        messages = listOf(SessionMessage("assistant", "siblingneedleomega", serverId = 401L)),
                        latestPageHasMore = false,
                        read = siblingRead,
                    ),
                )
                assertTrue(siblingSearch.search("siblingneedleomega").isNotEmpty())
            }
            context.openOrCreateDatabase(siblingUuidDb, Context.MODE_PRIVATE, null).use { db ->
                db.execSQL("CREATE TABLE keep_marker (v TEXT NOT NULL)")
                db.execSQL("INSERT INTO keep_marker (v) VALUES ('preserve-uuid-sibling')")
            }

            val corruptFile = context.getDatabasePath(corruptDb)
            assertTrue(corruptFile.exists())
            removeDbSidecars(context, corruptDb)
            val garbage = ByteArray(4096) { index -> ((index * 31) + 7).toByte() }
            corruptFile.writeBytes(garbage)

            val reopened = LocalSessionSearch(context, corruptNamespace)
            assertEquals(corruptOwner, reopened.databaseOwner)
            val pointerPrefs = context.getSharedPreferences(corruptNamespace, Context.MODE_PRIVATE)
            assertEquals(corruptOwner, pointerPrefs.getString(KEY_OWNER, null))

            for (handle in listOf(corruptSearch, reopened)) {
                runBlocking {
                    assertTrue(handle.directoryPreview().isEmpty())
                    assertNull(handle.historyPreview(corruptKey))
                    assertNull(handle.offlineContent())
                    assertSearchThrowsSqliteException(handle, "corruptneedlealpha", "siblingneedleomega", corruptEntry.title)
                    assertSearchThrowsSqliteException(handle, "siblingneedleomega", "corruptneedlealpha", siblingEntry.title)
                    // Repeating search against the corrupt DB must keep throwing cleanly without wedging.
                    assertSearchThrowsSqliteException(handle, "corruptneedlealpha", "siblingneedleomega", corruptEntry.title)
                    assertFalse(
                        handle.recordHistory(
                            storedSessionId = corruptKey,
                            messages = listOf(SessionMessage("assistant", "aftercorruptionwrite", serverId = 302L)),
                            latestPageHasMore = false,
                        ),
                    )
                }
            }

            assertEquals(corruptOwner, pointerPrefs.getString(KEY_OWNER, null))
            assertTrue("Corrupt DB file must be preserved, not silently deleted", corruptFile.exists())
            assertTrue("Corrupt DB bytes must remain intact for diagnostics", garbage.contentEquals(corruptFile.readBytes()))
            assertTrue("Unproven sibling UUID DB must survive corruption handling", context.getDatabasePath(siblingUuidDb).exists())
            SQLiteDatabase
                .openDatabase(context.getDatabasePath(siblingUuidDb).absolutePath, null, SQLiteDatabase.OPEN_READONLY)
                .use { db ->
                    db.rawQuery("SELECT v FROM keep_marker", null).use { cursor ->
                        assertTrue(cursor.moveToFirst())
                        assertEquals("preserve-uuid-sibling", cursor.getString(0))
                    }
                }
            assertTrue("Sibling account DB must survive corruption handling", context.getDatabasePath(siblingDb).exists())
            runBlocking {
                assertEquals(listOf(siblingKey), siblingSearch.directoryPreview().map { it.storedSessionId })
                assertEquals(
                    listOf("siblingneedleomega"),
                    siblingSearch.historyPreview(siblingKey)?.messages?.map { it.content },
                )
                val siblingHits = siblingSearch.search("siblingneedleomega")
                assertTrue(siblingHits.isNotEmpty())
                assertTrue(siblingHits.any { it.entry.storedSessionId == siblingKey })
            }

            // Explicit user-triggered clear rotates KEY_OWNER so a fresh handle can index and search again.
            corruptSearch.clear()
            val rotatedOwner = pointerPrefs.getString(KEY_OWNER, null)
            assertNotNull(rotatedOwner)
            assertNotEquals(corruptOwner, rotatedOwner)
            val recoveredSearch = LocalSessionSearch(context, corruptNamespace)
            recoveredOwner = recoveredSearch.databaseOwner
            assertEquals(rotatedOwner, recoveredOwner)
            runBlocking {
                assertTrue(corruptSearch.search("corruptneedlealpha").isEmpty())
                val recoveredRead = recoveredSearch.beginHistoryRead(recoveredKey, 0)
                assertTrue(recoveredSearch.recordDirectory(listOf(recoveredEntry), snapshot = true))
                assertTrue(
                    recoveredSearch.recordHistory(
                        storedSessionId = recoveredKey,
                        messages = listOf(SessionMessage("assistant", "recoveredneedlegamma", serverId = 303L)),
                        latestPageHasMore = false,
                        read = recoveredRead,
                    ),
                )
                val recoveredHits = recoveredSearch.search("recoveredneedlegamma")
                assertTrue(recoveredHits.isNotEmpty())
                assertTrue(recoveredHits.any { it.entry.storedSessionId == recoveredKey })
            }
            assertTrue("Unproven sibling UUID DB must survive explicit clear", context.getDatabasePath(siblingUuidDb).exists())
            assertTrue("Sibling account DB must survive explicit clear", context.getDatabasePath(siblingDb).exists())
        } finally {
            context.getSharedPreferences(corruptNamespace, Context.MODE_PRIVATE).getString(KEY_OWNER, null)?.let {
                context.deleteDatabase("$corruptNamespace.$it.db")
            }
            context.getSharedPreferences(siblingNamespace, Context.MODE_PRIVATE).getString(KEY_OWNER, null)?.let {
                context.deleteDatabase("$siblingNamespace.$it.db")
            }
            recoveredOwner?.let { context.deleteDatabase("$corruptNamespace.$it.db") }
            context.deleteDatabase(corruptDb)
            context.deleteDatabase(siblingUuidDb)
            context.deleteDatabase(siblingDb)
            context.deleteSharedPreferences(corruptNamespace)
            context.deleteSharedPreferences(siblingNamespace)
            context.deleteSharedPreferences(corruptScope.chatFile)
            context.deleteSharedPreferences(siblingScope.chatFile)
        }
    }

    @Test
    fun truncatedDatabaseFailsClosedAndPreservesOwnerPointerAndSiblingRows() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val corruptScope = testScope("corrupt-trunc-$suffix")
        val siblingScope = testScope("sibling-trunc-$suffix")
        val corruptNamespace = corruptScope.searchDatabaseName
        val siblingNamespace = siblingScope.searchDatabaseName
        val corruptSearch = LocalSessionSearch(context, corruptNamespace)
        val siblingSearch = LocalSessionSearch(context, siblingNamespace)
        val corruptOwner = corruptSearch.databaseOwner
        val siblingOwner = siblingSearch.databaseOwner
        val corruptDb = "$corruptNamespace.$corruptOwner.db"
        val siblingDb = "$siblingNamespace.$siblingOwner.db"
        var recoveredOwner: String? = null
        val corruptKey = profileSessionKey("default", "sess-corrupt-trunc")
        val siblingKey = profileSessionKey("default", "sess-sibling-trunc")
        val recoveredKey = profileSessionKey("default", "sess-recovered-trunc")
        val corruptEntry =
            DirectorySession(
                sessionId = corruptKey,
                aliases = emptySet(),
                title = "corrupttruncatedentry",
                startedAt = 110L,
                running = false,
            )
        val siblingEntry =
            DirectorySession(
                sessionId = siblingKey,
                aliases = emptySet(),
                title = "siblingtruncatedentry",
                startedAt = 210L,
                running = false,
            )
        val recoveredEntry =
            DirectorySession(
                sessionId = recoveredKey,
                aliases = emptySet(),
                title = "recoveredtruncatedentry",
                startedAt = 310L,
                running = false,
            )
        try {
            runBlocking {
                val corruptRead = corruptSearch.beginHistoryRead(corruptKey, 0)
                assertTrue(corruptSearch.recordDirectory(listOf(corruptEntry), snapshot = true))
                assertTrue(
                    corruptSearch.recordHistory(
                        storedSessionId = corruptKey,
                        messages = listOf(SessionMessage("assistant", "truncatedneedlebeta", serverId = 501L)),
                        latestPageHasMore = false,
                        read = corruptRead,
                    ),
                )
                val siblingRead = siblingSearch.beginHistoryRead(siblingKey, 0)
                assertTrue(siblingSearch.recordDirectory(listOf(siblingEntry), snapshot = true))
                assertTrue(
                    siblingSearch.recordHistory(
                        storedSessionId = siblingKey,
                        messages = listOf(SessionMessage("assistant", "siblingtruncatedintact", serverId = 601L)),
                        latestPageHasMore = false,
                        read = siblingRead,
                    ),
                )
            }

            val corruptFile = context.getDatabasePath(corruptDb)
            assertTrue(corruptFile.length() > 512L)
            removeDbSidecars(context, corruptDb)
            val truncated = corruptFile.readBytes().copyOf(512)
            corruptFile.writeBytes(truncated)

            val reopened = LocalSessionSearch(context, corruptNamespace)
            assertEquals(corruptOwner, reopened.databaseOwner)
            val pointerPrefs = context.getSharedPreferences(corruptNamespace, Context.MODE_PRIVATE)
            assertEquals(corruptOwner, pointerPrefs.getString(KEY_OWNER, null))

            for (handle in listOf(corruptSearch, reopened)) {
                runBlocking {
                    assertTrue(handle.directoryPreview().isEmpty())
                    assertNull(handle.historyPreview(corruptKey))
                    assertNull(handle.offlineContent())
                    assertSearchThrowsSqliteException(handle, "truncatedneedlebeta", "siblingtruncatedintact", corruptEntry.title)
                    assertSearchThrowsSqliteException(handle, "siblingtruncatedintact", "truncatedneedlebeta", siblingEntry.title)
                    // Repeating search against the truncated DB must keep throwing cleanly without wedging.
                    assertSearchThrowsSqliteException(handle, "truncatedneedlebeta", "siblingtruncatedintact", corruptEntry.title)
                    assertFalse(
                        handle.recordHistory(
                            storedSessionId = corruptKey,
                            messages = listOf(SessionMessage("assistant", "posttruncatewrite", serverId = 502L)),
                            latestPageHasMore = false,
                        ),
                    )
                }
            }

            assertEquals(corruptOwner, pointerPrefs.getString(KEY_OWNER, null))
            assertTrue("Truncated DB file must be preserved", corruptFile.exists())
            assertTrue("Truncated DB bytes must remain intact", truncated.contentEquals(corruptFile.readBytes()))
            assertTrue("Sibling account DB must survive truncation handling", context.getDatabasePath(siblingDb).exists())
            runBlocking {
                assertEquals(listOf(siblingKey), siblingSearch.directoryPreview().map { it.storedSessionId })
                assertEquals(
                    listOf("siblingtruncatedintact"),
                    siblingSearch.historyPreview(siblingKey)?.messages?.map { it.content },
                )
                val siblingHits = siblingSearch.search("siblingtruncatedintact")
                assertTrue(siblingHits.isNotEmpty())
                assertTrue(siblingHits.any { it.entry.storedSessionId == siblingKey })
            }

            // Explicit user-triggered clear rotates KEY_OWNER so a fresh handle can index and search again.
            corruptSearch.clear()
            val rotatedOwner = pointerPrefs.getString(KEY_OWNER, null)
            assertNotNull(rotatedOwner)
            assertNotEquals(corruptOwner, rotatedOwner)
            val recoveredSearch = LocalSessionSearch(context, corruptNamespace)
            recoveredOwner = recoveredSearch.databaseOwner
            assertEquals(rotatedOwner, recoveredOwner)
            runBlocking {
                assertTrue(corruptSearch.search("truncatedneedlebeta").isEmpty())
                val recoveredRead = recoveredSearch.beginHistoryRead(recoveredKey, 0)
                assertTrue(recoveredSearch.recordDirectory(listOf(recoveredEntry), snapshot = true))
                assertTrue(
                    recoveredSearch.recordHistory(
                        storedSessionId = recoveredKey,
                        messages = listOf(SessionMessage("assistant", "recoveredneedledelta", serverId = 503L)),
                        latestPageHasMore = false,
                        read = recoveredRead,
                    ),
                )
                val recoveredHits = recoveredSearch.search("recoveredneedledelta")
                assertTrue(recoveredHits.isNotEmpty())
                assertTrue(recoveredHits.any { it.entry.storedSessionId == recoveredKey })
            }
            assertTrue("Sibling account DB must survive explicit clear", context.getDatabasePath(siblingDb).exists())
        } finally {
            context.getSharedPreferences(corruptNamespace, Context.MODE_PRIVATE).getString(KEY_OWNER, null)?.let {
                context.deleteDatabase("$corruptNamespace.$it.db")
            }
            context.getSharedPreferences(siblingNamespace, Context.MODE_PRIVATE).getString(KEY_OWNER, null)?.let {
                context.deleteDatabase("$siblingNamespace.$it.db")
            }
            recoveredOwner?.let { context.deleteDatabase("$corruptNamespace.$it.db") }
            context.deleteDatabase(corruptDb)
            context.deleteDatabase(siblingDb)
            context.deleteSharedPreferences(corruptNamespace)
            context.deleteSharedPreferences(siblingNamespace)
            context.deleteSharedPreferences(corruptScope.chatFile)
            context.deleteSharedPreferences(siblingScope.chatFile)
        }
    }
}
