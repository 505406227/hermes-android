package app.hermes.android

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

class LegacyRecordsCleanupDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private fun testScope(
        tag: String,
        user: String,
    ): AccountStorageScope =
        AccountStorageScope.forAccount(
            "https://$tag.example.invalid/".toHttpUrl(),
            NativeAccountIdentity(user, "local"),
        )

    private fun simplePrefName(
        kind: String,
        scopeKey: String,
    ): String = accountPreferenceName(kind, UUID.nameUUIDFromBytes(scopeKey.encodeToByteArray()))

    private fun writePref(
        context: Context,
        name: String,
        key: String,
        value: String,
    ) {
        context
            .getSharedPreferences(name, Context.MODE_PRIVATE)
            .edit()
            .putString(key, value)
            .commit()
    }

    private fun prefFile(
        context: Context,
        name: String,
    ): File = File(File(context.dataDir, "shared_prefs"), "$name.xml")

    private fun avatarFile(
        context: Context,
        scopeKey: String,
        login: String,
        fileName: String,
    ): File {
        val dir = File(context.filesDir, "bot-avatars/${LegacyRecordsCleaner.scopeHash(scopeKey)}/$login")
        dir.mkdirs()
        return File(dir, fileName).also { it.writeBytes(byteArrayOf(1, 2, 3, 4)) }
    }

    private fun storageAccess(
        context: Context,
        scope: AccountStorageScope,
        search: LocalSessionSearch,
        migration: LocalDataMigration,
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
            legacyRecords = LegacyRecordsCleaner(context, scope, migration),
            current = { true },
        )

    @Test
    fun emptyStateProtectsMigratableSingleSlotQuarantineRetiredCachesAndUnknownFormats() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val origin = "https://migratable-$suffix.example.invalid/".toHttpUrl()
        val acct = testScope("migratable-$suffix", "user-1")
        val prev = AccountStorageScope.beforeProviders(origin, "user-1")
        val imported = acct.legacyImport()
        val indexPrefs = context.getSharedPreferences("mo_dashboard_local_spaces", Context.MODE_PRIVATE)
        val search = LocalSessionSearch(context, acct.searchDatabaseName)
        val migration = LocalDataMigration(context)
        val createdPrefs = mutableListOf<String>()
        val createdDbs = mutableListOf<String>()
        val createdDirs = mutableListOf<File>()
        try {
            indexPrefs
                .edit()
                .putString(acct.identity, "primary")
                .putString(prev.identity, "primary")
                .putString("previous-owner:${prev.identity}", acct.identity)
                .commit()
            writePref(context, prev.chatFile, "mo_composer_draft:new", "unclaimed-migratable-draft")
            writePref(context, imported.chatFile, "old", "quarantined-keep")
            createdPrefs += listOf(prev.chatFile, imported.chatFile)

            val retiredDb = "${acct.searchDatabaseName}.${UUID.randomUUID()}.db"
            context.openOrCreateDatabase(retiredDb, Context.MODE_PRIVATE, null).close()
            val prevRetiredDb = "${prev.searchDatabaseName}.${UUID.randomUUID()}.db"
            context.openOrCreateDatabase(prevRetiredDb, Context.MODE_PRIVATE, null).close()
            createdDbs += listOf(retiredDb, prevRetiredDb)

            val activeLogin = UUID.randomUUID().toString()
            val retiredLogin = UUID.randomUUID().toString()
            val botPrefs = simplePrefName("bot-profiles", acct.key)
            writePref(context, botPrefs, "login", activeLogin)
            createdPrefs += botPrefs
            val activeAvatar = avatarFile(context, acct.key, activeLogin, "alpha.png")
            val retiredAvatar = avatarFile(context, acct.key, retiredLogin, "alpha.png")
            createdDirs += File(context.filesDir, "bot-avatars/${LegacyRecordsCleaner.scopeHash(acct.key)}")

            val unknownV2 = JSONArray().put(JSONObject().put("future_schema", 99)).toString()
            acct
                .chatPreferences(context)
                .edit()
                .putString(KEY_SESSIONS, unknownV2)
                .putString("last_run_id", "orphan-protected-by-unknown-v2")
                .putString("mo_composer_draft:new", "active-draft")
                .commit()
            createdPrefs += acct.chatFile

            // Cleaner reports zero items and does NOT touch retiredDb before DataAndStorage opens search DB.
            assertFalse(runBlocking { LegacyRecordsCleaner(context, acct, migration).inspect().hasItems })
            assertTrue(context.getDatabasePath(retiredDb).exists())

            val singleSlotScope = testScope("single-$suffix", "user-s")
            val validV2 =
                JSONArray()
                    .put(encodeSavedSession(SavedSession(sid = "old-valid", botProfile = "alpha", updatedAt = 2_000L)))
                    .toString()
            singleSlotScope
                .chatPreferences(context)
                .edit()
                .putString(KEY_SESSIONS, validV2)
                .putString("session_id", "old-s")
                .putString("last_run_id", "old-run")
                .commit()
            createdPrefs += singleSlotScope.chatFile
            assertFalse(runBlocking { LegacyRecordsCleaner(context, singleSlotScope, migration).inspect().hasItems })

            val access = storageAccess(context, acct, search, migration, suffix)
            ui.setContent { HermesTheme { DataAndStorage(access = access, onBack = {}) } }
            ui.waitUntil(5_000L) {
                runCatching { ui.onNodeWithTag("legacy-records-empty").fetchSemanticsNode() }.isSuccess
            }
            ui.onNodeWithTag("legacy-records-empty").performScrollTo().assertIsDisplayed()
            ui.onNodeWithTag("legacy-records-clean-button").performScrollTo().assertIsNotEnabled()

            assertTrue(prefFile(context, prev.chatFile).exists())
            assertTrue(prefFile(context, imported.chatFile).exists())
            assertTrue(context.getDatabasePath(retiredDb).exists())
            assertTrue(context.getDatabasePath(prevRetiredDb).exists())
            assertTrue(activeAvatar.exists())
            assertTrue(retiredAvatar.exists())
            assertEquals("orphan-protected-by-unknown-v2", acct.chatPreferences(context).getString("last_run_id", null))
            assertEquals("old-run", singleSlotScope.chatPreferences(context).getString("last_run_id", null))
        } finally {
            indexPrefs
                .edit()
                .remove(acct.identity)
                .remove(prev.identity)
                .remove("previous-owner:${prev.identity}")
                .commit()
            createdPrefs.forEach { context.deleteSharedPreferences(it) }
            createdDbs.forEach { context.deleteDatabase(it) }
            context.deleteDatabase("${acct.searchDatabaseName}.${search.databaseOwner}.db")
            context.deleteSharedPreferences(acct.searchDatabaseName)
            createdDirs.forEach { it.deleteRecursively() }
        }
    }

    @Test
    fun previewConfirmCleanRefreshesAndPreservesChatsDbsPointersAndOtherAccount() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val originA = "https://acct-a-$suffix.example.invalid/".toHttpUrl()
        val identityA = NativeAccountIdentity("user-a", "local")
        val baseA = AccountStorageScope.forAccount(originA, identityA)
        val prevA = AccountStorageScope.beforeProviders(originA, "user-a")
        val originB = "https://acct-b-$suffix.example.invalid/".toHttpUrl()
        val identityB = NativeAccountIdentity("user-b", "local")
        val baseB = AccountStorageScope.forAccount(originB, identityB)
        val prevB = AccountStorageScope.beforeProviders(originB, "user-b")
        val indexPrefs = context.getSharedPreferences("mo_dashboard_local_spaces", Context.MODE_PRIVATE)
        val migration = LocalDataMigration(context)
        val cleanupPrefs = mutableListOf<String>()
        val cleanupDbs = mutableListOf<String>()
        val cleanupDirs = mutableListOf<File>()
        try {
            indexPrefs
                .edit()
                .putString(baseA.identity, "primary")
                .putString(prevA.identity, "primary")
                .putString(baseB.identity, "primary")
                .putString(prevB.identity, "primary")
                .putString("previous-owner:${prevB.identity}", baseB.identity)
                .commit()
            migration.open(originA, identityA, upgradeOwner = identityA)

            val validV2A =
                JSONArray()
                    .put(encodeSavedSession(SavedSession(sid = "valid-old", botProfile = "alpha", updatedAt = 2_000L)))
                    .put(
                        encodeSavedSession(
                            SavedSession(
                                sid = "readonly-legacy",
                                botProfile = "beta",
                                legacyUnattachable = true,
                                updatedAt = 1_500L,
                            ),
                        ),
                    ).toString()
            baseA
                .chatPreferences(context)
                .edit()
                .putString(KEY_SESSIONS, validV2A)
                .putString("mo_composer_draft:new", "keep-this-draft")
                .commit()
            writePref(context, prevA.chatFile, "old", "prev-chat-must-stay")
            val prevShelvesA = simplePrefName("shelves", prevA.key)
            writePref(context, prevShelvesA, "shelf-1", "migrated-value")
            cleanupPrefs += listOf(baseA.chatFile, prevA.chatFile, prevShelvesA)

            // Source search DB + owner pref MUST survive under #922.
            val prevSearchA = LocalSessionSearch(context, prevA.searchDatabaseName)
            runBlocking { prevSearchA.recordDirectory(emptyList()) }
            val prevMigratedDbA = "${prevA.searchDatabaseName}.${prevSearchA.databaseOwner}.db"
            val prevRetiredDbA = "${prevA.searchDatabaseName}.${UUID.randomUUID()}.db"
            context.openOrCreateDatabase(prevRetiredDbA, Context.MODE_PRIVATE, null).close()
            cleanupPrefs += prevA.searchDatabaseName
            cleanupDbs += listOf(prevMigratedDbA, prevRetiredDbA)

            // Migrated PNG avatar inside prevA's active login dir vs retired login PNG, non-PNG & login pointer pref.
            val prevActiveLoginA = UUID.randomUUID().toString()
            val prevRetiredLoginA = UUID.randomUUID().toString()
            val prevBotPrefsA = simplePrefName("bot-profiles", prevA.key)
            writePref(context, prevBotPrefsA, "login", prevActiveLoginA)
            cleanupPrefs += prevBotPrefsA
            val prevMigratedPngA = avatarFile(context, prevA.key, prevActiveLoginA, "alpha.png")
            val prevUnmigratedNotesA = avatarFile(context, prevA.key, prevActiveLoginA, "notes.txt")
            val prevRetiredAvatarA = avatarFile(context, prevA.key, prevRetiredLoginA, "alpha.png")
            cleanupDirs += File(context.filesDir, "bot-avatars/${LegacyRecordsCleaner.scopeHash(prevA.key)}")

            migration.claimLegacy(baseA)
            val activeA = migration.open(originA, identityA)
            assertEquals(baseA.recovered().key, activeA.key)
            val activeShelvesA = simplePrefName("shelves", activeA.key)
            cleanupPrefs += listOf(activeA.chatFile, activeA.searchDatabaseName, activeShelvesA)
            cleanupPrefs += simplePrefName("bot-profiles", activeA.key)
            cleanupDirs += File(context.filesDir, "bot-avatars/${LegacyRecordsCleaner.scopeHash(activeA.key)}")
            val searchA = LocalSessionSearch(context, activeA.searchDatabaseName)
            cleanupDbs += "${activeA.searchDatabaseName}.${searchA.databaseOwner}.db"

            // Protected `-imported` quarantine and orphaned last_run_id in activeA.
            val importedA = activeA.legacyImport()
            writePref(context, importedA.chatFile, "old", "quarantined-keep")
            cleanupPrefs += importedA.chatFile
            activeA
                .chatPreferences(context)
                .edit()
                .putString("last_run_id", "orphan-run-a")
                .commit()

            // Account B completed migration + duplicate shelves + orphaned last_run_id + draft -> MUST stay untouched!
            val prevShelvesB = simplePrefName("shelves", prevB.key)
            writePref(context, prevShelvesB, "shelf-b", "b-val")
            writePref(context, baseB.chatFile, "mo_composer_draft:new", "acct-b-active-draft")
            migration.claimLegacy(baseB)
            val activeB = migration.open(originB, identityB)
            activeB
                .chatPreferences(context)
                .edit()
                .putString("last_run_id", "orphan-run-b")
                .commit()
            cleanupPrefs +=
                listOf(
                    baseB.chatFile,
                    prevB.chatFile,
                    prevShelvesB,
                    activeB.chatFile,
                    simplePrefName("shelves", activeB.key),
                )

            val access = storageAccess(context, activeA, searchA, migration, suffix)
            ui.setContent { HermesTheme { DataAndStorage(access = access, onBack = {}) } }
            ui.waitUntil(5_000L) {
                runCatching { ui.onNodeWithTag("legacy-records-clean-button").fetchSemanticsNode() }.isSuccess
            }
            // No silent cleanup on open.
            assertTrue(prefFile(context, prevShelvesA).exists())
            assertTrue(prevMigratedPngA.exists())
            assertEquals("orphan-run-a", activeA.chatPreferences(context).getString("last_run_id", null))

            ui.onNodeWithText("已完成迁移的旧版原件").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("孤立的旧运行标记").performScrollTo().assertIsDisplayed()
            ui
                .onNodeWithTag("legacy-records-clean-button")
                .performScrollTo()
                .assertIsEnabled()
                .performClick()

            ui.onNodeWithText("清理旧记录？").assertIsDisplayed()
            ui.onNodeWithText("不承诺系统等量释放可用空间", substring = true).assertIsDisplayed()
            ui.onNodeWithText("取消").performClick()
            assertTrue(prefFile(context, prevShelvesA).exists())
            assertEquals("orphan-run-a", activeA.chatPreferences(context).getString("last_run_id", null))

            ui.onNodeWithTag("legacy-records-clean-button").performScrollTo().performClick()
            ui.onNodeWithText("确认清理").performClick()
            ui.waitUntil(10_000L) {
                runCatching { ui.onNodeWithTag("legacy-records-empty").fetchSemanticsNode() }.isSuccess
            }
            ui.onNodeWithTag("legacy-records-clean-button").performScrollTo().assertIsNotEnabled()

            // Proven duplicates & orphaned last_run_id removed.
            assertFalse(prefFile(context, prevShelvesA).exists())
            assertFalse(prevMigratedPngA.exists())
            assertFalse(activeA.chatPreferences(context).contains("last_run_id"))

            // #922: whole chat prefs, source DBs, owner/login pointers, retired items & quarantine ALL survive!
            assertTrue(prefFile(context, baseA.chatFile).exists())
            assertTrue(prefFile(context, prevA.chatFile).exists())
            assertTrue(context.getDatabasePath(prevMigratedDbA).exists())
            assertTrue(context.getDatabasePath(prevRetiredDbA).exists())
            assertTrue(prefFile(context, prevA.searchDatabaseName).exists())
            assertTrue(prefFile(context, prevBotPrefsA).exists())
            assertTrue(prevUnmigratedNotesA.exists())
            assertTrue(prevRetiredAvatarA.exists())
            assertTrue(prefFile(context, importedA.chatFile).exists())

            // Account A active data preserved.
            assertTrue(File(migration.activeBotAvatarDir(activeA)!!, "alpha.png").exists())
            assertEquals("migrated-value", context.getSharedPreferences(activeShelvesA, Context.MODE_PRIVATE).getString("shelf-1", null))
            assertEquals("keep-this-draft", activeA.chatPreferences(context).getString("mo_composer_draft:new", null))
            val remainingSids =
                readSavedSessionIndex(activeA.chatPreferences(context))
                    .entries
                    .map { it.sid }
                    .toSet()
            assertEquals(setOf("valid-old", "readonly-legacy"), remainingSids)
            assertEquals("recovered", indexPrefs.getString(baseA.identity, null))

            // Account B 100% untouched.
            assertTrue(prefFile(context, prevShelvesB).exists())
            assertEquals("orphan-run-b", activeB.chatPreferences(context).getString("last_run_id", null))
            assertEquals("acct-b-active-draft", activeB.chatPreferences(context).getString("mo_composer_draft:new", null))
        } finally {
            indexPrefs
                .edit()
                .remove(baseA.identity)
                .remove("recovered-sources:${baseA.identity}")
                .remove(prevA.identity)
                .remove("previous-owner:${prevA.identity}")
                .remove(baseB.identity)
                .remove("recovered-sources:${baseB.identity}")
                .remove(prevB.identity)
                .remove("previous-owner:${prevB.identity}")
                .commit()
            cleanupPrefs.forEach { context.deleteSharedPreferences(it) }
            cleanupDbs.forEach { context.deleteDatabase(it) }
            cleanupDirs.forEach { it.deleteRecursively() }
        }
    }

    @Test
    fun enforcesRecordedSourcesOnlySiblingsSwitchKeyDiffAndLegacyRecoveredFailClosed() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val suffix = UUID.randomUUID().toString().replace("-", "")
            val indexPrefs = context.getSharedPreferences("mo_dashboard_local_spaces", Context.MODE_PRIVATE)
            val migration = LocalDataMigration(context)
            val cleanupPrefs = mutableListOf<String>()
            val cleanupDirs = mutableListOf<File>()
            val cleanupIndexKeys = mutableListOf<String>()
            try {
                // C1-A: LEGACY_IMPORTED -> RECOVERED with PREVIOUS_OWNER set MUST NOT include unmigrated `prev`.
                val originC1a = "https://c1a-$suffix.example.invalid/".toHttpUrl()
                val scopeC1a = AccountStorageScope.forAccount(originC1a, NativeAccountIdentity("user-c1a", "local"))
                val prevC1a = AccountStorageScope.beforeProviders(originC1a, "user-c1a")
                indexPrefs
                    .edit()
                    .putString(scopeC1a.identity, "imported")
                    .putString(prevC1a.identity, "primary")
                    .putString("previous-owner:${prevC1a.identity}", scopeC1a.identity)
                    .commit()
                cleanupIndexKeys +=
                    listOf(
                        scopeC1a.identity,
                        "recovered-sources:${scopeC1a.identity}",
                        prevC1a.identity,
                        "previous-owner:${prevC1a.identity}",
                    )
                val primaryShelvesC1a = simplePrefName("shelves", scopeC1a.key)
                val prevShelvesC1a = simplePrefName("shelves", prevC1a.key)
                writePref(context, primaryShelvesC1a, "k", "v")
                writePref(context, prevShelvesC1a, "k", "unmigrated-prev")
                cleanupPrefs += listOf(primaryShelvesC1a, prevShelvesC1a, simplePrefName("shelves", scopeC1a.recovered().key))
                migration.claimLegacy(scopeC1a.recovering())
                val c1aReview = LegacyRecordsCleaner(context, scopeC1a.recovered(), migration).inspect()
                assertTrue(c1aReview.files.any { it.prefName == primaryShelvesC1a })
                assertTrue(c1aReview.files.none { it.prefName == prevShelvesC1a })

                // C1-B: prev == PRIMARY -> unmigrated prev.recovered() sibling MUST NOT be included.
                val originC1b = "https://c1b-$suffix.example.invalid/".toHttpUrl()
                val scopeC1b = AccountStorageScope.forAccount(originC1b, NativeAccountIdentity("user-c1b", "local"))
                val prevC1b = AccountStorageScope.beforeProviders(originC1b, "user-c1b")
                indexPrefs
                    .edit()
                    .putString(scopeC1b.identity, "primary")
                    .putString(prevC1b.identity, "primary")
                    .putString("previous-owner:${prevC1b.identity}", scopeC1b.identity)
                    .commit()
                cleanupIndexKeys +=
                    listOf(
                        scopeC1b.identity,
                        "recovered-sources:${scopeC1b.identity}",
                        prevC1b.identity,
                        "previous-owner:${prevC1b.identity}",
                    )
                val prevShelvesC1b = simplePrefName("shelves", prevC1b.key)
                val prevRecShelvesC1b = simplePrefName("shelves", prevC1b.recovered().key)
                writePref(context, prevShelvesC1b, "k", "v")
                writePref(context, prevRecShelvesC1b, "k", "unmigrated-sibling")
                cleanupPrefs += listOf(prevShelvesC1b, prevRecShelvesC1b, simplePrefName("shelves", scopeC1b.recovered().key))
                migration.claimLegacy(scopeC1b)
                val c1bReview = LegacyRecordsCleaner(context, scopeC1b.recovered(), migration).inspect()
                assertTrue(c1bReview.files.any { it.prefName == prevShelvesC1b })
                assertTrue(c1bReview.files.none { it.prefName == prevRecShelvesC1b })

                // Pre-existing RECOVERED without `recovered-sources:` fails closed.
                val legacyRec = testScope("no-proof-$suffix", "user-np")
                indexPrefs.edit().putString(legacyRec.identity, "recovered").commit()
                cleanupIndexKeys += legacyRec.identity
                val npShelves = simplePrefName("shelves", legacyRec.key)
                writePref(context, npShelves, "k", "v")
                cleanupPrefs += npShelves
                assertFalse(LegacyRecordsCleaner(context, legacyRec.recovered(), migration).inspect().hasItems)

                // H1 + switch + key mismatch + rewrite + new file protection.
                val originH1 = "https://h1-$suffix.example.invalid/".toHttpUrl()
                val baseH1 = AccountStorageScope.forAccount(originH1, NativeAccountIdentity("user-h1", "local"))
                val prevH1 = AccountStorageScope.beforeProviders(originH1, "user-h1")
                indexPrefs
                    .edit()
                    .putString(baseH1.identity, "primary")
                    .putString(prevH1.identity, "primary")
                    .putString("previous-owner:${prevH1.identity}", baseH1.identity)
                    .commit()
                cleanupIndexKeys +=
                    listOf(
                        baseH1.identity,
                        "recovered-sources:${baseH1.identity}",
                        prevH1.identity,
                        "previous-owner:${prevH1.identity}",
                    )
                val h1Shelves = simplePrefName("shelves", baseH1.key)
                writePref(context, h1Shelves, "k", "v1")
                val h1ActiveLogin = UUID.randomUUID().toString()
                val h1BotPrefs = simplePrefName("bot-profiles", baseH1.key)
                writePref(context, h1BotPrefs, "login", h1ActiveLogin)
                val h1Avatar = avatarFile(context, baseH1.key, h1ActiveLogin, "alpha.png")
                cleanupPrefs += listOf(h1Shelves, h1BotPrefs)
                cleanupDirs += File(context.filesDir, "bot-avatars/${LegacyRecordsCleaner.scopeHash(baseH1.key)}")

                migration.claimLegacy(baseH1)
                val activeH1 = baseH1.recovered()
                cleanupPrefs +=
                    listOf(
                        activeH1.chatFile,
                        simplePrefName("shelves", activeH1.key),
                        simplePrefName("bot-profiles", activeH1.key),
                    )
                cleanupDirs += File(context.filesDir, "bot-avatars/${LegacyRecordsCleaner.scopeHash(activeH1.key)}")
                writePref(context, activeH1.chatFile, "last_run_id", "run-v1")

                val cleanerH1 = LegacyRecordsCleaner(context, activeH1, migration)
                val preview = cleanerH1.inspect()
                assertTrue(preview.hasItems)

                // Switched account reports all items as protected/changed and 0 failed.
                val switched = cleanerH1.clean(preview, current = { false })
                assertEquals(0, switched.removedItems)
                assertEquals(preview.totalItems, switched.protectedOrChangedItems)
                assertEquals(0, switched.failedItems)

                // H1: create unpreviewed `.xml.bak` sibling AFTER preview, plus rewrite `last_run_id` and add new file.
                val prefBak = File(File(context.dataDir, "shared_prefs"), "$h1Shelves.xml.bak").apply { writeText("<map/>") }
                val addedAvatar = File(h1Avatar.parentFile, "new.png").apply { writeBytes(byteArrayOf(7, 8, 9)) }
                writePref(context, activeH1.chatFile, "last_run_id", "run-v2-rewritten")

                val staleClean = cleanerH1.clean(preview, current = { true })
                assertTrue(staleClean.protectedOrChangedItems >= 2)
                assertEquals(0, staleClean.failedItems)
                assertTrue(prefFile(context, h1Shelves).exists())
                assertTrue(prefBak.exists())
                assertTrue(addedAvatar.exists())
                assertEquals("run-v2-rewritten", activeH1.chatPreferences(context).getString("last_run_id", null))
                prefBak.delete()
                assertFalse(h1Avatar.exists())

                // Adding an unmigrated extra key to source simple pref blocks deletion!
                writePref(context, h1Shelves, "extra-only-in-source", "keep-me")
                val afterExtraKey = cleanerH1.inspect()
                assertTrue(afterExtraKey.files.none { it.prefName == h1Shelves })
            } finally {
                indexPrefs.edit().apply { cleanupIndexKeys.forEach(::remove) }.commit()
                cleanupPrefs.forEach { context.deleteSharedPreferences(it) }
                cleanupDirs.forEach { it.deleteRecursively() }
            }
        }
}
