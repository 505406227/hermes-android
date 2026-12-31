package app.hermes.android

import android.content.Context
import app.hermes.android.DeliveryPersistenceTest.Device
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DraftReturnPersistenceTest {
    @get:Rule val files = TemporaryFolder()

    private val picture = ComposerAttachment("original", "photo.jpg", "image/jpeg", 3)
    private val request = PendingDraft("首问", "submit", slot = "submit", botProfile = "rose", native = true)
    private val sibling = request.copy(text = "另一条", createKey = "other", slot = "other", botProfile = "iris")
    private val returned = NewChatDraft(ComposerQueue(), request.text, listOf(picture))

    private fun Device.chat(name: String = "account-A") = ChatPreferences.of(getSharedPreferences(name, Context.MODE_PRIVATE))

    @Test fun failedReturnCannotBePublishedByAnIssueOrAnotherWindow() {
        for (alias in listOf(false, true)) {
            val device = Device(files.newFolder())
            val prefs = device.chat()
            val store = ComposerDraftStore(prefs)
            if (alias) assertTrue(store.assignInitialProfile("rose"))
            val slot = store.newSlot("rose")
            val pending = "pending:submit"
            val source = "mo_bubble:4:rose:$pending"
            val destination = "mo_bubble:4:rose:" + newComposerSlot("rose")
            val table = encodeDraftTable(listOf(request, sibling)).toString()
            assertTrue(
                prefs
                    .edit()
                    .putString(KEY_DRAFT, table)
                    .putString(source, "气泡")
                    .commit(),
            )
            assertTrue(store.save(slot, ComposerQueue(), "原稿"))
            assertTrue(store.save(pending, ComposerQueue(), "待建会话", listOf(picture)))

            fun restore() = store.returnToNewChat("rose", slot, "submit", returned, request, 100L).second

            device.failures = 3
            assertFalse(restore())
            device.failures = 0
            store.recordRecovery(slot, "submit", "保存失败")
            for (view in listOf(prefs, device.reboot().chat())) {
                val reopened = ComposerDraftStore(view)
                assertEquals(table, view.peekDraftRaw())
                assertEquals("原稿", reopened.read(slot))
                assertTrue(reopened.readAttachments(slot).isEmpty())
                assertEquals("待建会话", reopened.read(pending))
                assertEquals(listOf(picture), reopened.readAttachments(pending))
                assertEquals("气泡", view.getString(source, null))
                assertFalse(view.contains(destination))
            }
            assertTrue(restore())
            val stored = device.reboot().chat()
            val reopened = ComposerDraftStore(stored)
            assertEquals(listOf(sibling), readDraftTableWithout(stored, ""))
            assertEquals(request.text, reopened.read(slot))
            assertEquals(listOf(picture), reopened.readAttachments(slot))
            assertTrue(reopened.readAttachments(pending).isEmpty())
            assertFalse(stored.contains(source))
            assertEquals("气泡", stored.getString(destination, null))
        }
    }

    @Test fun failedRecoveryKeepsDamagedRowAndStagesItsBackupOnlyOnSuccess() {
        val device = Device(files.newFolder())
        val prefs = device.chat()
        val broken = JSONObject("""{"text":"我的旧稿","unknown":9,"attachments":[{"id":"blob","size":false}]}""")
        val table = encodeDraftTable(listOf(sibling))
        table.getJSONObject("slots").put("legacy", broken)
        val raw = table.toString()
        assertTrue(prefs.edit().putString(KEY_DRAFT, raw).commit())
        val store = ComposerDraftStore(prefs)
        val slot = store.newSlot("rose")
        val owner = SessionState("edit")
        val offer = requireNotNull(store.legacyOffer(owner, slot, "rose", 1L))
        val backup = draftBackupKey(broken.toString())
        device.failures = 3
        assertNull(store.recoverLegacy(offer, ComposerQueue()))
        device.failures = 0
        store.recordRecovery(slot, "legacy", "保存失败")
        val cold = device.reboot().chat()
        assertEquals(raw, cold.peekDraftRaw())
        assertFalse(cold.contains(backup))
        assertTrue(ComposerDraftStore(cold).readQueue(slot).entries.isEmpty())
        val saved = requireNotNull(store.recoverLegacy(offer, ComposerQueue()))
        assertTrue(saved.paused && saved.entries.single().draftOnly)
        val stored = device.reboot().chat()
        assertEquals(broken.toString(), stored.getString(backup, null))
        assertEquals(listOf(sibling), readDraftTableWithout(stored, ""))
        assertEquals(
            "我的旧稿",
            ComposerDraftStore(stored)
                .readQueue(slot)
                .entries
                .single()
                .text,
        )
        assertFalse(device.reboot().chat("account-B").contains(backup))
        assertNull(store.recoverLegacy(offer, ComposerQueue()))
    }

    @Test fun cancellationAndFatalCommitFailurePropagateAfterRestoringBothEditors() {
        for (problem in listOf(CancellationException("stop"), AssertionError("fatal"))) {
            for (legacy in listOf(false, true)) {
                val device = Device(files.newFolder())
                val prefs = device.chat()
                val store = ComposerDraftStore(prefs)
                val slot = store.newSlot("rose")
                val raw = if (legacy) """{"text":"旧稿"}""" else encodeDraftTable(listOf(request)).toString()
                assertTrue(prefs.edit().putString(KEY_DRAFT, raw).commit())
                device.failures = 1
                device.onFailedCommit = { throw problem }
                val thrown =
                    assertThrows(problem.javaClass) {
                        if (legacy) {
                            val offer = requireNotNull(store.legacyOffer(SessionState("legacy"), slot, "rose", 2L))
                            store.recoverLegacy(offer, ComposerQueue())
                        } else {
                            store.returnToNewChat("rose", slot, "submit", returned, request, 0L)
                        }
                    }
                assertSame(problem, thrown)
                store.recordRecovery(slot, "after", "保留")
                assertEquals(raw, device.reboot().chat().peekDraftRaw())
                assertTrue(store.read(slot).isEmpty())
                assertTrue(store.readQueue(slot).entries.isEmpty())
            }
        }
    }

    @Test fun fullRecoveryArchiveCannotDisplaceAnyOriginalOrAnotherAccount() {
        val device = Device(files.newFolder())
        val prefs = device.chat()
        val store = ComposerDraftStore(prefs)
        val slot = store.newSlot("rose")
        val damaged = """{"text":"旧稿","attachments":[{"id":"original-copy","size":"bad"}]}"""
        val edit = prefs.edit().putString(KEY_DRAFT, damaged)
        repeat(DRAFT_BACKUP_LIMIT) { index ->
            val previous = "{unreviewed-$index"
            edit.putString(draftBackupKey(previous), previous)
        }
        assertTrue(edit.commit())
        val before = prefs.all
        val offer = requireNotNull(store.legacyOffer(SessionState("test"), slot, "rose", 4L))
        assertNull(store.recoverLegacy(offer, ComposerQueue()))
        assertEquals(before, device.reboot().chat().all)
        assertTrue(
            device
                .reboot()
                .chat("account-B")
                .all
                .isEmpty(),
        )
        assertTrue(store.readQueue(slot).entries.isEmpty())
    }

    @Test fun lateReturnDoesNotRemoveTheNewOwnerOfTheSamePendingId() {
        val device = Device(files.newFolder())
        val prefs = device.chat()
        val store = ComposerDraftStore(prefs)
        val replacement = request.copy(text = "新提交", botProfile = "iris")
        val slot = store.newSlot("rose")
        val raw = encodeDraftTable(listOf(replacement)).toString()
        assertTrue(prefs.edit().putString(KEY_DRAFT, raw).commit())
        assertTrue(store.save("pending:submit", ComposerQueue(), "新稿"))
        assertTrue(store.returnToNewChat("rose", slot, "submit", returned, request, 100L).second)
        val cold = device.reboot().chat()
        assertEquals(raw, cold.peekDraftRaw())
        assertEquals("新稿", ComposerDraftStore(cold).read("pending:submit"))
        assertEquals(request.text, ComposerDraftStore(cold).read(slot))
    }

    private fun capture(slot: String) =
        PendingCameraCapture(
            requestId = "capture",
            captureUri = "content://test.composer/camera/11111111-1111-1111-1111-111111111111.jpg",
            targetSlot = slot,
            botProfile = "rose",
            sessionId = null,
            hostedRoomKey = null,
            accountKey = "account-A",
        )

    @Test fun failedCameraUpdatesNeverLoseTheOriginalOrPublishADiscardedBlob() {
        val device = Device(files.newFolder())
        val prefs = device.chat()
        val store = ComposerDraftStore(prefs)
        val camera = PendingCameraCaptureStore
        val capture = capture(store.newSlot("rose"))

        fun checkAfterWrite(expected: PendingCameraCapture?) {
            device.failures = 0
            store.recordRecovery("other", "error", "保留")
            assertEquals(listOfNotNull(expected), camera.allPending(device.reboot().chat()))
        }

        device.failures = 1
        assertFalse(camera.recordLaunch(prefs, capture))
        checkAfterWrite(null)
        assertTrue(camera.recordLaunch(prefs, capture))
        device.failures = 1
        assertNull(camera.markCaptured(prefs, capture.requestId, "account-A"))
        checkAfterWrite(capture)
        val saved = requireNotNull(camera.markCaptured(prefs, capture.requestId, "account-A"))
        device.failures = 1
        assertNull(camera.attachStagedBlob(prefs, capture.requestId, picture))
        checkAfterWrite(saved)
        val staged = requireNotNull(camera.attachStagedBlob(prefs, capture.requestId, picture))
        device.failures = 3
        val attachments = ComposerAttachmentStore(device)
        assertFalse(camera.discardByUser(prefs, capture.requestId, attachments, "account-A"))
        checkAfterWrite(staged)
        assertFalse(camera.discardByUser(prefs, capture.requestId, attachments, "account-B"))
        checkAfterWrite(staged)
        assertTrue(camera.discardByUser(prefs, capture.requestId, attachments, "account-A"))
        checkAfterWrite(null)
    }

    @Test fun anotherWriterDuringCameraFailureSeesOnlyTheConfirmedDraftAndPendingPhoto() {
        val device = Device(files.newFolder())
        val prefs = device.chat()
        val store = ComposerDraftStore(prefs)
        val slot = store.newSlot("rose")
        val retained = picture.copy(id = "prior")
        assertTrue(store.save(slot, ComposerQueue(), "之前", listOf(retained)))
        val session =
            SessionState("current").apply {
                botProfile = "rose"
                bindDraft(store, slot)
            }
        val attachments = ComposerAttachmentStore(device)
        val camera = PendingCameraCaptureStore
        val capture = capture(slot)
        assertTrue(camera.recordLaunch(prefs, capture))
        requireNotNull(camera.markCaptured(prefs, capture.requestId, "account-A"))
        requireNotNull(camera.attachStagedBlob(prefs, capture.requestId, picture))

        fun handOff(target: SessionState) =
            camera.handOffToTargetDraft(
                prefs,
                capture.requestId,
                target,
                attachments,
                expectedAccountKey = "account-A",
                expectedRequestId = capture.requestId,
            )

        device.failures = 1
        device.onFailedCommit = {
            store.recordRecovery("other", "failure", "写入问题")
            device.failures = 10
        }
        assertTrue(handOff(session) is CaptureHandoffResult.RetryableFailure)
        assertEquals(listOf(retained), session.draftAttachments)
        val cold = device.reboot().chat()
        assertEquals(picture, camera.allPending(cold).single().stagedAttachment)
        assertEquals(listOf(retained), ComposerDraftStore(cold).readAttachments(slot))
        device.failures = 0
        val foreign =
            SessionState("foreign").apply {
                botProfile = "rose"
                bindDraft(ComposerDraftStore(device.chat("account-B")), slot)
            }
        assertFalse(handOff(foreign) is CaptureHandoffResult.Succeeded)
        assertTrue(foreign.draftAttachments.isEmpty())
        assertEquals(picture, camera.allPending(device.reboot().chat()).single().stagedAttachment)
        assertTrue(handOff(session) is CaptureHandoffResult.Succeeded)
        assertTrue(camera.allPending(device.reboot().chat()).isEmpty())
        assertEquals(listOf(retained, picture), ComposerDraftStore(device.reboot().chat()).readAttachments(slot))
        assertTrue(handOff(session) is CaptureHandoffResult.NotFoundOrMismatch)
    }
}
