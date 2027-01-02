package app.hermes.android

import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.runners.Enclosed
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Enclosed::class)
class PhoneStartupCacheTest {
    @RunWith(Parameterized::class)
    internal class ResolutionMatrix(
        private val name: String,
        private val unlocked: Boolean,
        private val directoryDeniedAll: Boolean,
        private val allowedBots: Set<String>,
        private val receipts: Set<String>,
        private val initialBot: String?,
        private val editor: String?,
        private val room: String?,
        private val current: String?,
        private val sessions: List<SavedSession>,
        private val deniedDirectories: Set<String>,
        private val deniedPhysical: Set<String>,
        private val personalPending: Set<String>,
        private val expectedReason: PhoneStartupUnavailableReason?,
        private val expectedBot: String?,
        private val expectedSlot: String?,
        private val expectedEditable: Boolean?,
    ) {
        @Test
        fun resolvesAccessAndDestinationStrictly() {
            val resolution =
                resolvePhoneStartupDestination(
                    unlocked = unlocked,
                    directoryDeniedAll = directoryDeniedAll,
                    allowedBots = allowedBots,
                    hasReceipt = { it in receipts },
                    initialBot = initialBot,
                    editor = editor,
                    room = room,
                    current = current,
                    sessions = sessions,
                    directoryDenied = { it in deniedDirectories },
                    physicalDenied = { it in deniedPhysical },
                    personalPending = { it in personalPending },
                )
            if (expectedReason != null) {
                assertEquals(name, PhoneStartupResolution.Unavailable(expectedReason), resolution)
            } else {
                val ready = resolution as? PhoneStartupResolution.Ready
                assertNotNull(name, ready)
                assertEquals(name, expectedBot, ready!!.destination.bot)
                assertEquals(name, expectedSlot, ready.destination.slot)
                assertEquals(name, expectedEditable, ready.destination.editable)
            }
        }

        companion object {
            private val writableSession =
                SavedSession(
                    sid = "sess-1",
                    title = "Existing",
                    updatedAt = 100L,
                    historySid = "hist-1",
                    botProfile = "default",
                    confirmedSid = "conf-1",
                    sourceChannel = "local",
                )
            private val viewOnlySession = writableSession.copy(legacyUnattachable = true)
            private val runningSession = writableSession.copy(nativePending = NativeCheckpoint(admissionId = "adm-1"))
            private val pendingTextSession = writableSession.copy(pendingText = "unsent")
            private val desktopUnconfirmedSession = writableSession.copy(desktopUnconfirmed = true)
            private val attachNeededSession = writableSession.copy(sourceChannel = null)
            private val localArchiveSession = writableSession.copy(localArchive = true)
            private val defaultEditor = newComposerSlot("default")

            @JvmStatic
            @Parameterized.Parameters(name = "{0}")
            fun cases(): List<Array<Any?>> =
                listOf(
                    arrayOf(
                        "clean-first-new-chat-authorized",
                        true,
                        false,
                        setOf("default"),
                        setOf("default"),
                        null,
                        defaultEditor,
                        null,
                        null,
                        emptyList<SavedSession>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        null,
                        "default",
                        defaultEditor,
                        true,
                    ),
                    arrayOf(
                        "initial-bot-new-slot-authorized",
                        true,
                        false,
                        setOf("default"),
                        setOf("default"),
                        "default",
                        defaultEditor,
                        null,
                        null,
                        emptyList<SavedSession>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        null,
                        "default",
                        "new",
                        true,
                    ),
                    arrayOf(
                        "locked-device-blocks-new-chat",
                        false,
                        false,
                        setOf("default"),
                        setOf("default"),
                        null,
                        defaultEditor,
                        null,
                        null,
                        emptyList<SavedSession>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        PhoneStartupUnavailableReason.LOCKED,
                        null,
                        null,
                        null,
                    ),
                    arrayOf(
                        "locked-device-blocks-existing-session",
                        false,
                        false,
                        setOf("default"),
                        setOf("default"),
                        null,
                        null,
                        null,
                        writableSession.localSlot,
                        listOf(writableSession),
                        emptySet<String>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        PhoneStartupUnavailableReason.LOCKED,
                        null,
                        null,
                        null,
                    ),
                    arrayOf(
                        "global-directory-denied",
                        true,
                        true,
                        setOf("default"),
                        setOf("default"),
                        null,
                        defaultEditor,
                        null,
                        null,
                        emptyList<SavedSession>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        PhoneStartupUnavailableReason.UNAUTHORIZED,
                        null,
                        null,
                        null,
                    ),
                    arrayOf(
                        "missing-delivery-receipt-blocks-unverified-cache",
                        true,
                        false,
                        setOf("default"),
                        emptySet<String>(),
                        null,
                        defaultEditor,
                        null,
                        null,
                        emptyList<SavedSession>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        PhoneStartupUnavailableReason.UNAUTHORIZED,
                        null,
                        null,
                        null,
                    ),
                    arrayOf(
                        "revoked-bot-blocks-editor",
                        true,
                        false,
                        setOf("other"),
                        setOf("default", "other"),
                        null,
                        defaultEditor,
                        null,
                        null,
                        emptyList<SavedSession>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        PhoneStartupUnavailableReason.UNAUTHORIZED,
                        null,
                        null,
                        null,
                    ),
                    arrayOf(
                        "per-bot-directory-denied-blocks-editor",
                        true,
                        false,
                        setOf("default"),
                        setOf("default"),
                        null,
                        defaultEditor,
                        null,
                        null,
                        emptyList<SavedSession>(),
                        setOf("default"),
                        emptySet<String>(),
                        emptySet<String>(),
                        PhoneStartupUnavailableReason.UNAUTHORIZED,
                        null,
                        null,
                        null,
                    ),
                    arrayOf(
                        "fresh-install-no-pointer-never-guesses",
                        true,
                        false,
                        setOf("default"),
                        setOf("default"),
                        null,
                        null,
                        null,
                        null,
                        emptyList<SavedSession>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        PhoneStartupUnavailableReason.NO_CACHE,
                        null,
                        null,
                        null,
                    ),
                    arrayOf(
                        "group-room-never-shows-private-cache",
                        true,
                        false,
                        setOf("default"),
                        setOf("default"),
                        null,
                        defaultEditor,
                        "room-1",
                        null,
                        emptyList<SavedSession>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        PhoneStartupUnavailableReason.NO_CACHE,
                        null,
                        null,
                        null,
                    ),
                    arrayOf(
                        "malformed-editor-key-rejected",
                        true,
                        false,
                        setOf("default"),
                        setOf("default"),
                        null,
                        "tampered:default",
                        null,
                        null,
                        emptyList<SavedSession>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        PhoneStartupUnavailableReason.NO_CACHE,
                        null,
                        null,
                        null,
                    ),
                    arrayOf(
                        "existing-writable-session",
                        true,
                        false,
                        setOf("default"),
                        setOf("default"),
                        null,
                        null,
                        null,
                        writableSession.localSlot,
                        listOf(writableSession),
                        emptySet<String>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        null,
                        "default",
                        writableSession.localSlot,
                        true,
                    ),
                    arrayOf(
                        "existing-view-only-session-is-read-only",
                        true,
                        false,
                        setOf("default"),
                        setOf("default"),
                        null,
                        null,
                        null,
                        viewOnlySession.localSlot,
                        listOf(viewOnlySession),
                        emptySet<String>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        null,
                        "default",
                        viewOnlySession.localSlot,
                        false,
                    ),
                    arrayOf(
                        "existing-running-session-is-read-only",
                        true,
                        false,
                        setOf("default"),
                        setOf("default"),
                        null,
                        null,
                        null,
                        runningSession.localSlot,
                        listOf(runningSession),
                        emptySet<String>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        null,
                        "default",
                        runningSession.localSlot,
                        false,
                    ),
                    arrayOf(
                        "existing-pending-text-session-is-read-only",
                        true,
                        false,
                        setOf("default"),
                        setOf("default"),
                        null,
                        null,
                        null,
                        pendingTextSession.localSlot,
                        listOf(pendingTextSession),
                        emptySet<String>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        null,
                        "default",
                        pendingTextSession.localSlot,
                        false,
                    ),
                    arrayOf(
                        "existing-desktop-unconfirmed-session-is-read-only",
                        true,
                        false,
                        setOf("default"),
                        setOf("default"),
                        null,
                        null,
                        null,
                        desktopUnconfirmedSession.localSlot,
                        listOf(desktopUnconfirmedSession),
                        emptySet<String>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        null,
                        "default",
                        desktopUnconfirmedSession.localSlot,
                        false,
                    ),
                    arrayOf(
                        "existing-attach-needed-session-is-read-only",
                        true,
                        false,
                        setOf("default"),
                        setOf("default"),
                        null,
                        null,
                        null,
                        attachNeededSession.localSlot,
                        listOf(attachNeededSession),
                        emptySet<String>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        null,
                        "default",
                        attachNeededSession.localSlot,
                        false,
                    ),
                    arrayOf(
                        "existing-local-archive-never-shown",
                        true,
                        false,
                        setOf("default"),
                        setOf("default"),
                        null,
                        null,
                        null,
                        localArchiveSession.localSlot,
                        listOf(localArchiveSession),
                        emptySet<String>(),
                        emptySet<String>(),
                        emptySet<String>(),
                        PhoneStartupUnavailableReason.NO_CACHE,
                        null,
                        null,
                        null,
                    ),
                    arrayOf(
                        "existing-session-physical-alias-denied",
                        true,
                        false,
                        setOf("default"),
                        setOf("default"),
                        null,
                        null,
                        null,
                        writableSession.localSlot,
                        listOf(writableSession),
                        emptySet<String>(),
                        setOf(profileSessionKey("default", "conf-1")),
                        emptySet<String>(),
                        PhoneStartupUnavailableReason.UNAUTHORIZED,
                        null,
                        null,
                        null,
                    ),
                    arrayOf(
                        "existing-session-personal-access-pending",
                        true,
                        false,
                        setOf("default"),
                        setOf("default"),
                        null,
                        null,
                        null,
                        writableSession.localSlot,
                        listOf(writableSession),
                        emptySet<String>(),
                        emptySet<String>(),
                        setOf(profileSessionKey("default", "hist-1")),
                        PhoneStartupUnavailableReason.UNAUTHORIZED,
                        null,
                        null,
                        null,
                    ),
                )
        }
    }

    class HandoffAndSelection {
        @Test
        fun readingAnchorsRetainThePartialRowOffsetWhenEarlierMessagesChange() {
            val anchor = ReadingRow("assistant", 3L, null, 100L)
            val previous = ReadingRow("user", 2L, null, 80L)
            val next = ReadingRow("user", 4L, null, 130L)
            val position =
                ChatReadingPosition(
                    listOf(ReadingMark(anchor, "body:0:example", 250, 50), ReadingMark(anchor, null, 180, 240)),
                    302,
                )
            assertEquals(1 to 122, phoneHistoryAnchor(listOf(previous, anchor, next), position))
            assertEquals(0 to 122, phoneHistoryAnchor(listOf(anchor, next), position))
            assertEquals(1 to 0, phoneHistoryAnchor(listOf(previous, next), position))
            val fromPreview = captureReadingPosition(listOf(ReadingMark(anchor, null, -122, 240)), 0, 90)
            assertEquals(302, fromPreview?.restore(listOf(ReadingMark(anchor, null, 180, 240))))
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        @Test
        fun coldEditorSavesOnlyItsVerifiedLocalPointerAndPreservesAllOtherRecords() {
            Dispatchers.setMain(Dispatchers.Unconfined)
            var owner: ChatState? = null
            try {
                val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
                val drafts = ComposerDraftStore(prefs)
                owner = ChatState(drafts)
                val slot = newComposerSlot("default")
                owner.restoreDefaultComposer("default", hasSavedEditor = false, groupDraft = false)
                owner.composer.input = "offlinedraft"
                val index = """[{"sid":"session-1","botProfile":"default"}]"""
                prefs
                    .edit()
                    .putString(KEY_CURRENT, "stale")
                    .putString(KEY_SESSIONS, index)
                    .putString(KEY_DRAFT, "pending")
                    .apply()
                savePhoneStartupEditor(prefs, "account", drafts, owner.composer, previewEpoch = "")
                assertEquals(slot, prefs.getString("mo_current_editor:account", null))
                assertNull(prefs.getString(KEY_CURRENT, null))
                assertEquals(index, prefs.getString(KEY_SESSIONS, null))
                assertEquals("pending", prefs.getString(KEY_DRAFT, null))
                assertEquals("offlinedraft", drafts.read(slot))

                prefs
                    .edit()
                    .remove("mo_current_editor:account")
                    .putString("mo_current_room:account", "group")
                    .apply()
                savePhoneStartupEditor(prefs, "account", drafts, owner.composer, previewEpoch = "")
                assertNull(prefs.getString("mo_current_editor:account", null))
                prefs.edit().remove("mo_current_room:account").apply()
                owner.composer.botProfile = "other"
                savePhoneStartupEditor(prefs, "account", drafts, owner.composer, previewEpoch = "")
                assertNull(prefs.getString("mo_current_editor:account", null))
                assertEquals("offlinedraft", drafts.read(slot))
            } finally {
                try {
                    owner?.dispose()
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }

        @Test
        fun anUnsentGroupBindingCanNeverOpenAsAPrivateBotDraft() {
            for (initial in listOf("default", null)) {
                val actual = if (initial == "default") "new" else newComposerSlot("default")
                val result =
                    resolvePhoneStartupDestination(
                        unlocked = true,
                        directoryDeniedAll = false,
                        allowedBots = setOf("default"),
                        hasReceipt = { true },
                        initialBot = initial,
                        editor = newComposerSlot("default"),
                        room = null,
                        current = null,
                        sessions = emptyList(),
                        directoryDenied = { false },
                        physicalDenied = { false },
                        groupBound = { it == actual },
                    )
                assertEquals(PhoneStartupResolution.Unavailable(PhoneStartupUnavailableReason.NO_CACHE), result)
            }
        }

        @Test
        fun emptyPortHelpRequiresAnOtherwiseValidHttpsAddress() {
            val context = TestXmlResources.contextFor(HermesLocale.ZH_CN)
            val fallback = "核对地址"
            val help = "冒号后输入端口号，或删除主机名后的冒号。"
            assertEquals(
                help,
                phoneEntryAddressProblem("https://model.invalid:", fallback, HermesLocale.ZH_CN, context),
            )
            assertEquals(
                help,
                phoneEntryAddressProblem("https://model.invalid:/v1", fallback, HermesLocale.ZH_CN, context),
            )
            assertEquals(
                help,
                phoneEntryAddressProblem("  HTTPS://model.invalid:  ", fallback, HermesLocale.ZH_CN, context),
            )
            for (url in listOf(
                "http://model.invalid:",
                "https://model.invalid:443:",
                "https://model.invalid:0",
                "https://model.invalid/v1:",
                "https://model.invalid:?key=example",
                "https://user@model.invalid:",
                "https://localhost:",
                "https://127.0.0.1:",
                "https://:",
                "https://model.invalid:443",
                "",
            )) {
                assertEquals(url, fallback, phoneEntryAddressProblem(url, fallback, HermesLocale.ZH_CN, context))
            }
        }

        @Test
        fun aPendingKeyboardEditNeverReceivesAnOlderSelectionEvenWithTheSameText() {
            val target = SessionState("editor").apply { input = "abcdef" }
            target.keyboardEdits.begin()
            assertFalse(target.applyStartupSelection("abcdef", TextRange(1, 2)))
            assertEquals(TextRange(6), target.composerEditor.selection)
            assertTrue(target.keyboardEdits.awaitingInput)
            target.keyboardEdits.invalidate()
            target.input = "new text"
            assertFalse(target.applyStartupSelection("abcdef", TextRange(0)))
            assertEquals("new text", target.input)
        }

        @Test
        fun newChatHandoffRestoresSelectionAndRejectsMismatches() {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val drafts = ComposerDraftStore(prefs)
            val slot = newComposerSlot("default")
            val composer =
                SessionState("editor-0").apply {
                    botProfile = "default"
                    bindDraft(drafts, slot)
                    input = "offlinedraft edited"
                }
            val valid =
                PhoneStartupHandoff(
                    home = "a".repeat(32),
                    accountKey = "acct-1",
                    bot = "default",
                    slot = slot,
                    sessionLocalSlot = null,
                    draftText = "offlinedraft edited",
                    selection = TextRange(2, 11),
                )
            assertEquals(true to false, applyPhoneStartupHandoff(valid, "acct-1", composer, isComposer = true, { true }, { false }))
            assertEquals(TextRange(2, 11), composer.composerEditor.selection)

            // Out-of-bounds selection is safely clamped without corrupting text.
            val clamped = valid.copy(selection = TextRange(0, 999))
            assertEquals(true to false, applyPhoneStartupHandoff(clamped, "acct-1", composer, isComposer = true, { true }, { false }))
            assertEquals(TextRange(0, "offlinedraft edited".length), composer.composerEditor.selection)

            // Account, bot, slot, text, denial, and view-only mismatches must be rejected.
            composer.applyStartupSelection("offlinedraft edited", TextRange(1, 3))
            assertEquals(
                false to false,
                applyPhoneStartupHandoff(valid.copy(accountKey = "acct-2"), "acct-1", composer, isComposer = true, { true }, { false }),
            )
            assertEquals(
                false to false,
                applyPhoneStartupHandoff(valid.copy(draftText = "different"), "acct-1", composer, isComposer = true, { true }, { false }),
            )
            assertEquals(
                false to false,
                applyPhoneStartupHandoff(valid, "acct-1", composer, isComposer = true, { false }, { false }),
            )
            assertEquals(
                false to false,
                applyPhoneStartupHandoff(valid, "acct-1", composer, isComposer = true, { true }, { true }),
            )
            assertEquals(
                false to false,
                applyPhoneStartupHandoff(valid, "acct-1", composer, isComposer = false, { true }, { false }),
            )
            assertEquals(TextRange(1, 3), composer.composerEditor.selection)
        }

        @Test
        fun existingSessionHandoffRestoresSelectionAndReadingPositionIncludingBottomReset() {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val drafts = ComposerDraftStore(prefs)
            val localSlot = localSessionSlot("default", "sess-1", false)
            val initialPos =
                ChatReadingPosition(
                    listOf(ReadingMark(ReadingRow("assistant", 10L, null, 100L), null, 40, 200)),
                    120,
                )
            val scrolledPos =
                ChatReadingPosition(
                    listOf(ReadingMark(ReadingRow("user", 12L, null, 200L), null, 300, 90)),
                    310,
                )
            val session =
                SessionState("s1").apply {
                    botProfile = "default"
                    sessionId = "sess-1"
                    bindDraft(drafts, localSlot)
                    input = "follow-up"
                    readingPosition = initialPos
                }

            val unchanged =
                PhoneStartupHandoff(
                    home = "a".repeat(32),
                    accountKey = "acct-1",
                    bot = "default",
                    slot = localSlot,
                    sessionLocalSlot = localSlot,
                    draftText = "follow-up",
                    selection = TextRange(2, 6),
                    readingPosition = null,
                    readingPositionChanged = false,
                )
            assertEquals(true to false, applyPhoneStartupHandoff(unchanged, "acct-1", session, isComposer = false, { true }, { false }))
            assertEquals(TextRange(2, 6), session.composerEditor.selection)
            assertEquals(initialPos, session.readingPosition)

            val moved = unchanged.copy(readingPosition = scrolledPos, readingPositionChanged = true)
            assertEquals(true to true, applyPhoneStartupHandoff(moved, "acct-1", session, isComposer = false, { true }, { false }))
            assertEquals(scrolledPos, session.readingPosition)

            // Scrolling all the way to the bottom clears readingPosition so ChatScreen follows latest.
            val atBottom = unchanged.copy(readingPosition = null, readingPositionChanged = true)
            assertEquals(true to true, applyPhoneStartupHandoff(atBottom, "acct-1", session, isComposer = false, { true }, { false }))
            assertNull(session.readingPosition)

            // View-only existing session allows reading handoff but blocks draft selection edits.
            session.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel)
            val viewOnlyMoved = moved.copy(selection = TextRange(0, 1))
            assertEquals(false to true, applyPhoneStartupHandoff(viewOnlyMoved, "acct-1", session, isComposer = false, { true }, { false }))
            assertEquals(scrolledPos, session.readingPosition)
            assertEquals(TextRange(2, 6), session.composerEditor.selection)

            // Placeholder or stale sessions reject reading handoff.
            session.stale = true
            assertEquals(false to false, applyPhoneStartupHandoff(atBottom, "acct-1", session, isComposer = false, { true }, { false }))
            assertEquals(scrolledPos, session.readingPosition)

            // A handoff captured before quarantine cannot reset the reading position or the cursor.
            session.stale = false
            session.forkQuarantined = true
            session.writePolicy = SessionWritePolicy.Writable
            val staleEdit = atBottom.copy(selection = TextRange(0, 1))
            assertEquals(false to false, applyPhoneStartupHandoff(staleEdit, "acct-1", session, isComposer = false, { true }, { false }))
            assertEquals(scrolledPos, session.readingPosition)
            assertEquals(TextRange(2, 6), session.composerEditor.selection)
        }

        @Test
        fun startupKeepsTheQuarantinedSlotButNeverReadsHistoryFromAnotherBranch() {
            val original =
                SavedSession(
                    sid = "parent",
                    historySid = "child",
                    confirmedSid = "sibling",
                    botProfile = "default",
                    sourceChannel = "gateway",
                    forkQuarantined = true,
                )
            val row = requireNotNull(decodeSavedSession(encodeSavedSession(original)))
            assertFalse(row.sourceUnverified)

            fun resume(
                item: SavedSession,
                denied: String? = null,
            ) = phoneResumeDestination(
                allowedBots = setOf("default"),
                initialBot = null,
                editor = null,
                room = null,
                current = item.localSlot,
                sessions = listOf(item),
                directoryDenied = { false },
                physicalDenied = { it == denied },
            )

            val actual = requireNotNull(resume(row))
            assertEquals(original.localSlot, actual.slot)
            assertFalse(actual.editable)
            assertNull(actual.historyKey)
            for (id in listOf("parent", "child", "sibling")) {
                assertNull(resume(row, profileSessionKey("default", id)))
            }
            val ordinary = row.copy(forkQuarantined = false)
            assertTrue(requireNotNull(resume(ordinary)).editable)
            val archived = requireNotNull(resume(ordinary.copy(archived = true)))
            assertFalse(archived.editable)
            assertEquals(profileSessionKey("default", "child"), archived.historyKey)
        }

        @Test
        fun coldStartupMergeRetainsQuarantineOnEitherSideAndOnlyForTheMatchingSlot() {
            val row = SavedSession("same", botProfile = "default", sourceChannel = "gateway")
            val otherBot = row.copy(botProfile = "second")
            val archive = row.copy(localArchive = true)
            for (heldOnDisk in listOf(true, false)) {
                val disk = row.copy(title = "disk", forkQuarantined = heldOnDisk)
                val memory = row.copy(title = "active", forkQuarantined = !heldOnDisk)
                val merged = unionSessionLists(listOf(disk, otherBot), listOf(memory, archive))
                assertEquals(3, merged.size)
                assertEquals(memory.copy(forkQuarantined = true), merged.single { it.localSlot == row.localSlot })
                assertEquals(archive, merged.single { it.localSlot == archive.localSlot })
                assertEquals(otherBot, merged.single { it.localSlot == otherBot.localSlot })
            }
        }

        @Test
        fun anUnmovedSlotCannotTransferTextOrReceiptsAcrossKnownOwners() {
            val receipt = NativeCheckpoint("d".repeat(32), 2L, "adm-b", maybeAccepted = true)
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()

            fun reopen(rows: List<SavedSession>): List<SavedSession> {
                val raw = rows.joinToString(prefix = "[", postfix = "]") { encodeSavedSession(it).toString() }
                prefs.edit().putString(KEY_SESSIONS, raw).apply()
                val result = readSavedSessionIndex(prefs).entries
                assertEquals(raw, prefs.getString(KEY_SESSIONS, null))
                return result
            }
            for (slot in listOf("new", "pending:shared")) {
                val a =
                    SavedSession(
                        "a",
                        botProfile = "alpha",
                        sourceChannel = "gateway",
                        createKey = "input-a",
                        pendingText = "alpha only",
                        unmovedDraftSlot = slot,
                        unmovedDraftSource = "shared".takeIf { slot.startsWith("pending:") },
                    )
                val b = a.copy(sid = "b", botProfile = "beta", createKey = "input-b", pendingText = null, nativePending = receipt)
                for (other in listOf(b, b.copy(botProfile = "alpha"), b.copy(sid = "a"))) {
                    fun verify(rows: List<SavedSession>) {
                        assertEquals(2, rows.size)
                        assertEquals(2, rows.map { it.localSlot }.distinct().size)
                        val original = rows.single { it.sid == "a" && it.botProfile == "alpha" }
                        val held = rows.single { it.sid == other.sid && it.botProfile == other.botProfile }
                        assertEquals("input-a", original.createKey)
                        assertEquals("alpha only", original.pendingText)
                        assertNull(original.nativePending)
                        assertEquals("input-b", held.createKey)
                        assertNull(held.pendingText)
                        assertEquals(receipt, held.nativePending)
                    }
                    for (rows in listOf(listOf(a, other), listOf(other, a))) {
                        verify(reopen(rows))
                        verify(reopen(reopen(rows)))
                        verify(reopen(unionSessionLists(rows, emptyList())))
                        verify(reopen(unionSessionLists(emptyList(), rows)))
                        verify(reopen(unionSessionLists(rows.take(1), rows.drop(1))))
                    }
                }
            }
        }

        @Test
        fun twoDifferentTaskReceiptsOnTheSameOwnerNeverProduceAHybrid() {
            val older = NativeCheckpoint("c".repeat(32), 1L, "adm-older", maybeAccepted = true)
            val newer = NativeCheckpoint("d".repeat(32), 2L, "adm-newer", maybeAccepted = true)
            val observed = SavedSession("one", botProfile = "alpha", sourceChannel = "gateway", observedNative = older)
            val submitted = observed.copy(observedNative = null, nativePending = newer, createKey = "send", pendingText = "sent")
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            for (rows in listOf(listOf(observed, submitted), listOf(submitted, observed))) {
                val merged = unionSessionLists(rows, emptyList())
                assertEquals(2, merged.size)
                for (row in merged) {
                    if (row.nativePending == newer) {
                        assertNull(row.observedNative)
                        assertEquals("send", row.createKey)
                        assertEquals("sent", row.pendingText)
                    } else {
                        assertEquals(older, row.observedNative)
                        assertNull(row.nativePending)
                        assertNull(row.createKey)
                        assertNull(row.pendingText)
                    }
                }
                val edit = prefs.edit()
                writeSavedSessionIndex(edit, merged, SavedSessionIndexSnapshot(emptyList(), SavedSessionSource.NONE, false, false))
                assertTrue(edit.commit())
                val reopened = readSavedSessionIndex(prefs).entries
                assertEquals(2, reopened.size)
                assertEquals(merged, reopened)
            }
            // H2 (R36): cross-side cold-start union preserves desktopUnconfirmed and directoryLegacy from disk.
            val diskHeld =
                SavedSession(
                    "held-h2",
                    botProfile = "alpha",
                    sourceChannel = "gateway",
                    desktopUnconfirmed = true,
                    directoryLegacy = true,
                )
            val plainMem = SavedSession("held-h2", botProfile = "alpha", sourceChannel = "gateway")
            val plainUnion = unionSessionLists(listOf(diskHeld), listOf(plainMem)).single()
            assertTrue(plainUnion.desktopUnconfirmed && plainUnion.directoryLegacy)
            val archConflictUnion =
                unionSessionLists(
                    listOf(
                        diskHeld.copy(
                            localArchive = true,
                            unmovedDraftSlot = "pending:held-h2",
                            unmovedDraftSource = "held-h2",
                        ),
                    ),
                    listOf(
                        plainMem.copy(
                            nativePending = newer,
                            unmovedDraftSlot = "pending:held-h2",
                            unmovedDraftSource = "held-h2",
                        ),
                    ),
                ).single()
            assertTrue(archConflictUnion.desktopUnconfirmed && archConflictUnion.directoryLegacy)
            assertFalse(archConflictUnion.localArchive)
            assertEquals(newer, archConflictUnion.nativePending)
        }

        @Test
        fun duplicateV2RowsRetainRestrictionsAndTheLiveReceiptBeforeRestoreReadsThem() {
            val plain = SavedSession("shared", botProfile = "alpha", sourceChannel = "gateway")
            val other = plain.copy(botProfile = "beta")
            val held = plain.copy(sourceChannel = "telegram", archived = true, forkQuarantined = true, legacyUnattachable = true)
            val receipt = NativeCheckpoint("e".repeat(32), 1L, "adm-1", maybeAccepted = true)
            val pending = plain.copy(createKey = "input", pendingText = "retain this", nativePending = receipt)
            val orders = listOf(listOf(plain, held, pending), listOf(pending, plain, held), listOf(held, pending, plain))
            for (rows in orders + orders.map { it.reversed() }) {
                val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
                val raw = (rows + other).joinToString(prefix = "[", postfix = "]") { encodeSavedSession(it).toString() }
                prefs.edit().putString(KEY_SESSIONS, raw).apply()
                val index = readSavedSessionIndex(prefs)
                assertEquals(raw, prefs.getString(KEY_SESSIONS, null))
                assertEquals(listOf(plain.localSlot, other.localSlot), index.entries.map { it.localSlot })
                val merged = index.entries.first()
                assertEquals("telegram", merged.sourceChannel)
                assertTrue(merged.archived && merged.forkQuarantined && merged.legacyUnattachable)
                assertEquals(receipt, merged.nativePending)
                assertEquals("input", merged.createKey)
                assertEquals("retain this", merged.pendingText)
                assertEquals(other, index.entries.last())
                val edit = prefs.edit()
                writeSavedSessionIndex(edit, index.entries, index)
                edit.apply()
                assertEquals(index.entries, readSavedSessionIndex(prefs).entries)
            }
        }

        @Test
        fun coldStartupMergePreservesRestrictiveFieldsAndExternalOrUnknownSources() {
            val writableMem = SavedSession("s1", botProfile = "alpha", sourceChannel = "gateway")
            val restrictiveDisk =
                SavedSession(
                    sid = "s1",
                    botProfile = "alpha",
                    sourceChannel = "telegram",
                    archived = true,
                    legacyUnattachable = true,
                    forkQuarantined = true,
                )
            val merged = unionSessionLists(listOf(restrictiveDisk), listOf(writableMem)).single()
            assertEquals("telegram", merged.sourceChannel)
            assertTrue(merged.archived)
            assertTrue(merged.legacyUnattachable)
            assertTrue(merged.forkQuarantined)
            assertFalse(merged.sourceUnverified)

            fun reopen(row: SavedSession) = requireNotNull(decodeSavedSession(encodeSavedSession(row)))
            val normal = SavedSession("la", botProfile = "alpha", sourceChannel = "gateway")
            val archived = normal.copy(localArchive = true)
            val separate = unionSessionLists(listOf(reopen(archived)), listOf(reopen(normal)))
            assertEquals(2, separate.size)
            assertEquals(setOf(archived.localSlot, normal.localSlot), separate.map { it.localSlot }.toSet())

            val slot = "pending:la"
            val held = reopen(archived.copy(unmovedDraftSlot = slot, unmovedDraftSource = "la"))
            val active = reopen(normal.copy(unmovedDraftSlot = slot, unmovedDraftSource = "la"))
            assertEquals(slot, held.localSlot)
            assertEquals(slot, active.localSlot)
            for ((disk, memory) in listOf(held to active, active to held)) {
                val archiveMerged = reopen(unionSessionLists(listOf(disk), listOf(memory)).single())
                assertTrue(archiveMerged.localArchive)
                assertEquals(slot, archiveMerged.localSlot)
                assertEquals("la", archiveMerged.unmovedDraftSource)
            }

            val received = NativeCheckpoint("e".repeat(32), 1L, "adm-1", maybeAccepted = true)
            val admitted = active.copy(createKey = "la", pendingText = "keep this input", nativePending = received)
            val watching = active.copy(observedNative = received)
            val first = active.copy(firstPhoneInput = FirstPhoneInput.created("test", "alpha", "la", "la"))
            for (work in listOf(admitted, watching, first)) {
                assertEquals(work, reopen(work))
                for ((disk, memory) in listOf(held to work, work to held)) {
                    val plan = persistPlan(restored = false, diskHasEntries = true, disk = listOf(disk), memory = listOf(memory))
                    val restored = reopen(requireNotNull(plan).single())
                    assertEquals(slot, restored.localSlot)
                    assertFalse(restored.localArchive)
                    assertTrue(restored.sourceUnverified)
                    assertEquals(work.createKey, restored.createKey)
                    assertEquals(work.pendingText, restored.pendingText)
                    assertEquals(work.nativePending, restored.nativePending)
                    assertEquals(work.observedNative, restored.observedNative)
                    assertEquals(work.firstPhoneInput, restored.firstPhoneInput)
                }
                // A plain in-memory completion must still supersede an old in-flight row.
                assertEquals(active, reopen(unionSessionLists(listOf(work), listOf(active)).single()))
                // M2: intra-side collapse preserves live checkpoints regardless of order.
                for (rows in listOf(listOf(work, active), listOf(active, work))) {
                    val diskSame = unionSessionLists(rows, emptyList()).single()
                    val memSame = unionSessionLists(emptyList(), rows).single()
                    assertEquals(work.nativePending, diskSame.nativePending)
                    assertEquals(work.observedNative, diskSame.observedNative)
                    assertEquals(work.firstPhoneInput, diskSame.firstPhoneInput)
                    assertEquals(work.nativePending, memSame.nativePending)
                    assertEquals(work.observedNative, memSame.observedNative)
                    assertEquals(work.firstPhoneInput, memSame.firstPhoneInput)
                }
            }
            // M2/L5: colliding distinct external channels pick lexicographically smallest deterministically.
            val extTg = SavedSession("ext-tie", botProfile = "alpha", sourceChannel = "telegram", unmovedDraftSlot = "pending:ext-tie")
            val extDc = extTg.copy(sourceChannel = "discord")
            assertEquals("discord", unionSessionLists(listOf(extTg), listOf(extDc)).single().sourceChannel)
            assertEquals("discord", unionSessionLists(listOf(extDc), listOf(extTg)).single().sourceChannel)
            assertEquals("discord", unionSessionLists(listOf(extTg, extDc), emptyList()).single().sourceChannel)
            assertEquals("discord", unionSessionLists(listOf(extDc, extTg), emptyList()).single().sourceChannel)

            val unknownMerged =
                unionSessionLists(
                    listOf(SavedSession("u1", botProfile = "alpha", sourceChannel = "", sourceUnverified = false)),
                    listOf(SavedSession("u1", botProfile = "alpha", sourceChannel = "gateway", sourceUnverified = false)),
                ).single()
            assertTrue(unknownMerged.sourceUnverified)
            assertNull(unknownMerged.sourceChannel)

            // M4: duplicate localSlot rows within disk or within memory fold restrictively instead of dropping either row.
            val dupGw = SavedSession("dup", botProfile = "alpha", sourceChannel = "gateway", unmovedDraftSlot = "pending:dup")
            val dupRestricted =
                SavedSession(
                    sid = "dup",
                    botProfile = "alpha",
                    sourceChannel = "telegram",
                    archived = true,
                    forkQuarantined = true,
                    unmovedDraftSlot = "pending:dup",
                )
            for (rows in listOf(listOf(dupGw, dupRestricted), listOf(dupRestricted, dupGw))) {
                val diskFolded = unionSessionLists(rows, emptyList()).single()
                assertEquals("telegram", diskFolded.sourceChannel)
                assertTrue(diskFolded.archived && diskFolded.forkQuarantined)
                val memFolded = unionSessionLists(emptyList(), rows).single()
                assertEquals("telegram", memFolded.sourceChannel)
                assertTrue(memFolded.archived && memFolded.forkQuarantined)
            }

            val unverifiedMerged =
                unionSessionLists(
                    listOf(SavedSession("v1", botProfile = "alpha", sourceChannel = "gateway", sourceUnverified = true)),
                    listOf(SavedSession("v1", botProfile = "alpha", sourceChannel = "gateway", sourceUnverified = false)),
                ).single()
            assertTrue(unverifiedMerged.sourceUnverified)

            val missingBotDisk =
                reopen(SavedSession("mb", unmovedDraftSlot = "pending:mb", unmovedDraftSource = "mb", sourceChannel = "gateway"))
            val presentBotMem = reopen(missingBotDisk.copy(botProfile = "alpha"))
            val missingBotMerged = reopen(unionSessionLists(listOf(missingBotDisk), listOf(presentBotMem)).single())
            assertEquals("pending:mb", missingBotMerged.localSlot)
            assertNull(missingBotMerged.botProfile)
        }

        @Test
        fun phoneResumeDestinationDelegatesToReadyStateOnly() {
            val editor = newComposerSlot("default")
            val ok =
                phoneResumeDestination(
                    allowedBots = setOf("default"),
                    initialBot = null,
                    editor = editor,
                    room = null,
                    current = null,
                    sessions = emptyList(),
                    directoryDenied = { false },
                    physicalDenied = { false },
                )
            assertNotNull(ok)
            assertEquals("default", ok?.bot)
            assertEquals(editor, ok?.slot)
            assertTrue(ok?.editable == true)

            val denied =
                phoneResumeDestination(
                    allowedBots = setOf("default"),
                    initialBot = null,
                    editor = editor,
                    room = null,
                    current = null,
                    sessions = emptyList(),
                    directoryDenied = { true },
                    physicalDenied = { false },
                )
            assertNull(denied)
            assertFalse(ok?.editable == false)
        }

        @Test
        fun previewHeaderAndStatusKeepSingleIdentityAndSingleUnavailableLine() {
            val freshWithModel = phoneStartupPreviewHeader(null, "default", "sample")
            assertEquals("新对话", freshWithModel.title)
            assertEquals("default · sample", freshWithModel.subtitle)
            assertEquals(1, "${freshWithModel.title} ${freshWithModel.subtitle}".split("default").size - 1)

            val freshNoModel = phoneStartupPreviewHeader(null, "default", null)
            assertEquals("新对话", freshNoModel.title)
            assertEquals("default · 本机", freshNoModel.subtitle)

            val existing = phoneStartupPreviewHeader("ReadOnlyThread", "default", "sample")
            assertEquals("ReadOnlyThread", existing.title)
            assertEquals("default · sample", existing.subtitle)

            val sameAsBot = phoneStartupPreviewHeader("default", "default", "sample")
            assertEquals("default", sameAsBot.title)
            assertEquals("sample", sameAsBot.subtitle)
            assertEquals(1, "${sameAsBot.title} ${sameAsBot.subtitle}".split("default").size - 1)

            val sameAsBotNoModel = phoneStartupPreviewHeader("default", "default", null)
            assertEquals("default", sameAsBotNoModel.title)
            assertEquals("本机", sameAsBotNoModel.subtitle)

            val waiting = phoneStartupPreviewStatus(readyForChat = false)
            assertTrue(waiting.contains("暂不可发送"))
            assertEquals(1, waiting.split("暂不可发送").size - 1)
            val ready = phoneStartupPreviewStatus(readyForChat = true)
            assertEquals("草稿已保存", ready)
            assertFalse(ready.contains("暂不可发送"))
        }

        @Test
        fun editingGateHoldsOnForegroundFocusWithoutTypingAndReleasesOnDismissOrBackground() {
            // Untouched preview never blocks automatic entry, even with a physical keyboard attached.
            assertFalse(
                isPhoneStartupPreviewEditing(
                    editable = true,
                    foreground = true,
                    editorFocused = false,
                    imeVisible = false,
                    imeObservedWhileFocused = false,
                    hasPhysicalKeyboard = true,
                    composing = false,
                ),
            )
            // Tapping the editor (even on an empty draft before the IME animation completes) holds handoff.
            assertTrue(
                isPhoneStartupPreviewEditing(
                    editable = true,
                    foreground = true,
                    editorFocused = true,
                    imeVisible = false,
                    imeObservedWhileFocused = false,
                    hasPhysicalKeyboard = false,
                    composing = false,
                ),
            )
            // While IME is visible, handoff stays held.
            assertTrue(
                isPhoneStartupPreviewEditing(
                    editable = true,
                    foreground = true,
                    editorFocused = true,
                    imeVisible = true,
                    imeObservedWhileFocused = true,
                    hasPhysicalKeyboard = false,
                    composing = false,
                ),
            )
            // Deliberately dismissing an opened soft keyboard releases handoff on touch-only phones.
            assertFalse(
                isPhoneStartupPreviewEditing(
                    editable = true,
                    foreground = true,
                    editorFocused = true,
                    imeVisible = false,
                    imeObservedWhileFocused = true,
                    hasPhysicalKeyboard = false,
                    composing = false,
                ),
            )
            // Physical keyboard or active IME composition keeps handoff held while focused in foreground.
            assertTrue(
                isPhoneStartupPreviewEditing(
                    editable = true,
                    foreground = true,
                    editorFocused = true,
                    imeVisible = false,
                    imeObservedWhileFocused = true,
                    hasPhysicalKeyboard = true,
                    composing = false,
                ),
            )
            assertTrue(
                isPhoneStartupPreviewEditing(
                    editable = true,
                    foreground = true,
                    editorFocused = true,
                    imeVisible = false,
                    imeObservedWhileFocused = true,
                    hasPhysicalKeyboard = false,
                    composing = true,
                ),
            )
            // Backgrounding or non-editable sessions never treat focus as active editing.
            assertFalse(
                isPhoneStartupPreviewEditing(
                    editable = true,
                    foreground = false,
                    editorFocused = true,
                    imeVisible = true,
                    imeObservedWhileFocused = true,
                    hasPhysicalKeyboard = true,
                    composing = true,
                ),
            )
            assertFalse(
                isPhoneStartupPreviewEditing(
                    editable = false,
                    foreground = true,
                    editorFocused = true,
                    imeVisible = true,
                    imeObservedWhileFocused = false,
                    hasPhysicalKeyboard = true,
                    composing = false,
                ),
            )
        }
    }
}
