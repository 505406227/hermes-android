package app.hermes.android

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ImageAttachDropPhase2DeviceTest {
    @Test
    fun phase2_afterRealProcessDeathNewPidRestoresDraftWithZeroExtraUploadsOrSubmits() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
            val stateFile = CrossPidImageDropSupport.stateFile(context)
            val serverFile = CrossPidImageDropSupport.serverFile(context)
            var chatFileToDelete: String? = null
            var imageIdToDelete: String? = null
            try {
                assertTrue("Phase 1 state file missing", stateFile.isFile)
                assertTrue("Phase 1 server receipt file missing", serverFile.isFile)
                val meta = JSONObject(stateFile.readText())
                val serverReceipt = JSONObject(serverFile.readText())
                val pid1 = meta.getInt("pid1")
                val pid2 = Process.myPid()
                assertNotEquals("Expected real OS process death (new PID)", pid1, pid2)

                val origin = meta.getString("origin").toHttpUrl()
                val identity = NativeAccountIdentity(meta.getString("userId"), meta.getString("provider"))
                val storage = AccountStorageScope.forAccount(origin, identity)
                chatFileToDelete = storage.chatFile
                assertEquals(meta.getString("storageKey"), storage.key)
                val prefs = storage.chatPreferences(context)
                val attachmentStore = ComposerAttachmentStore(context)
                val draftStore = ComposerDraftStore(prefs)
                val expectedImageId = meta.getString("imageId")
                imageIdToDelete = expectedImageId
                val expectedSha = meta.getString("expectedPngSha256")
                val expectedText = meta.getString("pendingText")
                val expectedSessionId = meta.getString("sessionId")
                val pid1Uploads = serverReceipt.getInt("uploadCount")
                val pid1Submits = serverReceipt.getInt("submitCount")
                assertEquals(1, pid1Uploads)
                assertEquals(0, pid1Submits)
                assertEquals(expectedSha, serverReceipt.getString("persistedSha256"))

                val snapshot = readSavedSessionIndex(prefs)
                val row = snapshot.entries.single { it.sid == expectedSessionId }
                val checkpoint = requireNotNull(row.nativePending)
                assertEquals(expectedImageId, checkpoint.uploads.inFlight)
                assertTrue(checkpoint.uploads.receipts.isEmpty())
                assertFalse(checkpoint.maybeAccepted)
                assertEquals(expectedText, row.pendingText)
                assertEquals(expectedImageId, checkpoint.attachments.single().id)

                // Revoked cold start keeps draft withheld and blocks re-upload with 403 and 0 RPCs.
                val deniedErr =
                    runCatching {
                        checkpoint.stageAttachments(
                            sessionId = expectedSessionId,
                            rpc = { _, _ -> error("revoked session must not re-upload after PID restart") },
                            read = attachmentStore::read,
                            retry = NativeSubmissionRetry(),
                            save = { true },
                            allowUpload = { false },
                        )
                    }.exceptionOrNull()
                assertTrue(deniedErr is ApiException && deniedErr.httpCode == 403)

                withContext(Dispatchers.Main) {
                    val freshState = ChatState(draftStore).apply { logged = true }
                    val deniedSession =
                        SessionState("crosspid-denied").apply {
                            botProfile = CrossPidImageDropSupport.PROFILE
                            sessionId = expectedSessionId
                            pendingText = row.pendingText.orEmpty()
                            lastCreateKey = row.createKey.orEmpty()
                            nativePending = checkpoint
                        }
                    freshState.sessions[deniedSession.key] = deniedSession
                    assertTrue(deniedSession.holdPendingIfDenied(denied = true))
                    assertTrue(deniedSession.previewUnavailable)
                    assertEquals("", deniedSession.input)
                    assertTrue(deniedSession.draftAttachments.isEmpty())
                    assertEquals(checkpoint, deniedSession.nativePending)

                    // Restored access returns original text + image bytes into original session without sending.
                    val restoredSession =
                        SessionState("crosspid-restored").apply {
                            botProfile = CrossPidImageDropSupport.PROFILE
                            sessionId = expectedSessionId
                            pendingText = row.pendingText.orEmpty()
                            lastCreateKey = row.createKey.orEmpty()
                            nativePending = checkpoint
                        }
                    freshState.sessions[restoredSession.key] = restoredSession
                    freshState.useSessionDraft(restoredSession)
                    assertFalse(restoredSession.holdPendingIfDenied(denied = false))
                    assertTrue(freshState.returnUnsubmittedExisting(restoredSession) { false })
                    assertNull(restoredSession.nativePending)
                    assertEquals(expectedText, restoredSession.input)
                    assertEquals(listOf(expectedImageId), restoredSession.draftAttachments.map { it.id })
                    assertEquals(ComposerQueue(), restoredSession.queue)
                    assertTrue(freshState.returnedDrafts.waiting)
                    assertTrue(
                        freshState.returnedDrafts.commit(prefs, draftStore) { editor ->
                            writeSavedSessionIndex(
                                editor,
                                emptyList(),
                                CrossPidImageDropSupport.emptyIndexSnapshot(),
                                draftStorage = ChatPreferences.of(prefs),
                            )
                        },
                    )
                    val diskBytes = attachmentStore.read(restoredSession.draftAttachments.single())
                    assertEquals(expectedSha, CrossPidImageDropSupport.sha256Hex(diskBytes))
                    val restoredSlot = localSessionSlot(CrossPidImageDropSupport.PROFILE, expectedSessionId, false)
                    assertEquals(expectedText, draftStore.read(restoredSlot))
                    assertFalse(freshState.returnedDrafts.waiting)
                    freshState.lockAccount()
                    assertFalse(freshState.returnedDrafts.waiting)
                }
            } finally {
                chatFileToDelete?.let { context.deleteSharedPreferences(it) }
                imageIdToDelete?.let { File(context.filesDir, "composer-attachments/blobs/$it").delete() }
                stateFile.delete()
                serverFile.delete()
            }
        }
}
