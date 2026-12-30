package app.hermes.android

import android.content.SharedPreferences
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
                    if (cleared) data.clear()
                    removed.forEach(data::remove)
                    data.putAll(pending)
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
                key = "key-a2",
                profile = "alpha",
            ),
        )
        val afterOverwriteFailure = coordinator.loadDrafts().single()
        assertEquals("第一条草稿", afterOverwriteFailure.text)
        assertEquals("key-a", afterOverwriteFailure.createKey)
        assertEquals(listOf(attachment), afterOverwriteFailure.attachments)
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

        assertTrue(coordinator.persistDraft(slot = "slot-a", text = "新编辑文本", key = "k-a2", profile = "alpha"))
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
}
