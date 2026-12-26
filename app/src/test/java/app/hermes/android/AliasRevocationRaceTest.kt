package app.hermes.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class AliasRevocationRaceTest {
    @get:Rule val files = TemporaryFolder()

    private val storage = AccountStorageScope.registered("account-" + "r".repeat(43))
    private val source = localSessionSlot("alpha", "before", false)
    private val target = localSessionSlot("alpha", "after", false)
    private val queue = ComposerQueue(listOf(QueuedPrompt("op", "follow up")))
    private val image = ComposerAttachment("img", "photo.png", "image/png", 12)

    private fun stagedOwner(
        slot: String,
        stage: SharedPreferences.Editor.() -> Unit,
    ) {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        val prefs = storage.chatPreferences(device)
        val allowed = localSessionSlot("beta", "allowed", false)
        val other = ComposerQueue(listOf(QueuedPrompt("allowed-op", "keep waiting")))
        assertTrue(store.save(allowed, other, "independent"))
        assertTrue(store.dispatchPermitted(allowed, other))
        val editor = prefs.edit()
        editor.stage()
        store.writeTo(editor, slot, queue, "retain", listOf(image))
        assertFalse(store.dispatchPermitted(slot, queue))
        assertTrue(store.pauseUnauthorizedQueues(setOf("beta")))
        assertTrue(editor.commit())

        for (view in listOf(store, ComposerDraftStore(device.reboot(), storage))) {
            assertEquals("retain", view.read(slot))
            assertEquals(listOf(image), view.readAttachments(slot))
            assertFalse(view.dispatchPermitted(slot, queue))
            assertEquals(queue.pauseWaiting(), view.readQueue(slot))
            assertEquals("independent", view.read(allowed))
            assertEquals(other, view.readQueue(allowed))
            assertTrue(view.dispatchPermitted(allowed, other))
        }
    }

    @Test fun uncommittedPendingTableCannotHideTheOwnerFromRevocation() {
        val draft = PendingDraft("opening", createKey = "submission", updatedAt = 1L, slot = "new", botProfile = "alpha")
        stagedOwner("pending:submission") {
            putString(KEY_DRAFT, encodeDraftTable(listOf(draft)).toString())
        }
    }

    @Test fun uncommittedInitialProfileCannotHideTheOwnerFromRevocation() {
        stagedOwner("new") { putString("mo_composer_initial_bot", "alpha") }
    }

    // Restore the exact bytes after invalidation. A final string comparison alone cannot
    // distinguish a live dispatch request from an unrelated rewrite of the same checkpoint.
    private fun supersede(edit: (ComposerDraftStore, SharedPreferences.Editor, String) -> Unit) {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        val prefs = storage.chatPreferences(device)
        val key = "mo_composer_queue:$source"
        val editor = prefs.edit()
        store.writeTo(editor, source, queue, "draft")
        edit(store, editor, key)
        editor.putString(key, queue.encode())
        assertTrue(editor.commit())
        for (view in listOf(store, ComposerDraftStore(device.reboot(), storage))) {
            assertFalse(view.dispatchPermitted(source, queue))
            assertEquals(queue.pauseWaiting(), view.readQueue(source))
        }

        // A new explicit save must still be able to authorize this exact queue.
        assertTrue(store.save(source, queue, "later"))
        assertEquals(queue, ComposerDraftStore(device.reboot(), storage).readQueue(source))
    }

    @Test fun sameEditorOverwritesTheQueueThenRestoresItsBytes() {
        supersede { _, editor, key -> editor.putString(key, queue.pauseWaiting().encode()) }
    }

    @Test fun sameEditorRemovesTheQueueThenRestoresItsBytes() {
        supersede { _, editor, key -> editor.remove(key) }
    }

    @Test fun sameEditorClearsTheFileThenRestoresQueueBytes() {
        supersede { _, editor, _ -> editor.clear() }
    }

    @Test fun sameEditorPausesTheQueueThenRestoresItsBytesWithoutANewGrant() {
        supersede { store, editor, _ -> store.writeTo(editor, source, queue.pauseWaiting(), "paused") }
    }

    @Test fun unrelatedEditDoesNotCancelAnExplicitlyStagedGrant() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        val editor = storage.chatPreferences(device).edit()
        store.writeTo(editor, source, queue, "draft")
        assertTrue(editor.putString("unrelated", "value").commit())
        assertEquals(queue, ComposerDraftStore(device.reboot(), storage).readQueue(source))
    }

    @Test fun defaultMoveWithLostAcknowledgmentCannotLeakIntoALaterCommit() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        assertTrue(store.save(source, queue.pauseWaiting(), "keep", listOf(image)))
        assertTrue(store.save(target, ComposerQueue(), "target"))
        device.failures = 1
        assertFalse(store.move(source, target, "alpha"))
        val liveSource = store.read(source)
        val liveTarget = store.readQueue(target)
        assertTrue(
            storage
                .chatPreferences(device)
                .edit()
                .putBoolean("unrelated", true)
                .commit(),
        )
        val reopened = ComposerDraftStore(device.reboot(), storage)
        assertEquals("keep", liveSource)
        assertEquals(ComposerQueue(), liveTarget)
        for (view in listOf(store, reopened)) {
            assertEquals("keep", view.read(source))
            assertEquals(listOf(image), view.readAttachments(source))
            assertEquals(queue.pauseWaiting(), view.readQueue(source))
            assertEquals("target", view.read(target))
            assertEquals(ComposerQueue(), view.readQueue(target))
            assertTrue(view.readAttachments(target).isEmpty())
        }
    }

    // Model a platform listener firing synchronously after RAM changes. Rollback may
    // also fail before touching RAM, unlike Device.failures which fires after mutation.
    private class ObservableFile(
        private val raw: SharedPreferences = ChatReadingPositionStoreTest.InMemoryReadingPrefs(),
    ) : SharedPreferences by raw {
        private val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()
        var beforeCommit: (() -> Unit)? = null
        var afterCommit: (() -> Unit)? = null

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            listener?.let(listeners::add)
        }

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            listener?.let(listeners::remove)
        }

        override fun edit(): SharedPreferences.Editor {
            val delegate = raw.edit()
            return object : SharedPreferences.Editor by delegate {
                override fun putString(
                    key: String?,
                    value: String?,
                ): SharedPreferences.Editor = apply { delegate.putString(key, value) }

                override fun remove(key: String?): SharedPreferences.Editor = apply { delegate.remove(key) }

                override fun commit(): Boolean {
                    beforeCommit?.invoke()
                    val prior = raw.all
                    val result = delegate.commit()
                    val next = raw.all
                    for (key in prior.keys + next.keys) {
                        if (prior[key] == next[key]) continue
                        listeners.toList().forEach { it.onSharedPreferenceChanged(this@ObservableFile, key) }
                    }
                    afterCommit?.invoke()
                    return result
                }
            }
        }
    }

    @Test fun throwingRollbackDoesNotReplaceThePrimaryFailureOrPublishTheTentativeMove() {
        val file = ObservableFile()
        val prefs = ChatPreferences.of(file)
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val store = ComposerDraftStore(prefs, DeliveryEvidence(device, storage.key, "waiting"))
        assertTrue(store.save(source, queue, "original", listOf(image)))
        val primary = IllegalStateException("first commit lost acknowledgment")
        val rollback = IllegalStateException("first compensation could not start")
        file.afterCommit = {
            file.afterCommit = null
            file.beforeCommit = {
                file.beforeCommit = null
                throw rollback
            }
            throw primary
        }
        val observed = mutableListOf<Pair<String, String>>()
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
                observed.add(store.read(source) to store.read(target))
            }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        try {
            val failure = runCatching { store.move(source, target, "alpha") }.exceptionOrNull()
            assertSame(primary, failure)
            assertTrue(observed.isNotEmpty())
            assertTrue(observed.all { it == ("original" to "") })
            assertEquals("original", store.read(source))
            assertEquals(listOf(image), store.readAttachments(source))
            assertEquals("", store.read(target))
            assertFalse(store.dispatchPermitted(target, queue))
            assertTrue(prefs.edit().putString("other", "ok").commit())
            assertEquals("original", store.read(source))
            assertEquals("", store.read(target))
        } finally {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    @Test fun confirmedListenerCanWaitForAWriterOnAnotherThread() {
        val file = ObservableFile()
        val prefs = ChatPreferences.of(file)
        val store = ComposerDraftStore(prefs)
        assertTrue(store.save(source, ComposerQueue(), "original"))
        val worker = Executors.newSingleThreadExecutor()
        val entered = AtomicBoolean()
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == "mo_composer_draft:$source" && entered.compareAndSet(false, true)) {
                    assertEquals("original", store.read(target))
                    val written = worker.submit<Boolean> { prefs.edit().putString("other", "done").commit() }
                    assertTrue(written.get(10, TimeUnit.SECONDS))
                }
            }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        try {
            assertTrue(store.move(source, target, "alpha"))
            assertTrue(entered.get())
            assertEquals("done", prefs.getString("other", null))
        } finally {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
            worker.shutdownNow()
            assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS))
        }
    }

    @Test fun pendingOwnerCanBeReadFromTheSameEditorAndKeptIfStillAllowed() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        val prefs = storage.chatPreferences(device)
        val draft = PendingDraft("starting", createKey = "fresh", updatedAt = 1L, slot = "new", botProfile = "beta")
        val editor = prefs.edit().putString(KEY_DRAFT, encodeDraftTable(listOf(draft)).toString())
        store.writeTo(editor, "pending:fresh", queue, "follow up")
        assertTrue(store.pauseUnauthorizedQueues(setOf("beta")))
        assertTrue(editor.commit())
        assertEquals(queue, ComposerDraftStore(device.reboot(), storage).readQueue("pending:fresh"))
    }

    @Test fun changingOwnerAfterStagingACheckpointNeverGrantsTheReplacementBot() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        val prefs = storage.chatPreferences(device)
        val editor = prefs.edit().putString("mo_composer_initial_bot", "beta")
        store.writeTo(editor, "new", queue, "follow up")
        assertTrue(store.pauseUnauthorizedQueues(setOf("beta")))
        assertTrue(editor.putString("mo_composer_initial_bot", "alpha").commit())
        assertEquals(queue.pauseWaiting(), ComposerDraftStore(device.reboot(), storage).readQueue("new"))
    }

    @Test fun equalButDistinctStorageObjectsMustNotShareAnAccountGate() {
        class EqualStorage : SharedPreferences by ChatReadingPositionStoreTest.InMemoryReadingPrefs() {
            override fun hashCode() = 0

            override fun equals(other: Any?): Boolean = other is EqualStorage
        }

        val left = EqualStorage()
        val right = EqualStorage()
        val first = ChatPreferences.of(left)
        val second = ChatPreferences.of(right)
        assertTrue(first !== second)
        assertSame(first, ChatPreferences.of(left))
        assertTrue(first.edit().putString("private", "left").commit())
        assertFalse(second.contains("private"))
    }

    @Test fun twoThrowingCompensationsKeepAStableViewAndRepairOnNextUnrelatedWrite() {
        val file = ObservableFile()
        val prefs = ChatPreferences.of(file)
        val store = ComposerDraftStore(prefs)
        assertTrue(store.save(source, ComposerQueue(), "source"))
        val primary = IllegalStateException("ack lost")
        var remaining = 2
        file.afterCommit = {
            file.afterCommit = null
            file.beforeCommit = {
                if (remaining-- > 0) error("repair unavailable")
            }
            throw primary
        }
        val seen = mutableListOf<Pair<String, String>>()
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
                seen.add(store.read(source) to store.read(target))
            }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        try {
            assertSame(primary, runCatching { store.move(source, target, "alpha") }.exceptionOrNull())
            assertEquals(2, primary.suppressed.size)
            assertTrue(seen.isNotEmpty())
            assertTrue(seen.all { it == ("source" to "") })
            assertEquals("source", store.read(source))
            assertEquals("", store.read(target))
            assertTrue(prefs.edit().putString("elsewhere", "ok").commit())
            assertEquals("source", file.getString("mo_composer_draft:$source", null))
            assertFalse(file.contains("mo_composer_draft:$target"))
            assertEquals("ok", file.getString("elsewhere", null))
        } finally {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    @Test fun revokedOwnerCannotInheritAnEarlierGrantForIdenticalQueueIds() {
        for (slot in listOf("new", "pending:submission")) {
            val device = DeliveryPersistenceTest.Device(files.newFolder())
            val store = ComposerDraftStore(device, storage)
            val prefs = storage.chatPreferences(device)

            fun stage(profile: String): SharedPreferences.Editor {
                val editor = prefs.edit()
                if (slot == "new") {
                    editor.putString("mo_composer_initial_bot", profile)
                } else {
                    val draft = PendingDraft("opening", createKey = "submission", updatedAt = 1L, slot = "new", botProfile = profile)
                    editor.putString(KEY_DRAFT, encodeDraftTable(listOf(draft)).toString())
                }
                store.writeTo(editor, slot, queue, "draft-$profile")
                return editor
            }

            assertTrue(stage("beta").commit())
            assertTrue(store.dispatchPermitted(slot, queue))
            val incoming = stage("alpha")
            assertTrue(store.pauseUnauthorizedQueues(setOf("beta")))
            assertTrue(incoming.commit())
            for (view in listOf(store, ComposerDraftStore(device.reboot(), storage))) {
                assertEquals(slot, "draft-alpha", view.read(slot))
                assertFalse(slot, view.dispatchPermitted(slot, queue))
                assertEquals(slot, queue.pauseWaiting(), view.readQueue(slot))
            }
        }
    }

    @Test fun rebindingANonemptyInitialSlotCannotTransferDraftOrResurrectAPreviousGrant() {
        for (staged in listOf(false, true)) {
            val device = DeliveryPersistenceTest.Device(files.newFolder())
            val prefs = storage.chatPreferences(device)
            val store = ComposerDraftStore(device, storage)
            assertTrue(store.assignInitialProfile("alpha"))
            assertTrue(store.save("new", queue, "private draft", listOf(image)))
            assertTrue(store.assignInitialProfile("alpha"))
            assertTrue(store.dispatchPermitted("new", queue))
            val delayed = prefs.edit()
            if (staged) store.writeTo(delayed, "new", queue, "newer draft", listOf(image))
            assertFalse(store.assignInitialProfile("beta"))
            assertEquals("alpha", store.initialProfile)
            assertTrue(store.assignInitialProfile("alpha"))
            if (staged) assertTrue(delayed.commit())
            for (view in listOf(store, ComposerDraftStore(device.reboot(), storage))) {
                assertEquals("alpha", view.initialProfile)
                assertEquals(if (staged) "newer draft" else "private draft", view.read("new"))
                assertEquals(listOf(image), view.readAttachments("new"))
                assertFalse(view.dispatchPermitted("new", queue))
                assertEquals(queue.pauseWaiting(), view.readQueue("new"))
            }
        }
    }

    @Test fun anEmptyInitialSlotIsReusableWithoutAuthorizingAnEarlierCheckpoint() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        assertTrue(store.assignInitialProfile("alpha"))
        val editor = storage.chatPreferences(device).edit()
        store.writeTo(editor, "new", queue, "earlier checkpoint")
        assertTrue(store.assignInitialProfile("beta"))
        assertTrue(store.assignInitialProfile("alpha"))
        assertTrue(editor.commit())
        assertEquals("earlier checkpoint", store.read("new"))
        assertFalse(store.dispatchPermitted("new", queue))
        assertEquals(queue.pauseWaiting(), ComposerDraftStore(device.reboot(), storage).readQueue("new"))
    }

    @Test fun failedEvidenceRemovalReportsFailureAndStillPausesEveryDeniedQueue() {
        val root = files.newFolder()
        val device = DeliveryPersistenceTest.Device(root)
        val store = ComposerDraftStore(device, storage)
        val allowed = localSessionSlot("beta", "untouched", false)
        for (slot in listOf(source, target, allowed)) assertTrue(store.save(slot, queue, slot))
        // A nonempty directory cannot be unlinked as a file or truncated. Only touch
        // the synthetic evidence under this test's TemporaryFolder.
        val evidence = java.io.File(root, "delivery-evidence/" + phoneTextDigest(storage.key) + "/waiting/" + phoneTextDigest(source))
        assertTrue(evidence.isFile && evidence.delete() && evidence.mkdir())
        assertTrue(java.io.File(evidence, "keep").createNewFile())
        repeat(2) {
            assertFalse(store.pauseUnauthorizedQueues(setOf("beta")))
            for (view in listOf(store, ComposerDraftStore(device.reboot(), storage))) {
                for (slot in listOf(source, target)) {
                    assertEquals(slot, view.read(slot))
                    assertFalse(view.dispatchPermitted(slot, queue))
                    assertEquals(queue.pauseWaiting(), view.readQueue(slot))
                }
                assertEquals(queue, view.readQueue(allowed))
                assertTrue(view.dispatchPermitted(allowed, queue))
            }
            val xml = ComposerDraftStore(storage.chatPreferences(device.reboot()))
            assertEquals(queue.pauseWaiting(), xml.readQueue(source))
            assertEquals(queue.pauseWaiting(), xml.readQueue(target))
        }
    }

    @Test fun missingOwnerCannotRestageAnAutomaticQueue() {
        for (slot in listOf("new", "pending:missing")) {
            val device = DeliveryPersistenceTest.Device(files.newFolder())
            val store = ComposerDraftStore(device, storage)
            assertTrue(store.save(slot, queue, "safe"))
            assertFalse(slot, store.dispatchPermitted(slot, queue))
            assertEquals(queue.pauseWaiting(), ComposerDraftStore(device.reboot(), storage).readQueue(slot))
        }
    }

    @Test fun nestedWriteThrowingBeforeItChangesRamDoesNotExposeTentativeMove() {
        for (key in listOf("unrelated", "mo_composer_draft:$target")) {
            val file = ObservableFile()
            val prefs = ChatPreferences.of(file)
            val store = ComposerDraftStore(prefs)
            assertTrue(store.save(source, ComposerQueue(), "source", listOf(image)))
            val primary = IllegalStateException("nested write refused")
            file.afterCommit = {
                file.afterCommit = null
                file.beforeCommit = {
                    file.beforeCommit = null
                    throw primary
                }
                prefs.edit().putString(key, "not stored").commit()
            }
            assertSame(primary, runCatching { store.move(source, target, "alpha") }.exceptionOrNull())
            assertEquals(key, "source", store.read(source))
            assertEquals(listOf(image), store.readAttachments(source))
            assertEquals(key, "", store.read(target))
            assertTrue(prefs.edit().putLong("sync", 1L).commit())
            assertEquals("source", file.getString("mo_composer_draft:$source", null))
            assertFalse(file.contains("mo_composer_draft:$target"))
        }
    }
}
