package app.hermes.android

import android.content.Context
import android.os.Process
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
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

@TwoPhaseOverwriteUpgradeDrill
@RunWith(AndroidJUnit4::class)
class OverwriteUpgradePhase2DeviceTest {
    @get:Rule
    val ui = createComposeRule()

    @Test
    fun overwriteUpgradePreservesInstallTimeSigningDataAcrossNewPidColdStart() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        var offlineStore: BotProfileStore? = null
        var state: ChatState? = null
        try {
            val marker = context.getSharedPreferences(OverwriteUpgradeCiSupport.MARKER_PREFS, Context.MODE_PRIVATE)
            assertTrue(
                "Overwrite upgrade marker missing; Phase 1 must run before Phase 2 without wiping app data",
                marker.contains(OverwriteUpgradeCiSupport.KEY_BASE_VERSION_CODE),
            )
            assertTrue(marker.contains(OverwriteUpgradeCiSupport.KEY_EXPECTED_TARGET_VERSION_CODE))
            assertTrue(marker.contains(OverwriteUpgradeCiSupport.KEY_FIRST_INSTALL_TIME))
            assertTrue(marker.contains(OverwriteUpgradeCiSupport.KEY_LAST_UPDATE_TIME))
            assertTrue(marker.contains(OverwriteUpgradeCiSupport.KEY_BASE_PID))
            assertTrue(marker.contains(OverwriteUpgradeCiSupport.KEY_SIGNER_SHA256))

            val expectedTargetVersionCode =
                marker.getLong(OverwriteUpgradeCiSupport.KEY_EXPECTED_TARGET_VERSION_CODE, -1L)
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
                "Expected target versionCode > 1, got $expectedTargetVersionCode",
                expectedTargetVersionCode > 1L,
            )
            assertEquals(
                "Expected Phase 1 base versionCode to equal expectedTarget - 1",
                expectedTargetVersionCode - 1L,
                baseVersionCode,
            )
            assertEquals(
                "Expected upgraded versionCode to equal expected target versionCode",
                expectedTargetVersionCode,
                newInfo.longVersionCode,
            )
            assertEquals(
                "Expected upgraded versionCode to match BuildConfig.VERSION_CODE",
                BuildConfig.VERSION_CODE.toLong(),
                newInfo.longVersionCode,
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
            val savedRow =
                savedRows.singleOrNull {
                    it.sid == OverwriteUpgradeCiSupport.SESSION_ID &&
                        it.botProfile == OverwriteUpgradeCiSupport.DEFAULT_PROFILE
                }
            assertNotNull("Expected saved session row to survive overwrite upgrade", savedRow)

            val store =
                BotProfileStore(
                    client = BotProfileClient { _, _, _ -> JSONObject() },
                    loadDirectory = { throw ApiException("offline") },
                    cache = BotProfileCache(context, storage.key),
                )
            offlineStore = store
            val chatState = ChatState(drafts).apply { logged = true }
            state = chatState
            val restoredSession =
                ui.runOnIdle {
                    val session = chatState.restoreSavedSession(checkNotNull(savedRow))
                    chatState.currentKey = session.key
                    chatState.restored = true
                    session
                }
            assertEquals(OverwriteUpgradeCiSupport.DRAFT_TEXT, restoredSession.input)
            assertEquals(OverwriteUpgradeCiSupport.DRAFT_TEXT, restoredSession.composerEditor.text.toString())
            assertNotNull(store.directory)
            assertFalse(store.directoryVerified)
            assertNotNull(store.avatarGrant(OverwriteUpgradeCiSupport.DEFAULT_PROFILE))

            val composerActions =
                ComposerQueueActions(
                    enqueue = { error("Unexpected enqueue") },
                    steerInput = { _, _ -> error("Unexpected steering") },
                    resume = { error("Unexpected resume") },
                    move = { _, _ -> },
                    edit = { _, _ -> },
                    remove = {},
                    toComposer = {},
                    steerCard = { _, _ -> error("Unexpected steering") },
                    dragging = {},
                )

            ui.setContent {
                key(restoredSession.key) {
                    HermesTheme {
                        val showSessionHistory =
                            canDisplayBotProfile(
                                restoredSession.botProfile,
                                store.directory,
                                store.directoryVerified,
                                store.directoryDenied,
                            )
                        Column {
                            CachedSessionPreviewEffect(
                                session = restoredSession,
                                profiles = store,
                                searchKey = restoredSession.key,
                                showSessionHistory = showSessionHistory,
                                mixedForkHistory = false,
                                isLogged = { chatState.logged },
                                authGeneration = { chatState.authGeneration },
                                isSessionActive = { chatState.sessions[restoredSession.key] === restoredSession },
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
                            ChatComposer(
                                p = LocalPalette.current,
                                session = restoredSession,
                                queue = restoredSession.queue,
                                actions = composerActions,
                                runningInput = RunningInput.Queue,
                                onSend = { error("Unsent draft submitted") },
                                onStop = { error("Unexpected active turn") },
                            )
                        }
                    }
                }
            }
            ui.waitUntil(5_000L) {
                restoredSession.cachedPreview.any { msg ->
                    msg.parts.any { it is Part.Text && it.text == OverwriteUpgradeCiSupport.HISTORY_TEXT }
                }
            }
            val composerText =
                ui
                    .onNodeWithTag("composer-text")
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.EditableText]
                    .text
            assertEquals(OverwriteUpgradeCiSupport.DRAFT_TEXT, composerText)
            assertEquals(OverwriteUpgradeCiSupport.DRAFT_TEXT, restoredSession.input)
            assertEquals(OverwriteUpgradeCiSupport.DRAFT_TEXT, restoredSession.composerEditor.text.toString())
            assertEquals(OverwriteUpgradeCiSupport.DRAFT_TEXT, drafts.read(markerDraftSlot))
        } finally {
            state?.let { chatState ->
                runCatching {
                    instrumentation.runOnMainSync {
                        chatState.sessions.values.forEach { it.detachDraft() }
                        chatState.composer.detachDraft()
                    }
                }
                chatState.appScope.cancel()
            }
            offlineStore?.close()
            OverwriteUpgradeCiSupport.clearSyntheticState(context)
        }
    }
}
