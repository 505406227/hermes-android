package app.hermes.android

import android.content.Context
import android.os.Process
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OverwriteUpgradePhase2DeviceTest {
    @get:Rule
    val ui = createComposeRule()

    @Test
    fun overwriteUpgradePreservesInstallTimeSigningDataAcrossNewPidColdStart() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var offlineStore: BotProfileStore? = null
        var state: ChatState? = null
        try {
            val marker = context.getSharedPreferences(OverwriteUpgradeCiSupport.MARKER_PREFS, Context.MODE_PRIVATE)
            assertTrue(
                "Overwrite upgrade marker missing; Phase 1 must run before Phase 2 without wiping app data",
                marker.contains(OverwriteUpgradeCiSupport.KEY_BASE_VERSION_CODE),
            )
            assertTrue(marker.contains(OverwriteUpgradeCiSupport.KEY_FIRST_INSTALL_TIME))
            assertTrue(marker.contains(OverwriteUpgradeCiSupport.KEY_LAST_UPDATE_TIME))
            assertTrue(marker.contains(OverwriteUpgradeCiSupport.KEY_BASE_PID))
            assertTrue(marker.contains(OverwriteUpgradeCiSupport.KEY_SIGNER_SHA256))

            val baseVersionCode = marker.getLong(OverwriteUpgradeCiSupport.KEY_BASE_VERSION_CODE, -1L)
            val baseFirstInstallTime = marker.getLong(OverwriteUpgradeCiSupport.KEY_FIRST_INSTALL_TIME, -1L)
            val baseLastUpdateTime = marker.getLong(OverwriteUpgradeCiSupport.KEY_LAST_UPDATE_TIME, -1L)
            val basePid = marker.getInt(OverwriteUpgradeCiSupport.KEY_BASE_PID, -1)
            val baseSignerSha256 = checkNotNull(marker.getString(OverwriteUpgradeCiSupport.KEY_SIGNER_SHA256, null))
            val markerOrigin = checkNotNull(marker.getString(OverwriteUpgradeCiSupport.KEY_ORIGIN, null))
            val markerDraftSlot = checkNotNull(marker.getString(OverwriteUpgradeCiSupport.KEY_DRAFT_SLOT, null))
            val markerPreviewKey = checkNotNull(marker.getString(OverwriteUpgradeCiSupport.KEY_PREVIEW_KEY, null))
            val markerDbName = checkNotNull(marker.getString(OverwriteUpgradeCiSupport.KEY_DB_NAME, null))

            val newInfo = OverwriteUpgradeCiSupport.packageInfo(context)
            val currentSignerSha256 = OverwriteUpgradeCiSupport.signerSha256(newInfo)
            val currentPid = Process.myPid()

            assertTrue(
                "Expected upgraded versionCode > $baseVersionCode and >= " +
                    "${OverwriteUpgradeCiSupport.TARGET_VERSION_CODE}, got ${newInfo.longVersionCode}",
                newInfo.longVersionCode > baseVersionCode &&
                    newInfo.longVersionCode >= OverwriteUpgradeCiSupport.TARGET_VERSION_CODE,
            )
            assertEquals(
                "Overwrite upgrade must preserve firstInstallTime",
                baseFirstInstallTime,
                newInfo.firstInstallTime,
            )
            assertTrue(
                "Expected lastUpdateTime >= $baseLastUpdateTime, got ${newInfo.lastUpdateTime}",
                newInfo.lastUpdateTime >= baseLastUpdateTime,
            )
            assertEquals(
                "Overwrite upgrade must keep identical signing certificate",
                baseSignerSha256,
                currentSignerSha256,
            )
            assertNotEquals("Expected new OS process PID after overwrite upgrade", basePid, currentPid)

            val origin = markerOrigin.toHttpUrl()
            val storage = OverwriteUpgradeCiSupport.storageScope()
            assertEquals(OverwriteUpgradeCiSupport.ORIGIN, origin.toString())
            assertEquals(storage.searchDatabaseName, markerDbName)
            assertEquals(
                localSessionSlot(
                    OverwriteUpgradeCiSupport.DEFAULT_PROFILE,
                    OverwriteUpgradeCiSupport.SESSION_ID,
                    false,
                ),
                markerDraftSlot,
            )
            assertEquals(
                profileSessionKey(OverwriteUpgradeCiSupport.DEFAULT_PROFILE, OverwriteUpgradeCiSupport.SESSION_ID),
                markerPreviewKey,
            )

            val credentials = KeystoreNativeCredentialStore(context, origin.toString()).read()
            assertNotNull("Expected Keystore credentials to survive overwrite upgrade", credentials)
            assertEquals(OverwriteUpgradeCiSupport.USER_ID, credentials!!.userId)
            assertEquals(OverwriteUpgradeCiSupport.PROVIDER, credentials.provider)
            assertEquals(OverwriteUpgradeCiSupport.ACCESS_TOKEN, credentials.accessToken)
            assertEquals(OverwriteUpgradeCiSupport.REFRESH_TOKEN, credentials.refreshToken)
            assertEquals(OverwriteUpgradeCiSupport.LOGIN_ID, credentials.loginId)

            val profileCache = BotProfileCache(context, storage.key)
            val cachedDirectory = profileCache.directory()
            assertNotNull("Expected cached Bot profile directory to survive overwrite upgrade", cachedDirectory)
            assertEquals(OverwriteUpgradeCiSupport.DEFAULT_PROFILE, cachedDirectory!!.defaultProfile)
            assertEquals(
                listOf(OverwriteUpgradeCiSupport.DEFAULT_PROFILE, OverwriteUpgradeCiSupport.SECOND_PROFILE),
                cachedDirectory.profiles,
            )

            val search = LocalSessionSearch(context, markerDbName)
            runBlocking {
                val directoryPreview = search.directoryPreview()
                assertTrue(directoryPreview.any { it.sessionId == OverwriteUpgradeCiSupport.SESSION_ID })
                val preview = search.historyPreview(markerPreviewKey)
                assertNotNull("Expected cached session history preview to survive overwrite upgrade", preview)
                assertTrue(preview!!.messages.any { it.content == OverwriteUpgradeCiSupport.HISTORY_TEXT })
            }

            val prefs = storage.chatPreferences(context)
            val drafts = ComposerDraftStore(prefs)
            assertEquals(OverwriteUpgradeCiSupport.DRAFT_TEXT, drafts.read(markerDraftSlot))
            val savedRows = readSavedSessionIndex(prefs).entries
            assertTrue(
                savedRows.any {
                    it.sid == OverwriteUpgradeCiSupport.SESSION_ID &&
                        it.botProfile == OverwriteUpgradeCiSupport.DEFAULT_PROFILE
                },
            )

            val store =
                BotProfileStore(
                    client = BotProfileClient { _, _, _ -> JSONObject() },
                    loadDirectory = { throw ApiException("offline") },
                    cache = BotProfileCache(context, storage.key),
                )
            offlineStore = store
            val chatState = ChatState(drafts).apply { logged = true }
            state = chatState
            val session =
                chatState.trackSession(
                    OverwriteUpgradeCiSupport.SESSION_ID,
                    OverwriteUpgradeCiSupport.DEFAULT_PROFILE,
                )
            session.composerEditor.edit { replace(0, length, drafts.read(markerDraftSlot)) }
            assertNotNull(store.directory)
            assertFalse(store.directoryVerified)
            assertNotNull(store.avatarGrant(OverwriteUpgradeCiSupport.DEFAULT_PROFILE))

            ui.setContent {
                HermesTheme {
                    val showSessionHistory =
                        canDisplayBotProfile(
                            session.botProfile,
                            store.directory,
                            store.directoryVerified,
                            store.directoryDenied,
                        )
                    CachedSessionPreviewEffect(
                        session = session,
                        profiles = store,
                        searchKey = session.key,
                        showSessionHistory = showSessionHistory,
                        mixedForkHistory = false,
                        isLogged = { chatState.logged },
                        authGeneration = { chatState.authGeneration },
                        isSessionActive = { chatState.sessions[session.key] === session },
                        canDisplayProfile = { name ->
                            canDisplayBotProfile(
                                name,
                                store.directory,
                                store.directoryVerified,
                                store.directoryDenied,
                            )
                        },
                        isSessionDenied = { false },
                        crossesForkBoundary = { false },
                        sourceOwner = { null },
                        sessionInvalidationEpoch = search::sessionInvalidationEpoch,
                        loadPreview = search::historyPreview,
                        matchesCurrentOwner = { _, _, _ -> true },
                    )
                }
            }
            ui.waitUntil(5_000L) {
                session.cachedPreview.any { msg ->
                    msg.parts.any { it is Part.Text && it.text == OverwriteUpgradeCiSupport.HISTORY_TEXT }
                }
            }
            assertEquals(OverwriteUpgradeCiSupport.DRAFT_TEXT, session.composerEditor.text.toString())
            assertEquals(OverwriteUpgradeCiSupport.DRAFT_TEXT, drafts.read(markerDraftSlot))
        } finally {
            offlineStore?.close()
            state?.appScope?.cancel()
            OverwriteUpgradeCiSupport.clearSyntheticState(context)
        }
    }
}
