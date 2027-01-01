package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspacePersistenceAndRollbackTest {
    private class FaultInjectingSharedPrefs(
        private val mutateMemoryOnFailedCommit: Boolean = false,
    ) : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        var failNextCommits = 0
        var editCount = 0
        var commitCount = 0
        var applyCount = 0
        val mutatedKeys = mutableListOf<String>()

        fun resetCounters() {
            editCount = 0
            commitCount = 0
            applyCount = 0
            mutatedKeys.clear()
        }

        fun seedString(
            key: String,
            value: String,
        ) {
            data[key] = value
        }

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? = data[key] as? String ?: defValue

        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = (data[key] as? Set<*>)?.map { it as String }?.toMutableSet() ?: defValues

        override fun getInt(
            key: String?,
            defValue: Int,
        ): Int = data[key] as? Int ?: defValue

        override fun getLong(
            key: String?,
            defValue: Long,
        ): Long = data[key] as? Long ?: defValue

        override fun getFloat(
            key: String?,
            defValue: Float,
        ): Float = data[key] as? Float ?: defValue

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean = data[key] as? Boolean ?: defValue

        override fun contains(key: String?): Boolean = key in data

        override fun edit(): SharedPreferences.Editor {
            editCount++
            return object : SharedPreferences.Editor {
                private val pending = LinkedHashMap<String, Any?>()
                private val removed = HashSet<String>()
                private var cleared = false

                override fun putString(
                    key: String?,
                    value: String?,
                ): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            if (value == null) {
                                pending.remove(key)
                                removed.add(key)
                            } else {
                                removed.remove(key)
                                pending[key] = value
                            }
                        }
                    }

                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            if (values == null) {
                                pending.remove(key)
                                removed.add(key)
                            } else {
                                removed.remove(key)
                                pending[key] = values.toSet()
                            }
                        }
                    }

                override fun putInt(
                    key: String?,
                    value: Int,
                ): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            removed.remove(key)
                            pending[key] = value
                        }
                    }

                override fun putLong(
                    key: String?,
                    value: Long,
                ): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            removed.remove(key)
                            pending[key] = value
                        }
                    }

                override fun putFloat(
                    key: String?,
                    value: Float,
                ): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            removed.remove(key)
                            pending[key] = value
                        }
                    }

                override fun putBoolean(
                    key: String?,
                    value: Boolean,
                ): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            removed.remove(key)
                            pending[key] = value
                        }
                    }

                override fun remove(key: String?): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            pending.remove(key)
                            removed.add(key)
                        }
                    }

                override fun clear(): SharedPreferences.Editor =
                    apply {
                        cleared = true
                        pending.clear()
                        removed.clear()
                    }

                private fun flushToMemory() {
                    if (cleared) {
                        data.clear()
                        mutatedKeys += "<clear>"
                    }
                    removed.forEach { key ->
                        data.remove(key)
                        mutatedKeys += key
                    }
                    pending.forEach { (key, value) ->
                        data[key] = value
                        mutatedKeys += key
                    }
                }

                override fun commit(): Boolean {
                    commitCount++
                    val shouldFail = failNextCommits > 0
                    if (shouldFail) failNextCommits--
                    if (!shouldFail || mutateMemoryOnFailedCommit) {
                        flushToMemory()
                    }
                    return !shouldFail
                }

                override fun apply() {
                    applyCount++
                    flushToMemory()
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    @Test
    fun quickReplyDoesNotSendIfNonceRemovalCannotReachDisk() =
        runBlocking {
            for (mutateMemory in listOf(false, true)) {
                val prefs = FaultInjectingSharedPrefs(mutateMemoryOnFailedCommit = mutateMemory)
                val nonce = QuickReplyNonceStore(prefs).issue("acct", "https://example.test/", "rose", "session")
                val target = QuickReplyTarget("acct", "https://example.test/", "rose", "session", nonce, "tag", 42)
                val active = QuickReplyActiveScope(target.accountKeyHash, target.origin, true, setOf(target.profile))
                val disk = FaultInjectingSharedPrefs()
                prefs.all.forEach { (key, value) -> disk.seedString(key, value as String) }
                var sent = 0

                suspend fun reply(storage: SharedPreferences) =
                    processNotificationQuickReply(
                        target = target,
                        rawReplyText = "继续",
                        nonceStore = QuickReplyNonceStore(storage),
                        activeScopeProvider = { active },
                        sender = { _, _, _ -> sent++ },
                    )

                prefs.failNextCommits = 2
                val failed = reply(prefs)
                assertEquals(0, sent)
                assertTrue(failed is QuickReplyOutcome.Failed && failed.routeBackToSession)
                // Only a new user action after reopening the old disk snapshot can send.
                assertTrue(reply(disk) is QuickReplyOutcome.Sent)
                assertTrue(reply(disk) is QuickReplyOutcome.Rejected)
                assertEquals(1, sent)
            }
        }

    @Test
    fun quickReplyRetriesOnlyStorageBeforeSendingOnce() =
        runBlocking {
            val prefs = FaultInjectingSharedPrefs(mutateMemoryOnFailedCommit = true)
            val nonce = QuickReplyNonceStore(prefs).issue("acct", "https://example.test/", "rose", "session")
            val target = QuickReplyTarget("acct", "https://example.test/", "rose", "session", nonce, "tag", 42)
            val active = QuickReplyActiveScope(target.accountKeyHash, target.origin, true, setOf(target.profile))
            var sent = 0
            prefs.resetCounters()
            prefs.failNextCommits = 1
            val outcome =
                processNotificationQuickReply(
                    target = target,
                    rawReplyText = "继续",
                    nonceStore = QuickReplyNonceStore(prefs),
                    activeScopeProvider = { active },
                    sender = { _, _, _ ->
                        assertEquals(2, prefs.commitCount)
                        assertTrue(prefs.contains("delivery-revision"))
                        sent++
                    },
                )
            assertTrue(outcome is QuickReplyOutcome.Sent)
            assertEquals(1, sent)
        }

    private fun sampleAttachment(
        id: String = "att-1",
        name: String = "note.txt",
        mime: String = "text/plain",
        size: Long = 12L,
    ) = ComposerAttachment(id = id, name = name, mime = mime, size = size)

    private fun savedIndexJson(vararg rows: SavedSession): String {
        val snapshot =
            SavedSessionIndexSnapshot(
                entries = emptyList(),
                source = SavedSessionSource.NONE,
                hasRawV2Key = false,
                hasLegacyKeys = false,
                migratedLegacySessionId = null,
            )
        val buffer = FaultInjectingSharedPrefs()
        val editor = buffer.edit()
        writeSavedSessionIndex(editor, rows.toList(), snapshot)
        editor.commit()
        return requireNotNull(buffer.getString(KEY_SESSIONS, null))
    }

    private fun coordinatorFor(
        prefs: SharedPreferences,
        accountKey: String = "acct-1",
        logged: () -> Boolean = { true },
        restored: () -> Boolean = { true },
        current: SessionState,
        composer: SessionState = current,
        order: () -> List<String> = { listOf(current.key) },
        sessions: () -> Map<String, SessionState> = { mapOf(current.key to current) },
        onSaveReading: (SessionState) -> Unit = {},
        commitReturned: ((SharedPreferences.Editor) -> Unit) -> Boolean? = { null },
    ) = WorkspacePersistenceCoordinator(
        prefs = prefs,
        accountKey = accountKey,
        isLogged = logged,
        isRestored = restored,
        currentSession = { current },
        composerSession = { composer },
        sessionOrder = order,
        sessions = sessions,
        saveReadingPosition = onSaveReading,
        returningCheckpoints = { emptySet() },
        commitReturnedDraftsIfWaiting = commitReturned,
    )

    @Test
    fun persistWhenLoggedOutIsNoOpWithZeroWrites() {
        val prefs = FaultInjectingSharedPrefs()
        val existing = SavedSession(sid = "disk-1", botProfile = "alpha", title = "保留", updatedAt = 100L)
        val existingRaw = savedIndexJson(existing)
        prefs.seedString(KEY_SESSIONS, existingRaw)
        prefs.seedString(KEY_CURRENT, localSessionSlot("alpha", "disk-1", false))
        var readingSaves = 0
        val blank = SessionState("blank")
        val coordinator =
            coordinatorFor(
                prefs = prefs,
                logged = { false },
                restored = { true },
                current = blank,
                onSaveReading = { readingSaves++ },
            )

        assertFalse(coordinator.persist(sync = true))
        assertFalse(coordinator.persist(sync = false))
        assertEquals(0, readingSaves)
        assertEquals(0, prefs.editCount)
        assertEquals(0, prefs.commitCount)
        assertEquals(0, prefs.applyCount)
        assertEquals(existingRaw, prefs.getString(KEY_SESSIONS, null))
        assertEquals(localSessionSlot("alpha", "disk-1", false), prefs.getString(KEY_CURRENT, null))
    }

    @Test
    fun persistWhenNotRestoredMergesUnionWithoutClobberingDiskOrCurrentPointer() {
        val prefs = FaultInjectingSharedPrefs()
        val diskRow = SavedSession(sid = "disk-s1", botProfile = "alpha", title = "磁盘会话", updatedAt = 100L)
        val diskSlot = localSessionSlot("alpha", "disk-s1", false)
        prefs.seedString(KEY_SESSIONS, savedIndexJson(diskRow))
        prefs.seedString(KEY_CURRENT, diskSlot)
        val unsavedCurrent = SessionState("draft-current").apply { botProfile = "alpha" }
        val memSession =
            SessionState("mem-key").apply {
                botProfile = "alpha"
                sessionId = "mem-s2"
                title = "内存会话"
                updatedAt = 250L
            }
        val coordinator =
            coordinatorFor(
                prefs = prefs,
                restored = { false },
                current = unsavedCurrent,
                order = { listOf(unsavedCurrent.key, memSession.key) },
                sessions = { mapOf(unsavedCurrent.key to unsavedCurrent, memSession.key to memSession) },
            )

        assertTrue(coordinator.persist(sync = true))
        val after = readSavedSessionIndex(prefs).entries
        assertEquals(setOf("disk-s1", "mem-s2"), after.map { it.sid }.toSet())
        assertEquals("磁盘会话", after.first { it.sid == "disk-s1" }.title)
        assertEquals("内存会话", after.first { it.sid == "mem-s2" }.title)
        assertEquals(diskSlot, prefs.getString(KEY_CURRENT, null))
    }

    @Test
    fun persistWhenNotRestoredAndUnionBecomesEmptyReturnsFalseWithoutWriting() {
        val prefs = FaultInjectingSharedPrefs()
        val desktopRow =
            SavedSession(
                sid = "desk-1",
                historySid = "hist-1",
                botProfile = "alpha",
                updatedAt = 100L,
            )
        prefs.seedString(KEY_SESSIONS, savedIndexJson(desktopRow))
        val replacing =
            SessionState("replacing").apply {
                botProfile = "alpha"
                replacedDesktopRow = desktopRow.localSlot to "hist-1"
            }
        val coordinator =
            coordinatorFor(
                prefs = prefs,
                restored = { false },
                current = replacing,
            )

        assertFalse(coordinator.persist(sync = true))
        assertEquals(0, prefs.editCount)
        assertEquals(listOf("desk-1"), readSavedSessionIndex(prefs).entries.map { it.sid })
    }

    @Test
    fun persistHappyPathOverwritesIndexWritesMetadataAndSupportsReturnedDraftShortCircuit() {
        val prefs = FaultInjectingSharedPrefs()
        prefs.seedString(
            KEY_SESSIONS,
            savedIndexJson(SavedSession(sid = "stale-0", botProfile = "alpha", updatedAt = 10L)),
        )
        var readingSaves = 0
        val current =
            SessionState("s1").apply {
                botProfile = "alpha"
                sessionId = "sess-1"
                title = "主会话"
                updatedAt = 500L
                hostedRoomKey = "room-9"
            }
        val coordinator =
            coordinatorFor(
                prefs = prefs,
                accountKey = "acct-main",
                restored = { true },
                current = current,
                composer = current,
                onSaveReading = { readingSaves++ },
            )

        assertTrue(coordinator.persist(sync = true) { it.putString("extra_marker", "ok") })
        assertEquals(1, readingSaves)
        assertEquals(1, prefs.commitCount)
        assertEquals(listOf("sess-1"), readSavedSessionIndex(prefs).entries.map { it.sid })
        assertEquals(localSessionSlot("alpha", "sess-1", false), prefs.getString(KEY_CURRENT, null))
        assertEquals("room-9", prefs.getString("mo_current_room:acct-main", null))
        assertEquals(newComposerSlot("alpha"), prefs.getString("mo_current_editor:acct-main", null))
        assertEquals("ok", prefs.getString("extra_marker", null))

        val blank = SessionState("blank").apply { botProfile = "alpha" }
        val asyncCoordinator =
            coordinatorFor(
                prefs = prefs,
                accountKey = "acct-main",
                restored = { true },
                current = blank,
            )
        assertTrue(asyncCoordinator.persist(sync = false))
        assertEquals(1, prefs.applyCount)
        assertFalse(prefs.contains(KEY_CURRENT))

        val editsBeforeShortCircuit = prefs.editCount
        var capturedWrite: ((SharedPreferences.Editor) -> Unit)? = null
        val shortCircuitCoordinator =
            coordinatorFor(
                prefs = prefs,
                restored = { true },
                current = current,
                commitReturned = { writeIndex ->
                    capturedWrite = writeIndex
                    false
                },
            )
        assertFalse(shortCircuitCoordinator.persist(sync = true))
        assertEquals(editsBeforeShortCircuit, prefs.editCount)
        assertTrue(capturedWrite != null)
    }

    @Test
    fun quarantineForkSessionPersistsOnceAndMarksReadOnlyPolicy() {
        val prefs = FaultInjectingSharedPrefs()
        val session =
            SessionState("fork-1").apply {
                botProfile = "alpha"
                sessionId = "sid-fork"
                updatedAt = 300L
            }
        val coordinator = coordinatorFor(prefs = prefs, current = session)

        coordinator.quarantineForkSession(session)
        assertTrue(session.forkQuarantined)
        assertEquals(SessionWritePolicy.PendingSourceVerification, session.writePolicy)
        assertEquals(1, prefs.commitCount)
        assertTrue(readSavedSessionIndex(prefs).entries.single().forkQuarantined)

        coordinator.quarantineForkSession(session)
        assertEquals(1, prefs.commitCount)
    }

    @Test
    fun removingTheLastOwnerOfAMovedEditAlsoRetiresItsOriginal() {
        val prefs = FaultInjectingSharedPrefs()
        val current = SessionState("blank").apply { botProfile = "alpha" }
        val coordinator = coordinatorFor(prefs = prefs, current = current)
        val owner = SavedSession("chat", botProfile = "alpha")
        val edit = owner.copy(createKey = "old", pendingText = "修订", updatedAt = 10L, unmovedDraftSlot = "pending:old")
        val original = PendingDraft("原文", "old", updatedAt = 8L, slot = "old", botProfile = "alpha", native = true)
        val unrelated = original.copy(createKey = "other", slot = "other", text = "另一条")
        val index =
            org.json
                .JSONArray()
                .put(encodeSavedSession(owner))
                .put(encodeSavedSession(edit).put("heldEdit", true))
        val newer = original.copy(updatedAt = 11L, text = "新稿")
        assertFalse(edit.copy(updatedAt = 0L).ownsRetainedDraft(newer))
        for (draft in listOf(original, original.copy(botProfile = "beta"), newer)) {
            prefs.seedString(KEY_SESSIONS, index.toString())
            prefs.seedString(KEY_DRAFT, encodeDraftTable(listOf(draft, unrelated)).toString())
            assertEquals(draft == original, readSavedSessionIndex(prefs).retainedEdits.single().ownsRetainedDraft(draft))
            assertTrue(coordinator.persist(sync = true))
            assertFalse(prefs.contains(KEY_SESSIONS))
            val remaining = if (draft == original) setOf(unrelated) else setOf(unrelated, draft)
            assertEquals(remaining, coordinator.loadDrafts().toSet())
        }
    }

    @Test
    fun persistDraftHappyPathAndCommitFailurePreservesPriorStoredDraft() {
        val prefs = FaultInjectingSharedPrefs(mutateMemoryOnFailedCommit = false)
        val session = SessionState("draft-host").apply { botProfile = "alpha" }
        val coordinator = coordinatorFor(prefs = prefs, current = session)
        val attachment = sampleAttachment(id = "att-a", name = "spec.txt", size = 42L)

        assertTrue(
            coordinator.persistDraft(
                slot = "slot-a",
                text = "第一条草稿",
                key = "key-a",
                native = true,
                attachments = listOf(attachment),
                profile = "alpha",
                fromQueue = true,
                separateDraft = true,
            ),
        )
        val saved = coordinator.loadDrafts().single()
        assertEquals("slot-a", saved.slot)
        assertEquals("第一条草稿", saved.text)
        assertEquals("key-a", saved.createKey)
        assertTrue(saved.native)
        assertTrue(saved.fromQueue)
        assertTrue(saved.separateDraft)
        assertEquals("alpha", saved.botProfile)
        assertEquals(listOf(attachment), saved.attachments)

        var editorInvoked = false
        prefs.failNextCommits = 1
        assertFalse(
            coordinator.persistDraft(
                slot = "slot-b",
                text = "未保存成功的新草稿",
                key = "key-b",
                profile = "alpha",
                editComposer = {
                    editorInvoked = true
                    it.putString("should_not_persist", "bad")
                },
            ),
        )
        assertTrue(editorInvoked)
        assertFalse(prefs.contains("should_not_persist"))
        val afterNewSlotFailure = coordinator.loadDrafts()
        assertEquals(listOf("slot-a"), afterNewSlotFailure.map { it.slot })
        assertEquals("第一条草稿", afterNewSlotFailure.single().text)
        assertEquals(listOf(attachment), afterNewSlotFailure.single().attachments)

        prefs.failNextCommits = 1
        assertFalse(
            coordinator.persistDraft(
                slot = "slot-a",
                text = "覆盖失败的文本",
                key = "key-a",
                profile = "alpha",
            ),
        )
        assertEquals(0, prefs.failNextCommits)
        val afterOverwriteFailure = coordinator.loadDrafts().single()
        assertEquals("第一条草稿", afterOverwriteFailure.text)
        assertEquals("key-a", afterOverwriteFailure.createKey)
        assertEquals(listOf(attachment), afterOverwriteFailure.attachments)

        prefs.failNextCommits = 1
        assertFalse(
            coordinator.persistDraft(
                slot = "slot-a",
                text = "换键拒写不影响原槽",
                key = "key-a2",
                profile = "alpha",
            ),
        )
        assertEquals(0, prefs.failNextCommits)
        val afterKeyChangeFailure = coordinator.loadDrafts().single()
        assertEquals("slot-a", afterKeyChangeFailure.slot)
        assertEquals("第一条草稿", afterKeyChangeFailure.text)
        assertEquals("key-a", afterKeyChangeFailure.createKey)
        assertEquals(listOf(attachment), afterKeyChangeFailure.attachments)
    }

    @Test
    fun restoredSnapshotCannotClearAReplacementWithTheSameTextAndSlot() {
        val prefs = FaultInjectingSharedPrefs()
        val session = SessionState("draft-host").apply { botProfile = "alpha" }
        val coordinator = coordinatorFor(prefs = prefs, current = session)
        val draft = PendingDraft("原稿", "request", slot = "request", native = true, botProfile = "alpha")
        val replacement = draft.copy(attachments = listOf(sampleAttachment()))
        prefs.seedString(KEY_DRAFT, encodeDraftTable(listOf(replacement)).toString())
        coordinator.clearDraft(draft.slot, expected = draft)
        assertEquals(replacement, coordinator.loadDrafts().single())
        coordinator.clearDraft(replacement.slot, expected = replacement)
        assertTrue(coordinator.loadDrafts().isEmpty())
    }

    @Test
    fun clearDraftIfTextPreservesNewerEditsAndDeletesOnlyMatchingSlot() {
        val prefs = FaultInjectingSharedPrefs()
        val session = SessionState("draft-host").apply { botProfile = "alpha" }
        val coordinator = coordinatorFor(prefs = prefs, current = session)

        assertTrue(coordinator.persistDraft(slot = "slot-a", text = "旧文本", key = "k-a", profile = "alpha"))
        assertTrue(coordinator.persistDraft(slot = "slot-b", text = "旁路草稿", key = "k-b", profile = "alpha"))

        coordinator.clearDraftIfText("slot-a", "其他文本")
        assertEquals(setOf("slot-a", "slot-b"), coordinator.loadDrafts().map { it.slot }.toSet())

        assertTrue(coordinator.persistDraft(slot = "slot-a", text = "新编辑文本", key = "k-a", profile = "alpha"))
        coordinator.clearDraftIfText("slot-a", "旧文本")
        assertEquals("新编辑文本", coordinator.loadDrafts().first { it.slot == "slot-a" }.text)

        coordinator.clearDraftIfText("slot-a", "  新编辑文本  ")
        assertEquals(listOf("slot-b"), coordinator.loadDrafts().map { it.slot })

        coordinator.clearDraftIfText("missing-slot", "旁路草稿")
        assertEquals(listOf("slot-b"), coordinator.loadDrafts().map { it.slot })

        coordinator.clearDraft("slot-b")
        assertTrue(coordinator.loadDrafts().isEmpty())
        assertFalse(prefs.contains(KEY_DRAFT))
    }

    @Test
    fun rollbackExistingSessionSendRestoresDraftAttachmentsAndPausedQueueWhenPersistFails() {
        val prefs = FaultInjectingSharedPrefs(mutateMemoryOnFailedCommit = true)
        val draftStore = ComposerDraftStore(prefs)
        val slot = localSessionSlot("alpha", "sess-1", false)
        val session =
            SessionState("s1").apply {
                botProfile = "alpha"
                sessionId = "sess-1"
                updatedAt = 500L
            }
        val attachment = sampleAttachment(id = "att-img", name = "photo.png", mime = "image/png", size = 128L)
        val queued = QueuedPrompt(id = "q-1", text = "排队中的消息")
        val initialQueue = ComposerQueue(entries = listOf(queued), paused = false)
        assertTrue(draftStore.save(slot, initialQueue, "请保留我的草稿", listOf(attachment)))
        session.bindDraft(draftStore, slot)

        val coordinator = coordinatorFor(prefs = prefs, restored = { true }, current = session)
        session.lastCreateKey = "ck-send"
        session.pendingText = "请保留我的草稿"
        session.nativePending = NativeCheckpoint(fromQueue = true, attachments = listOf(attachment))

        prefs.failNextCommits = 1
        val persisted =
            coordinator.persist(sync = true) { editor ->
                session.writeComposerCheckpoint(editor, ComposerQueue(), "", emptyList())
            }
        assertFalse(persisted)
        // Simulate Android SharedPreferencesImpl retaining dirty in-memory state after commit() == false.
        assertEquals("", draftStore.read(slot))
        assertTrue(draftStore.readAttachments(slot).isEmpty())
        assertTrue(draftStore.readQueue(slot).entries.isEmpty())

        rollbackExistingSessionSend(prefs, session, fromQueue = true) { edit ->
            coordinator.persist(sync = false, editComposer = edit)
        }

        assertNull(session.nativePending)
        assertEquals("", session.lastCreateKey)
        assertEquals("", session.pendingText)
        assertEquals("请保留我的草稿", session.input)
        assertEquals(listOf(attachment), session.draftAttachments)
        assertTrue(session.queue.paused)
        assertEquals(listOf("q-1"), session.queue.entries.map { it.id })
        assertEquals("请保留我的草稿", draftStore.read(slot))
        assertEquals(listOf(attachment), draftStore.readAttachments(slot))
        assertTrue(draftStore.readQueue(slot).paused)
        assertEquals(listOf("q-1"), draftStore.readQueue(slot).entries.map { it.id })
    }

    @Test
    fun rollbackExistingSessionSendFallsBackToApplyWhenRolledBackPersistAlsoFails() {
        val prefs = FaultInjectingSharedPrefs(mutateMemoryOnFailedCommit = true)
        val draftStore = ComposerDraftStore(prefs)
        val slot = localSessionSlot("alpha", "sess-2", false)
        val session =
            SessionState("s2").apply {
                botProfile = "alpha"
                sessionId = "sess-2"
                updatedAt = 600L
            }
        val attachment = sampleAttachment(id = "att-doc", name = "report.pdf", mime = "application/pdf", size = 256L)
        val queued = QueuedPrompt(id = "q-2", text = "保持未暂停")
        assertTrue(draftStore.save(slot, ComposerQueue(entries = listOf(queued), paused = false), "原文", listOf(attachment)))
        session.bindDraft(draftStore, slot)

        session.lastCreateKey = "ck-2"
        session.pendingText = "原文"
        session.nativePending = NativeCheckpoint(fromQueue = false, attachments = listOf(attachment))

        val coordinator = coordinatorFor(prefs = prefs, restored = { true }, current = session)
        prefs.failNextCommits = 1
        assertFalse(
            coordinator.persist(sync = true) { editor ->
                session.writeComposerCheckpoint(editor, ComposerQueue(), "", emptyList())
            },
        )
        assertEquals("", draftStore.read(slot))

        val loggedOutCoordinator = coordinatorFor(prefs = prefs, logged = { false }, current = session)
        val applyBefore = prefs.applyCount
        rollbackExistingSessionSend(prefs, session, fromQueue = false) { edit ->
            loggedOutCoordinator.persist(sync = true, editComposer = edit)
        }

        assertEquals(applyBefore + 1, prefs.applyCount)
        assertNull(session.nativePending)
        assertEquals("", session.lastCreateKey)
        assertEquals("", session.pendingText)
        assertFalse(session.queue.paused)
        assertEquals("原文", draftStore.read(slot))
        assertEquals(listOf(attachment), draftStore.readAttachments(slot))
        assertFalse(draftStore.readQueue(slot).paused)
        assertEquals(listOf("q-2"), draftStore.readQueue(slot).entries.map { it.id })
    }

    @Test
    fun rollbackDraftSessionSendRestoresPriorDraftTableAttachmentsAndQueueState() {
        val prefs = FaultInjectingSharedPrefs(mutateMemoryOnFailedCommit = true)
        val draftStore = ComposerDraftStore(prefs)
        val slot = newComposerSlot("alpha")
        val session = SessionState("new-chat").apply { botProfile = "alpha" }
        val doc = sampleAttachment(id = "att-new", name = "draft.txt", size = 64L)
        val queued = QueuedPrompt(id = "q-new", text = "等待发送")
        assertTrue(draftStore.save(slot, ComposerQueue(entries = listOf(queued), paused = false), "首条输入", listOf(doc)))
        session.bindDraft(draftStore, slot)

        val coordinator = coordinatorFor(prefs = prefs, current = session)
        assertTrue(coordinator.persistDraft(slot = "existing-slot", text = "已有待发", key = "k-old", profile = "alpha"))
        val previousDraftTableRaw = prefs.getString(KEY_DRAFT, null)
        assertTrue(previousDraftTableRaw != null)

        prefs.failNextCommits = 1
        assertFalse(
            coordinator.persistDraft(
                slot = "k-new",
                text = "首条输入",
                key = "k-new",
                native = true,
                attachments = listOf(doc),
                profile = "alpha",
                fromQueue = true,
                editComposer = { editor ->
                    session.writeComposerCheckpoint(editor, ComposerQueue(), "", emptyList())
                },
            ),
        )
        assertTrue(coordinator.loadDrafts().any { it.slot == "k-new" })
        assertEquals("", draftStore.read(slot))
        assertTrue(draftStore.readAttachments(slot).isEmpty())

        rollbackDraftSessionSend(prefs, session, fromQueue = true, previousDraftTableRaw = previousDraftTableRaw)

        assertEquals(previousDraftTableRaw, prefs.getString(KEY_DRAFT, null))
        assertEquals(listOf("existing-slot"), coordinator.loadDrafts().map { it.slot })
        assertEquals("首条输入", session.input)
        assertEquals(listOf(doc), session.draftAttachments)
        assertTrue(session.queue.paused)
        assertEquals("首条输入", draftStore.read(slot))
        assertEquals(listOf(doc), draftStore.readAttachments(slot))
        assertTrue(draftStore.readQueue(slot).paused)
        assertEquals(listOf("q-new"), draftStore.readQueue(slot).entries.map { it.id })

        // Verify null previousDraftTableRaw removes KEY_DRAFT cleanly and preserves unpaused queue when fromQueue=false.
        val cleanPrefs = FaultInjectingSharedPrefs(mutateMemoryOnFailedCommit = true)
        val cleanDraftStore = ComposerDraftStore(cleanPrefs)
        val cleanSession = SessionState("new-chat-2").apply { botProfile = "beta" }
        val cleanSlot = newComposerSlot("beta")
        assertTrue(cleanDraftStore.save(cleanSlot, ComposerQueue(), "独立草稿", listOf(doc)))
        cleanSession.bindDraft(cleanDraftStore, cleanSlot)
        val cleanCoordinator = coordinatorFor(prefs = cleanPrefs, current = cleanSession)
        assertNull(cleanPrefs.getString(KEY_DRAFT, null))

        cleanPrefs.failNextCommits = 1
        assertFalse(
            cleanCoordinator.persistDraft(
                slot = "k-only",
                text = "独立草稿",
                key = "k-only",
                native = true,
                attachments = listOf(doc),
                profile = "beta",
                fromQueue = false,
                editComposer = { editor ->
                    cleanSession.writeComposerCheckpoint(editor, ComposerQueue(), "", emptyList())
                },
            ),
        )
        assertTrue(cleanPrefs.contains(KEY_DRAFT))
        assertEquals("", cleanDraftStore.read(cleanSlot))

        rollbackDraftSessionSend(cleanPrefs, cleanSession, fromQueue = false, previousDraftTableRaw = null)

        assertFalse(cleanPrefs.contains(KEY_DRAFT))
        assertEquals("独立草稿", cleanSession.input)
        assertEquals(listOf(doc), cleanSession.draftAttachments)
        assertFalse(cleanSession.queue.paused)
        assertEquals("独立草稿", cleanDraftStore.read(cleanSlot))
        assertEquals(listOf(doc), cleanDraftStore.readAttachments(cleanSlot))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun switchBetweenSessionsWithPendingDraftAndRestartPreservesAllDraftsWithoutDraftTableMutationOrAutoResend() {
        val dispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(dispatcher)
        val scope = TestScope(dispatcher)
        val prefsA = FaultInjectingSharedPrefs()
        val prefsB = FaultInjectingSharedPrefs()
        val draftStoreA = ComposerDraftStore(prefsA)
        val draftStoreB = ComposerDraftStore(prefsB)
        val stateA =
            ChatState(draftStoreA).apply {
                logged = true
                authGeneration = 1
            }
        val stateB =
            ChatState(draftStoreB).apply {
                logged = true
                authGeneration = 2
            }
        var autoSendCalls = 0
        try {
            val sessionA = stateA.trackSession("sess-a", "alpha")
            val sessionB = stateA.trackSession("sess-b", "beta")
            val pendingFile = sampleAttachment(id = "att-pending", name = "pending.txt", size = 19L)
            val draftFileA = sampleAttachment(id = "att-draft-a", name = "draft-a.png", mime = "image/png", size = 55L)
            val draftFileB = sampleAttachment(id = "att-draft-b", name = "draft-b.pdf", mime = "application/pdf", size = 88L)
            val pendingUuid = "11111111-2222-3333-4444-555555555555"

            val persistenceA =
                coordinatorFor(
                    prefs = prefsA,
                    accountKey = "acct-a",
                    current = sessionA,
                    order = { stateA.order },
                    sessions = { stateA.sessions },
                )
            val persistenceB =
                coordinatorFor(
                    prefs = prefsB,
                    accountKey = "acct-b",
                    current = stateB.composer,
                    order = { stateB.order },
                    sessions = { stateB.sessions },
                )
            assertTrue(
                persistenceA.persistDraft(
                    slot = pendingUuid,
                    text = "待确认指令",
                    key = pendingUuid,
                    native = true,
                    attachments = listOf(pendingFile),
                    profile = "alpha",
                    separateDraft = true,
                ),
            )
            assertTrue(sessionA.saveComposer(ComposerQueue(), "新草稿A", listOf(draftFileA)))
            assertTrue(sessionB.saveComposer(ComposerQueue(), "草稿B", listOf(draftFileB)))
            stateA.currentKey = sessionA.key

            val router =
                DirectorySessionRouter(
                    state = stateA,
                    archivedEntries = { emptyList() },
                    forkLinks = { emptyList() },
                    routinesSnapshots = { emptyMap() },
                    isProfileActive = { false },
                    canListSessions = { true },
                    isSessionDenied = { false },
                    isPhysicalDenied = { _, _ -> false },
                )
            val navA =
                SessionNavigationCoordinator(
                    state = stateA,
                    scope = scope,
                    directoryRouter = router,
                    access =
                        object : SessionNavigationAccess {
                            override fun nextRoute(): String? = "alpha"

                            override fun canStartChat(profile: String?): Boolean = true

                            override fun canDisplayProfile(profile: String?): Boolean = true

                            override fun canListSessions(profile: String?): Boolean = true

                            override fun isSessionDenied(session: SessionState): Boolean = false

                            override fun isPhysicalDenied(
                                profile: String?,
                                sessionId: String?,
                            ): Boolean = false

                            override fun crossesForkBoundary(session: SessionState): Boolean = false
                        },
                    persistence =
                        object : SessionNavigationPersistence {
                            override fun persist(): Boolean = persistenceA.persist(sync = true)

                            override fun quarantineForkSession(session: SessionState) {
                                persistenceA.quarantineForkSession(session)
                            }
                        },
                    groups =
                        object : SessionNavigationGroups {
                            override fun bind(
                                draftKey: String,
                                room: HostedGroupRoom,
                            ) = Unit

                            override fun roomForDraft(draftKey: String): HostedGroupRoom? = null
                        },
                    reading =
                        object : SessionNavigationReading {
                            override fun hydrate(
                                session: SessionState,
                                touch: Boolean,
                            ) = Unit

                            override fun touch(session: SessionState) = Unit

                            override fun saveNow(session: SessionState) = Unit

                            override fun enteringRead(entry: ConversationReads.Entry) = Unit
                        },
                    sync =
                        object : SessionNavigationSync {
                            override fun requestHistory(session: SessionState) {
                                autoSendCalls++
                            }

                            override fun watchSubagents(session: SessionState) = Unit

                            override fun observeDirectorySession(session: SessionState) {
                                autoSendCalls++
                            }

                            override suspend fun reconcileObservedCheckpoint(
                                session: SessionState,
                                profile: String,
                                authGen: Int,
                                current: () -> Boolean,
                            ): ObservationReconcileOutcome = ObservationReconcileOutcome.Unconfirmed
                        },
                    destination =
                        object : SessionNavigationDestination {
                            override fun selectBotProfile(profile: String) = Unit

                            override fun setNextProfile(profile: String?) = Unit

                            override fun setRequestedLocation(location: TimelineLocation?) = Unit

                            override fun setBotReturn(returnTo: HermesWorkspace.Settings?) = Unit

                            override fun revealDestinationChat() = Unit
                        },
                )

            val rawDraftTableBefore = prefsA.getString(KEY_DRAFT, null)
            prefsA.resetCounters()

            assertTrue(navA.switchTo(sessionB.key))
            assertEquals(sessionB.key, stateA.currentKey)
            assertFalse(KEY_DRAFT in prefsA.mutatedKeys)
            assertEquals(rawDraftTableBefore, prefsA.getString(KEY_DRAFT, null))
            assertEquals(0, autoSendCalls)

            // Simulate process restart against the same persisted stores for account A and isolated account B.
            val restartedDraftStoreA = ComposerDraftStore(prefsA)
            val restartedStateA = ChatState(restartedDraftStoreA)
            val restartedPersistenceA =
                coordinatorFor(
                    prefs = prefsA,
                    accountKey = "acct-a",
                    current = restartedStateA.composer,
                    order = { restartedStateA.order },
                    sessions = { restartedStateA.sessions },
                )
            try {
                val pending = restartedPersistenceA.loadDrafts().single()
                assertEquals(pendingUuid, pending.slot)
                assertEquals(pendingUuid, pending.createKey)
                assertEquals("待确认指令", pending.text)
                assertTrue(pending.native)
                assertTrue(pending.separateDraft)
                assertEquals("alpha", pending.botProfile)
                assertEquals(listOf(pendingFile), pending.attachments)

                val slotA = localSessionSlot("alpha", "sess-a", false)
                val slotB = localSessionSlot("beta", "sess-b", false)
                assertEquals("新草稿A", restartedDraftStoreA.read(slotA))
                assertEquals(listOf(draftFileA), restartedDraftStoreA.readAttachments(slotA))
                assertEquals("草稿B", restartedDraftStoreA.read(slotB))
                assertEquals(listOf(draftFileB), restartedDraftStoreA.readAttachments(slotB))
                assertTrue(persistenceB.loadDrafts().isEmpty())
                assertEquals(0, autoSendCalls)
            } finally {
                restartedStateA.appScope.cancel()
            }
        } finally {
            stateA.appScope.cancel()
            stateB.appScope.cancel()
            scope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun onlyTheCommittedDraftCanBeRetiredByItsOwnTurnWithTheSameBodyAndFiles() {
        val prefs = FaultInjectingSharedPrefs()
        val coordinator = coordinatorFor(prefs, current = SessionState("host").apply { botProfile = "alpha" })
        val files = listOf(sampleAttachment("image", "original.png", "image/png"))
        val key = "request"
        val body = "原图"
        var committed: PendingDraft? = null

        fun persist() =
            coordinator.persistDraft(
                slot = key,
                text = body,
                key = key,
                native = true,
                attachments = files,
                profile = "alpha",
                onPersisted = { committed = it },
            )

        prefs.failNextCommits = 1
        assertFalse(persist())
        assertNull(committed)
        assertTrue(persist())
        val original = requireNotNull(committed)
        val stream = NativeTurnStream(NativeCheckpoint(attachments = files), original)
        val row =
            SavedSession(
                "chat",
                botProfile = "alpha",
                createKey = key,
                pendingText = body,
                nativePending = NativeCheckpoint(attachments = files),
            )
        assertTrue(original.transferredToSession("chat", listOf(row)))
        val choice = FirstTurnModel("alpha", "provider", "model")
        val selected = original.copy(firstTurn = choice)
        val chosenRow = row.copy(nativePending = NativeCheckpoint(attachments = files, firstTurn = choice))
        assertFalse(selected.transferredToSession("chat", listOf(row)))
        assertTrue(selected.transferredToSession("chat", listOf(chosenRow)))
        assertFalse(original.transferredToSession("other", listOf(row)))
        assertFalse(original.transferredToSession("chat", listOf(row, row.copy(sid = "other"))))
        assertFalse(original.transferredToSession("chat", listOf(row.copy(nativePending = null))))
        assertFalse(original.transferredToSession("chat", listOf(row.copy(pendingText = "旧稿"))))
        assertFalse(original.transferredToSession("chat", listOf(row.copy(nativePending = NativeCheckpoint()))))
        val editor = UnsubmittedNativeRecovery(ComposerQueue(), body, files, "保留")
        val returned = QueuedPrompt(key, body, files)
        val queued = editor.copy(queue = ComposerQueue().holdForReview(returned), draft = "另一条", files = emptyList())
        assertTrue(original.returnedTo("alpha", key, editor))
        assertTrue(original.returnedTo("alpha", key, queued))
        assertFalse(original.returnedTo("beta", key, queued))
        assertFalse(original.returnedTo("alpha", key, editor.copy(files = emptyList())))
        val moved = queued.copy(queue = ComposerQueue(listOf(returned.copy(id = "other"))))
        assertFalse(original.returnedTo("alpha", key, moved))
        assertTrue(original.returnedTo("alpha", key, moved.copy(returnedId = "other")))
        assertFalse(original.returnedTo("alpha", key, editor.copy(returnedId = "missing")))
        assertEquals(original, coordinator.loadDrafts().single())
        coordinator.clearTransferredDraft(null, "alpha", key, body, files)
        coordinator.clearTransferredDraft(stream.originalDraft, "beta", key, body, files)
        coordinator.clearTransferredDraft(stream.originalDraft, "alpha", "another", body, files)
        coordinator.clearTransferredDraft(stream.originalDraft, "alpha", key, "改稿", files)
        coordinator.clearTransferredDraft(stream.originalDraft, "alpha", key, body, emptyList())
        coordinator.clearTransferredDraft(stream.originalDraft, "alpha", key, body, listOf(sampleAttachment()))
        assertEquals(original, coordinator.loadDrafts().single())

        // Even the same text and files can be staged again while the previous turn is reconnecting.
        val next = original.copy(updatedAt = original.updatedAt + 1, separateDraft = true)
        prefs.seedString(KEY_DRAFT, encodeDraftTable(listOf(next)).toString())
        coordinator.clearTransferredDraft(stream.originalDraft, "alpha", key, body, files)
        assertEquals(next, coordinator.loadDrafts().single())
        coordinator.clearTransferredDraft(next, "alpha", key, body, files)
        assertTrue(coordinator.loadDrafts().isEmpty())
    }

    @Test
    fun clearDraftMissingSlotIsNoOpWithZeroEditsAndPreservesRawBytes() {
        val host = SessionState("host").apply { botProfile = "alpha" }

        // Empty prefs
        val emptyPrefs = FaultInjectingSharedPrefs()
        val emptyCoordinator = coordinatorFor(prefs = emptyPrefs, current = host)
        emptyCoordinator.clearDraft("missing-slot")
        assertEquals(0, emptyPrefs.editCount)
        assertEquals(0, emptyPrefs.commitCount)
        assertEquals(0, emptyPrefs.applyCount)
        assertFalse(emptyPrefs.contains(KEY_DRAFT))

        // Missing slot in populated v2 table
        val populatedPrefs = FaultInjectingSharedPrefs()
        val populatedCoordinator = coordinatorFor(prefs = populatedPrefs, current = host)
        assertTrue(populatedCoordinator.persistDraft(slot = "slot-a", text = "保留草稿", key = "k-a", profile = "alpha"))
        val populatedRaw = requireNotNull(populatedPrefs.getString(KEY_DRAFT, null))
        populatedPrefs.resetCounters()
        populatedCoordinator.clearDraft("missing-slot")
        assertEquals(0, populatedPrefs.editCount)
        assertEquals(0, populatedPrefs.commitCount)
        assertEquals(0, populatedPrefs.applyCount)
        assertEquals(populatedRaw, populatedPrefs.getString(KEY_DRAFT, null))

        // Legacy single-object mo_draft_v1
        val legacyPrefs = FaultInjectingSharedPrefs()
        val legacyRaw = """{"text":"legacy draft","ck":"legacy-uuid","updatedAt":12345}"""
        legacyPrefs.seedString(KEY_DRAFT, legacyRaw)
        val legacyCoordinator = coordinatorFor(prefs = legacyPrefs, current = host)
        legacyCoordinator.clearDraft("missing-slot")
        legacyCoordinator.clearDraft("legacy-uuid")
        assertEquals(0, legacyPrefs.editCount)
        assertEquals(0, legacyPrefs.commitCount)
        assertEquals(0, legacyPrefs.applyCount)
        assertEquals(legacyRaw, legacyPrefs.getString(KEY_DRAFT, null))

        // Corrupt JSON mo_draft_v1
        val corruptPrefs = FaultInjectingSharedPrefs()
        val corruptRaw = """{"v":2,"slots":{corrupt"""
        corruptPrefs.seedString(KEY_DRAFT, corruptRaw)
        val corruptCoordinator = coordinatorFor(prefs = corruptPrefs, current = host)
        corruptCoordinator.clearDraft("missing-slot")
        assertEquals(0, corruptPrefs.editCount)
        assertEquals(0, corruptPrefs.commitCount)
        assertEquals(0, corruptPrefs.applyCount)
        assertEquals(corruptRaw, corruptPrefs.getString(KEY_DRAFT, null))

        // Malformed v2 slots field
        val malformedPrefs = FaultInjectingSharedPrefs()
        val malformedRaw = """{"v":2,"slots":"not-an-object"}"""
        malformedPrefs.seedString(KEY_DRAFT, malformedRaw)
        val malformedCoordinator = coordinatorFor(prefs = malformedPrefs, current = host)
        malformedCoordinator.clearDraft("missing-slot")
        assertEquals(0, malformedPrefs.editCount)
        assertEquals(0, malformedPrefs.commitCount)
        assertEquals(0, malformedPrefs.applyCount)
        assertEquals(malformedRaw, malformedPrefs.getString(KEY_DRAFT, null))
    }

    @Test
    fun branchPrefsForReturnsRootPrefsWhenProfileNullAndSanitizesSlashesOtherwise() {
        val rootPrefs = FaultInjectingSharedPrefs()
        val capturedNames = mutableListOf<Pair<String, Int>>()
        val profilePrefs = FaultInjectingSharedPrefs()
        val fakeContext =
            object : ContextWrapper(null) {
                override fun getSharedPreferences(
                    name: String,
                    mode: Int,
                ): SharedPreferences {
                    capturedNames += name to mode
                    return profilePrefs
                }
            }

        assertTrue(branchPrefsFor(fakeContext, rootPrefs, "acct/1", null) === rootPrefs)
        assertTrue(capturedNames.isEmpty())

        assertTrue(branchPrefsFor(fakeContext, rootPrefs, "acct/1", "team/alpha") === profilePrefs)
        assertEquals(listOf("mo.branches.acct_1.team_alpha" to Context.MODE_PRIVATE), capturedNames)
    }
}
