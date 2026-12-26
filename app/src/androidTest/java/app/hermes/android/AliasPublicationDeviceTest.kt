package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Only UUID-scoped synthetic preferences and evidence. No live account or service. */
class AliasPublicationDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val file = "test-alias-publication-" + UUID.randomUUID()
    private val disk = context.createDeviceProtectedStorageContext()
    private val raw = context.getSharedPreferences(file, Context.MODE_PRIVATE)
    private val storage = ControlledPreferences(raw)
    private val prefs = ChatPreferences.of(storage)
    private val evidenceRoot = File(context.cacheDir, file)
    private val evidenceContext =
        object : ContextWrapper(context) {
            override fun getFilesDir(): File = evidenceRoot
        }

    private fun evidence() = DeliveryEvidence(evidenceContext, file, "waiting")

    private val store = ComposerDraftStore(prefs, evidence())
    private val first = localSessionSlot("one", "old", false)
    private val second = localSessionSlot("one", "new", false)
    private val other = localSessionSlot("two", "next", false)
    private val listenerSlot = localSessionSlot("two", "listener", false)
    private val firstKey = "mo_composer_draft:$first"
    private val secondKey = "mo_composer_draft:$second"
    private val queue = ComposerQueue(listOf(QueuedPrompt("first", "waiting")))
    private val outside = ComposerQueue(listOf(QueuedPrompt("outside", "unrelated")))
    private val attachment = ComposerAttachment("new-file", "local.jpg", "image/jpeg", 1)

    /** All handles, including those used by the other thread, must share the same publication gate. */
    private class ControlledPreferences(
        private val raw: SharedPreferences,
    ) : SharedPreferences by raw {
        @Volatile
        var intercept: ((SharedPreferences.Editor) -> Boolean)? = null

        override fun edit(): SharedPreferences.Editor {
            val delegate = raw.edit()
            return object : SharedPreferences.Editor by delegate {
                override fun putString(
                    key: String?,
                    value: String?,
                ): SharedPreferences.Editor = apply { delegate.putString(key, value) }

                override fun remove(key: String?): SharedPreferences.Editor = apply { delegate.remove(key) }

                override fun commit(): Boolean = intercept?.invoke(delegate) ?: delegate.commit()
            }
        }
    }

    @After
    fun cleanup() {
        storage.intercept = null
        instrumentation.waitForIdleSync()
        context.deleteSharedPreferences(file)
        disk.deleteSharedPreferences(file)
        if (evidenceRoot.exists()) assertTrue(evidenceRoot.deleteRecursively())
    }

    /** Move only the synthetic XML into a separate Android store. Reopening the same name
     * in the original context could just return its in-process map. Do not write after this. */
    private fun readDisk(): ComposerDraftStore {
        assertFalse(context.isDeviceProtectedStorage)
        assertTrue(disk.moveSharedPreferencesFrom(context, file))
        val fresh = disk.getSharedPreferences(file, Context.MODE_PRIVATE)
        assertNotSame(raw, fresh)
        return ComposerDraftStore(fresh, evidence())
    }

    @Test
    fun clearPrecedesSameEditorOwnerWritesInBothCallOrders() {
        val key = "mo_composer_initial_bot"
        for (clearFirst in listOf(false, true)) {
            val owner = if (clearFirst) "one" else "two"
            val previous = prefs.edit().putString(key, "previous")
            assertTrue(previous.putString("other", "remove").commit())
            val editor = prefs.edit()
            if (clearFirst) {
                editor.clear()
                assertNull(prefs.stagedString(editor, key))
            }
            editor.putString(key, owner)
            if (!clearFirst) editor.clear()
            assertEquals(owner, prefs.stagedString(editor, key))
            store.writeTo(editor, "new", queue, "saved for $owner")
            assertTrue(editor.commit())
            assertFalse(raw.contains("other"))
            assertEquals(owner, raw.getString(key, null))
            assertEquals("saved for $owner", store.read("new"))
            assertTrue(store.dispatchPermitted("new", queue))
        }
        val diskStore = readDisk()
        assertEquals("one", diskStore.initialProfile)
        assertEquals(queue, diskStore.readQueue("new"))
    }

    private fun seed() {
        assertSame(prefs, ChatPreferences.of(storage))
        assertTrue(store.save(first, queue, "original"))
        assertTrue(store.save(other, outside, "outside"))
        assertTrue(store.dispatchPermitted(first, queue))
        assertFalse(store.dispatchPermitted(second, queue))
        assertTrue(store.dispatchPermitted(other, outside))
        instrumentation.waitForIdleSync()
    }

    @Test
    fun realListenerSeesConfirmedMoveAndUnrelatedApplyCannotUndoIt() {
        seed()
        val events = CopyOnWriteArrayList<Pair<String, String>>()
        val sameHandle = AtomicBoolean(true)
        val afterUnregister = AtomicBoolean()
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { handle, key ->
                if (handle !== prefs) sameHandle.set(false)
                if (key == "after-unregister") afterUnregister.set(true)
                if (key == firstKey) {
                    events.add(store.read(first) to store.read(second))
                    store.write(listenerSlot, "listener edit")
                }
            }
        val nested = AtomicBoolean()
        storage.intercept = { editor ->
            storage.intercept = null
            check(editor.commit())
            // This is inside publish, after Android changed its map but before returning the ack.
            assertFalse(raw.contains(firstKey))
            assertEquals("original", raw.getString(secondKey, null))
            store.write(other, "during publication")
            assertEquals("during publication", raw.getString("mo_composer_draft:$other", null))
            nested.set(true)
            true
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        try {
            assertTrue(store.move(first, second, "one"))
            instrumentation.waitForIdleSync()
            assertTrue(nested.get())
            assertTrue(sameHandle.get())
            assertTrue(events.isNotEmpty())
            assertTrue(events.all { it == ("" to "original") })
        } finally {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
        // Drain the listener's async write and prove that unregistration took effect.
        assertTrue(prefs.edit().putLong("after-unregister", 1L).commit())
        instrumentation.waitForIdleSync()
        assertFalse(afterUnregister.get())
        for (view in listOf(store, readDisk())) {
            assertEquals("", view.read(first))
            assertEquals("original", view.read(second))
            assertEquals(queue, view.readQueue(second))
            assertFalse(view.dispatchPermitted(first, queue))
            assertTrue(view.dispatchPermitted(second, queue))
            assertEquals("listener edit", view.read(listenerSlot))
            assertEquals("during publication", view.read(other))
            assertEquals(outside, view.readQueue(other))
        }
    }

    @Test
    fun failedAcknowledgementAndFailedFirstRollbackKeepReadersAndListenersOnTheOldDraft() {
        seed()
        assertTrue(store.save(second, ComposerQueue(), "second"))
        instrumentation.waitForIdleSync()
        val reader = Executors.newSingleThreadExecutor()
        val otherView = ComposerDraftStore(ChatPreferences.of(storage), evidence())
        val updates = CopyOnWriteArrayList<Pair<String, String>>()
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { handle, key ->
                if (key == firstKey || key == secondKey) {
                    val old = handle.getString(firstKey, null).orEmpty()
                    val next = handle.getString(secondKey, null).orEmpty()
                    updates.add(old to next)
                }
            }
        val attempts = AtomicInteger()
        storage.intercept = { editor ->
            when (attempts.incrementAndGet()) {
                1 -> {
                    check(editor.commit())
                    assertFalse(raw.contains(firstKey))
                    assertTrue(raw.contains("mo_composer_queue:$second"))
                    // Pause on the instrumentation thread only. The reader must not need the writer lock.
                    val read =
                        reader.submit {
                            assertEquals("original", otherView.read(first))
                            assertEquals("second", otherView.read(second))
                            assertEquals("original", prefs.all[firstKey])
                            assertTrue(prefs.contains(firstKey))
                            assertEquals(ComposerQueue(), otherView.readQueue(second))
                            assertEquals(queue.entries, otherView.readQueue(first).entries)
                        }
                    read.get(5, TimeUnit.SECONDS)
                    false
                }
                2 -> false // No write. The tentative map is still on disk.
                else -> editor.commit()
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        try {
            assertFalse(store.move(first, second, "one"))
            instrumentation.waitForIdleSync()
            assertTrue(attempts.get() >= 3)
            assertTrue(updates.isNotEmpty())
            assertTrue(updates.all { it == ("original" to "second") })
        } finally {
            storage.intercept = null
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
            reader.shutdownNow()
            assertTrue(reader.awaitTermination(5, TimeUnit.SECONDS))
        }
        // No flush or successful unrelated edit may repair the file before this cold read.
        for (view in listOf(store, readDisk())) {
            assertEquals("original", view.read(first))
            assertEquals("second", view.read(second))
            assertEquals(queue.pauseWaiting(), view.readQueue(first))
            assertEquals(ComposerQueue(), view.readQueue(second))
            assertFalse(view.dispatchPermitted(first, queue))
            assertFalse(view.dispatchPermitted(second, queue))
            assertEquals("outside", view.read(other))
            assertEquals(outside, view.readQueue(other))
        }
    }

    @Test
    fun successfulListenerCanWriteFreshSourceWithoutLosingTheEditor() {
        seed()
        assertTrue(store.writeRewrite(first, "old rewrite", sync = true))
        assertTrue(store.bubble("one", "old").update("old bubble", sync = true))
        instrumentation.waitForIdleSync()
        val fresh = ComposerQueue(listOf(QueuedPrompt("replacement", "manual review")), paused = true)
        val invoked = AtomicBoolean()
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { handle, key ->
                if (key == firstKey && !handle.contains(firstKey) && invoked.compareAndSet(false, true)) {
                    check(store.save(first, fresh, "another edit", listOf(attachment)))
                    check(store.writeRewrite(first, "new rewrite", sync = true))
                    check(store.bubble("one", "old").update("new bubble", sync = true))
                }
            }
        // Only the normal UI call runs on main so Android invokes its listener synchronously.
        // No test latch, worker join or injected wait is used in this path.
        val transfer =
            FutureTask<Unit> {
                val state = ChatState(store).apply { logged = true }
                try {
                    val source = state.trackSession("old", "one")
                    val target = state.trackSession("new", "one")
                    prefs.registerOnSharedPreferenceChangeListener(listener)
                    assertFalse(source.transferQueuedComposerTo(target))
                    assertTrue(invoked.get())
                    assertEquals("another edit", source.input)
                    assertEquals(listOf(attachment), source.draftAttachments)
                    assertEquals(fresh, source.queue)
                    assertEquals("new rewrite", source.rewriteText)
                    assertEquals(SessionIssue.DraftStore, source.queueFeedback?.issue)
                    assertEquals("original", target.input)
                    assertEquals(queue, target.queue)
                    assertEquals("old rewrite", target.rewriteText)
                    assertNull(target.queueFeedback)
                } finally {
                    prefs.unregisterOnSharedPreferenceChangeListener(listener)
                    state.appScope.cancel()
                }
            }
        instrumentation.runOnMainSync(transfer)
        transfer.get()
        instrumentation.waitForIdleSync()
        assertTrue(prefs.edit().putLong("flush", 1L).commit())
        for (view in listOf(store, readDisk())) {
            assertEquals("another edit", view.read(first))
            assertEquals(listOf(attachment), view.readAttachments(first))
            assertEquals(fresh, view.readQueue(first))
            assertFalse(view.dispatchPermitted(first, fresh.copy(paused = false)))
            assertEquals("new rewrite", view.readRewrite(first))
            assertEquals("new bubble", view.bubble("one", "old").read()?.text)
            assertEquals("original", view.read(second))
            assertEquals(queue, view.readQueue(second))
            assertTrue(view.dispatchPermitted(second, queue))
            assertEquals("old rewrite", view.readRewrite(second))
            assertEquals("old bubble", view.bubble("one", "new").read()?.text)
            assertEquals(outside, view.readQueue(other))
        }
    }
}
