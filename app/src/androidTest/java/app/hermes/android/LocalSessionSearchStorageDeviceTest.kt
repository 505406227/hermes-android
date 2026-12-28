package app.hermes.android

import android.content.Context
import android.database.sqlite.SQLiteDatabase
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
}
