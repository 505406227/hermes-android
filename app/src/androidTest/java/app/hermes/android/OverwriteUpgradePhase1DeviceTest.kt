package app.hermes.android

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.UUID

@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class TwoPhaseOverwriteUpgradeDrill

internal object OverwriteUpgradeCiSupport {
    const val MARKER_PREFS = "overwrite_upgrade_ci_marker"
    const val ORIGIN = "https://upgrade-ci-synthetic.example.invalid/"
    const val USER_ID = "upgrade-ci-user"
    const val PROVIDER = "local"
    const val ACCESS_TOKEN = "tok_upgrade_ci_synthetic_access"
    const val REFRESH_TOKEN = "tok_upgrade_ci_synthetic_refresh"
    const val LOGIN_ID = "login-upgrade-ci"
    const val EXPIRES_AT_SECONDS = 4_102_444_800L
    const val SESSION_ID = "sess-upgrade-ci-1"
    const val SESSION_TITLE = "Upgrade CI Session"
    const val DEFAULT_PROFILE = "default"
    const val SECOND_PROFILE = "ops"
    const val HISTORY_TEXT = "pre-upgrade-assistant-reply"
    const val DRAFT_TEXT = "pre-upgrade-unsent-draft"
    const val ARG_EXPECTED_TARGET_VERSION_CODE = "expectedTargetVersionCode"

    const val KEY_EXPECTED_TARGET_VERSION_CODE = "expected_target_version_code"
    const val KEY_BASE_VERSION_CODE = "base_version_code"
    const val KEY_FIRST_INSTALL_TIME = "first_install_time"
    const val KEY_LAST_UPDATE_TIME = "last_update_time"
    const val KEY_BASE_PID = "base_pid"
    const val KEY_SIGNER_SHA256 = "signer_sha256"
    const val KEY_ORIGIN = "origin"
    const val KEY_DRAFT_SLOT = "draft_slot"
    const val KEY_PREVIEW_KEY = "preview_key"
    const val KEY_DB_NAME = "db_name"

    fun identity(): NativeAccountIdentity = NativeAccountIdentity(USER_ID, PROVIDER)

    fun storageScope(): AccountStorageScope = AccountStorageScope.forAccount(ORIGIN.toHttpUrl(), identity())

    fun emptyIndexSnapshot(): SavedSessionIndexSnapshot =
        SavedSessionIndexSnapshot(
            entries = emptyList(),
            source = SavedSessionSource.V2,
            hasRawV2Key = true,
            hasLegacyKeys = false,
        )

    fun packageInfo(context: Context): PackageInfo =
        context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
        )

    fun signerSha256(info: PackageInfo): String {
        val signer =
            checkNotNull(info.signingInfo?.apkContentsSigners?.firstOrNull()) {
                "Missing APK signing certificate"
            }
        return MessageDigest
            .getInstance("SHA-256")
            .digest(signer.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    fun clearSyntheticState(context: Context) {
        val origin = ORIGIN.toHttpUrl()
        val storage = AccountStorageScope.forAccount(origin, identity())
        val dbName = storage.searchDatabaseName
        val accountHash = UUID.nameUUIDFromBytes(storage.key.trimEnd('/').toByteArray(Charsets.UTF_8)).toString()

        runCatching { KeystoreNativeCredentialStore(context, origin.toString()).write(null) }
        storage
            .chatPreferences(context)
            .edit()
            .clear()
            .commit()
        context.deleteSharedPreferences(storage.chatFile)

        val profilePrefsName = "mo.bot-profiles.$accountHash"
        context
            .getSharedPreferences(profilePrefsName, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context.deleteSharedPreferences(profilePrefsName)
        File(context.filesDir, "bot-avatars/$accountHash").deleteRecursively()
        File(context.filesDir, "delivery-evidence/${phoneTextDigest(storage.key)}").deleteRecursively()

        val dbPrefix = "$dbName."
        context.databaseList().filter { it.startsWith(dbPrefix) }.forEach(context::deleteDatabase)
        context
            .getSharedPreferences(dbName, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context.deleteSharedPreferences(dbName)

        context
            .getSharedPreferences(MARKER_PREFS, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context.deleteSharedPreferences(MARKER_PREFS)
    }
}

@TwoPhaseOverwriteUpgradeDrill
@RunWith(AndroidJUnit4::class)
class OverwriteUpgradePhase1DeviceTest {
    @Test
    fun seedPreUpgradeDataAndRecordBaseline() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val rawExpectedTarget =
            InstrumentationRegistry
                .getArguments()
                .getString(OverwriteUpgradeCiSupport.ARG_EXPECTED_TARGET_VERSION_CODE)
                ?.trim()
        val expectedTargetVersionCode =
            requireNotNull(rawExpectedTarget?.toLongOrNull()) {
                "Missing or invalid instrumentation arg " +
                    "'${OverwriteUpgradeCiSupport.ARG_EXPECTED_TARGET_VERSION_CODE}': $rawExpectedTarget"
            }
        assertTrue(
            "Expected target versionCode > 1, got $expectedTargetVersionCode",
            expectedTargetVersionCode > 1L,
        )
        val info = OverwriteUpgradeCiSupport.packageInfo(context)
        assertEquals(
            "Expected debug base versionCode ${expectedTargetVersionCode - 1L}, got ${info.longVersionCode}",
            expectedTargetVersionCode - 1L,
            info.longVersionCode,
        )
        val signerSha256 = OverwriteUpgradeCiSupport.signerSha256(info)
        val basePid = Process.myPid()

        OverwriteUpgradeCiSupport.clearSyntheticState(context)

        var succeeded = false
        try {
            val origin = OverwriteUpgradeCiSupport.ORIGIN.toHttpUrl()
            val identity = OverwriteUpgradeCiSupport.identity()
            val storage = AccountStorageScope.forAccount(origin, identity)
            val previewKey =
                profileSessionKey(
                    OverwriteUpgradeCiSupport.DEFAULT_PROFILE,
                    OverwriteUpgradeCiSupport.SESSION_ID,
                )
            val draftSlot =
                localSessionSlot(
                    OverwriteUpgradeCiSupport.DEFAULT_PROFILE,
                    OverwriteUpgradeCiSupport.SESSION_ID,
                    false,
                )
            val dbName = storage.searchDatabaseName
            val now = System.currentTimeMillis()

            val credentialStore = KeystoreNativeCredentialStore(context, origin.toString())
            credentialStore.write(
                NativeCredentials(
                    accessToken = OverwriteUpgradeCiSupport.ACCESS_TOKEN,
                    refreshToken = OverwriteUpgradeCiSupport.REFRESH_TOKEN,
                    expiresAtSeconds = OverwriteUpgradeCiSupport.EXPIRES_AT_SECONDS,
                    userId = identity.userId,
                    provider = identity.provider,
                    loginId = OverwriteUpgradeCiSupport.LOGIN_ID,
                ),
            )

            val profileCache = BotProfileCache(context, storage.key)
            val directory =
                NativeProfileDirectory(
                    OverwriteUpgradeCiSupport.DEFAULT_PROFILE,
                    listOf(OverwriteUpgradeCiSupport.DEFAULT_PROFILE, OverwriteUpgradeCiSupport.SECOND_PROFILE),
                )
            profileCache.saveDirectory(directory)

            val search = LocalSessionSearch(context, dbName)
            val directoryEntry =
                DirectorySession(
                    sessionId = OverwriteUpgradeCiSupport.SESSION_ID,
                    aliases = setOf(OverwriteUpgradeCiSupport.SESSION_ID),
                    title = OverwriteUpgradeCiSupport.SESSION_TITLE,
                    startedAt = now,
                    running = false,
                    lastActiveAt = now,
                    storedSessionId = previewKey,
                    lineageRootId = OverwriteUpgradeCiSupport.SESSION_ID,
                    messageCount = 1,
                )
            runBlocking {
                assertTrue(search.recordDirectory(listOf(directoryEntry), snapshot = true))
                val read = search.beginHistoryRead(previewKey, 0)
                assertTrue(
                    search.recordHistory(
                        storedSessionId = previewKey,
                        messages =
                            listOf(
                                SessionMessage(
                                    role = "assistant",
                                    content = OverwriteUpgradeCiSupport.HISTORY_TEXT,
                                    serverId = 1L,
                                ),
                            ),
                        latestPageHasMore = false,
                        read = read,
                    ),
                )
            }

            val prefs = storage.chatPreferences(context)
            val drafts = ComposerDraftStore(prefs)
            assertTrue(drafts.save(draftSlot, ComposerQueue(), OverwriteUpgradeCiSupport.DRAFT_TEXT))
            val savedRow =
                SavedSession(
                    sid = OverwriteUpgradeCiSupport.SESSION_ID,
                    title = OverwriteUpgradeCiSupport.SESSION_TITLE,
                    updatedAt = now,
                    botProfile = OverwriteUpgradeCiSupport.DEFAULT_PROFILE,
                )
            val indexCommitted =
                prefs
                    .edit()
                    .apply {
                        writeSavedSessionIndex(
                            editor = this,
                            sessions = listOf(savedRow),
                            snapshot = OverwriteUpgradeCiSupport.emptyIndexSnapshot(),
                            now = now,
                            draftStorage = ChatPreferences.of(prefs),
                        )
                    }.commit()
            assertTrue("Failed to commit saved session index", indexCommitted)

            val marker = context.getSharedPreferences(OverwriteUpgradeCiSupport.MARKER_PREFS, Context.MODE_PRIVATE)
            val markerCommitted =
                marker
                    .edit()
                    .putLong(OverwriteUpgradeCiSupport.KEY_EXPECTED_TARGET_VERSION_CODE, expectedTargetVersionCode)
                    .putLong(OverwriteUpgradeCiSupport.KEY_BASE_VERSION_CODE, info.longVersionCode)
                    .putLong(OverwriteUpgradeCiSupport.KEY_FIRST_INSTALL_TIME, info.firstInstallTime)
                    .putLong(OverwriteUpgradeCiSupport.KEY_LAST_UPDATE_TIME, info.lastUpdateTime)
                    .putInt(OverwriteUpgradeCiSupport.KEY_BASE_PID, basePid)
                    .putString(OverwriteUpgradeCiSupport.KEY_SIGNER_SHA256, signerSha256)
                    .putString(OverwriteUpgradeCiSupport.KEY_ORIGIN, origin.toString())
                    .putString(OverwriteUpgradeCiSupport.KEY_DRAFT_SLOT, draftSlot)
                    .putString(OverwriteUpgradeCiSupport.KEY_PREVIEW_KEY, previewKey)
                    .putString(OverwriteUpgradeCiSupport.KEY_DB_NAME, dbName)
                    .commit()
            assertTrue("Failed to commit overwrite upgrade marker", markerCommitted)

            val storedCreds = credentialStore.read()
            assertNotNull(storedCreds)
            assertEquals(OverwriteUpgradeCiSupport.USER_ID, storedCreds!!.userId)
            assertEquals(OverwriteUpgradeCiSupport.PROVIDER, storedCreds.provider)
            assertEquals(OverwriteUpgradeCiSupport.ACCESS_TOKEN, storedCreds.accessToken)
            assertEquals(OverwriteUpgradeCiSupport.REFRESH_TOKEN, storedCreds.refreshToken)
            assertEquals(OverwriteUpgradeCiSupport.LOGIN_ID, storedCreds.loginId)

            val storedDir = BotProfileCache(context, storage.key).directory()
            assertNotNull(storedDir)
            assertEquals(OverwriteUpgradeCiSupport.DEFAULT_PROFILE, storedDir!!.defaultProfile)
            assertEquals(
                listOf(OverwriteUpgradeCiSupport.DEFAULT_PROFILE, OverwriteUpgradeCiSupport.SECOND_PROFILE),
                storedDir.profiles,
            )

            runBlocking {
                val previewDir = search.directoryPreview()
                assertTrue(previewDir.any { it.sessionId == OverwriteUpgradeCiSupport.SESSION_ID })
                val previewHistory = search.historyPreview(previewKey)
                assertNotNull(previewHistory)
                assertTrue(previewHistory!!.messages.any { it.content == OverwriteUpgradeCiSupport.HISTORY_TEXT })
            }

            assertEquals(OverwriteUpgradeCiSupport.DRAFT_TEXT, drafts.read(draftSlot))
            val savedEntries = readSavedSessionIndex(prefs).entries
            assertTrue(
                savedEntries.any {
                    it.sid == OverwriteUpgradeCiSupport.SESSION_ID &&
                        it.botProfile == OverwriteUpgradeCiSupport.DEFAULT_PROFILE
                },
            )
            assertEquals(
                expectedTargetVersionCode,
                marker.getLong(OverwriteUpgradeCiSupport.KEY_EXPECTED_TARGET_VERSION_CODE, -1L),
            )
            assertEquals(info.longVersionCode, marker.getLong(OverwriteUpgradeCiSupport.KEY_BASE_VERSION_CODE, -1L))
            assertEquals(info.firstInstallTime, marker.getLong(OverwriteUpgradeCiSupport.KEY_FIRST_INSTALL_TIME, -1L))
            assertEquals(info.lastUpdateTime, marker.getLong(OverwriteUpgradeCiSupport.KEY_LAST_UPDATE_TIME, -1L))
            assertEquals(basePid, marker.getInt(OverwriteUpgradeCiSupport.KEY_BASE_PID, -1))
            assertEquals(signerSha256, marker.getString(OverwriteUpgradeCiSupport.KEY_SIGNER_SHA256, null))
            succeeded = true
        } finally {
            if (!succeeded) {
                OverwriteUpgradeCiSupport.clearSyntheticState(context)
            }
        }
    }
}
