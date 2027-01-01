package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardReentryTest {
    // Numbers identify dispatch objects. They carry no text or ordering information.
    private class Fixture(
        edits: KeyboardEditWitness? = null,
        samePress: (Int, Int) -> Boolean = { _, _ -> true },
    ) {
        var active = true
        var unchanged = true
        val deadlines = mutableListOf<() -> Unit>()
        val posted = mutableListOf<() -> Unit>()
        val delivered = mutableListOf<Int>()
        val fence: KeyboardReentry<Int, Int> =
            KeyboardReentry(
                onNoEcho = { deadlines += it },
                afterDispatch = { posted += it },
                deliver = ::redispatch,
                edits = edits,
                samePress = samePress,
            )

        fun before(
            id: Int,
            visible: Boolean = false,
            down: Boolean = true,
        ) {
            fence.before(id, down, visible, { active }, { unchanged })
        }

        fun after(
            id: Int,
            down: Boolean = true,
        ) {
            if (!fence.after(id, down) { id }) delivered += id
        }

        fun settle() {
            posted.toList().forEach { it() }
            deadlines.toList().forEach { it() }
        }

        private fun redispatch(id: Int) {
            // Re-entering a public View dispatcher must not consume or duplicate our own copy.
            assertFalse(fence.after(id, true) { error("Recursive copy") })
            delivered += id
        }
    }

    @Test fun onlyAnOvertakingOriginalWaitsForTheImeReentry() {
        val x = Fixture()
        x.fence.shown()
        x.before(91)
        x.before(7)
        x.after(7)
        x.before(8, down = false)
        x.after(8, down = false)
        assertTrue(x.delivered.isEmpty())
        x.after(53) // IME's independent copy of the opening event
        assertEquals(listOf(53), x.delivered)
        x.before(4, visible = true)
        x.after(4)
        x.settle()
        assertEquals(listOf(53, 7, 8, 4), x.delivered)
        assertEquals(2, x.deadlines.size)
    }

    @Test fun aSecondImeCopyAndItsUpCannotJumpAheadOfTheBufferedOriginal() {
        for (timeoutFirst in listOf(false, true)) {
            val x = Fixture()
            x.fence.shown()
            x.before(91)
            x.before(7)
            x.after(7)
            x.after(53)
            x.before(4, visible = true)
            x.after(40)
            x.before(5, visible = true, down = false)
            x.after(50, down = false)
            x.after(51, down = false)
            assertEquals(listOf(53), x.delivered)
            assertEquals(1, x.posted.size)
            if (timeoutFirst) x.deadlines.last()()
            x.settle()
            assertEquals(listOf(53, 7, 40, 50, 51), x.delivered)
        }
    }

    @Test fun anIndependentUpCannotOvertakeItsPendingDownOrClaimTheFirstEcho() {
        val x = Fixture()
        x.fence.shown()
        x.before(91)
        x.before(7)
        x.after(7)
        x.before(8, down = false)
        x.after(80, down = false)
        assertTrue(x.delivered.isEmpty())
        x.after(53)
        x.settle()
        assertEquals(listOf(53, 7, 80), x.delivered)
    }

    @Test fun workPostedBeforeTheCrossingAndUnrelatedUpsCannotReleaseTheWaitingKeys() {
        // The IME has sent its copy, but its post-IME dispatch can miss several frames.
        val x = Fixture()
        x.fence.shown()
        x.before(91)
        val staleExpiry = x.deadlines.single()
        x.before(7)
        x.after(7)
        x.before(4)
        x.after(4)
        x.before(11)
        x.after(71, down = false)
        staleExpiry()
        assertTrue(x.posted.isEmpty())
        assertTrue(x.delivered.isEmpty())
        x.fence.shown()
        x.after(11)
        assertTrue(x.delivered.isEmpty())
        assertEquals(2, x.deadlines.size)
        x.after(53)
        assertEquals(listOf(53), x.delivered)
        x.posted.single()()
        assertEquals(listOf(53, 7, 4, 71, 11), x.delivered)
        x.settle()
        assertEquals(listOf(53, 7, 4, 71, 11), x.delivered)
    }

    @Test fun unrelatedForwardedCopyBeforeTheFirstEchoAlsoStaysInOrder() {
        val x = Fixture { original, copy -> original == 91 && copy == 53 }
        x.fence.shown()
        x.before(91)
        x.before(7)
        x.after(7)
        x.before(4)
        x.after(40)
        assertTrue(x.delivered.isEmpty())
        x.after(53)
        x.posted.single()()
        assertEquals(listOf(53, 7, 40), x.delivered)
    }

    @Test fun expiryDoesNotHoldALaterKeyOrReplayAConsumedDown() {
        val x = Fixture()
        x.fence.shown()
        x.before(10)
        val expired = x.deadlines.single()
        expired()
        x.before(20)
        x.after(20)
        assertEquals(listOf(20), x.delivered)

        x.fence.shown()
        x.before(31)
        x.before(41)
        x.after(41)
        x.before(51)
        x.after(51)
        expired()
        assertEquals(listOf(20), x.delivered)
        x.deadlines.last()()
        assertEquals(listOf(20, 41, 51), x.delivered)
        x.settle()
        assertEquals(listOf(20, 41, 51), x.delivered)
    }

    @Test fun aNewSelectionOrReplacementCancelsOnlyOldBufferedEvents() {
        for (echo in listOf(false, true)) {
            for (replacementKey in listOf(false, true)) {
                val x = Fixture()
                x.fence.shown()
                x.before(91)
                x.before(7)
                x.after(7)
                if (echo) x.after(53)
                x.unchanged = false
                if (replacementKey) {
                    x.before(4)
                    x.after(40)
                }
                x.settle()
                assertEquals(listOfNotNull(53.takeIf { echo }, 40.takeIf { replacementKey }), x.delivered)
            }
        }
    }

    @Test fun eachVisiblePeriodArmsOneHiddenBurstInTheSameFocusOnly() {
        val state = SessionState("focused")
        val x = Fixture(state.keyboardEdits)
        repeat(3) {
            x.fence.shown()
            x.fence.shown()
            x.before(12, visible = true)
            x.after(12)
            assertTrue(x.fence.visibleInFocus)
            assertFalse(state.keyboardEdits.awaitingInput)
            x.before(91)
            assertTrue(state.keyboardEdits.awaitingInput)
            assertFalse(x.fence.visibleInFocus)
            x.before(7)
            x.after(7)
            x.after(53)
            x.settle()
            x.before(5)
            assertFalse(state.keyboardEdits.awaitingInput)
            x.after(5)
            assertEquals(listOf(12, 53, 7, 5), x.delivered)
            x.delivered.clear()
        }
        x.fence.shown()
        x.fence.detach()
        x.before(91)
        assertFalse(x.fence.visibleInFocus)
        assertFalse(state.keyboardEdits.awaitingInput)
    }

    @Test fun aLoneOpeningDownCannotExposeTheOldDraftToSendOrLockItAfterExpiry() {
        for (reply in listOf("original", "copy", "consumed", "cancelled")) {
            val state = SessionState("current").apply { input = "已有文字" }
            val x = Fixture(state.keyboardEdits)
            x.fence.shown()
            x.before(91)
            assertTrue(state.keyboardEdits.awaitingInput)
            assertEquals("已有文字", state.input)
            when (reply) {
                "original" -> x.after(91)
                "copy" -> x.after(53)
                "consumed" -> x.deadlines.single()()
                "cancelled" -> x.fence.detach()
            }
            assertFalse(state.keyboardEdits.awaitingInput)
            x.settle()
            assertFalse(state.keyboardEdits.awaitingInput)
            assertEquals(if (reply == "original" || reply == "copy") 1 else 0, x.delivered.size)
        }
    }

    @Test fun anUnrelatedChordDoesNotReleaseACharacterBeforeItsDelayedFirstEcho() {
        val state = SessionState("editor").apply { input = "原稿" }
        val x = Fixture(state.keyboardEdits)
        x.fence.shown()
        x.before(91)
        x.before(7)
        x.after(7)
        assertTrue(state.keyboardEdits.awaitingInput)
        assertTrue(x.delivered.isEmpty())
        x.after(53)
        assertEquals(listOf(53), x.delivered)
        assertTrue(state.keyboardEdits.awaitingInput)
        x.settle()
        assertEquals(listOf(53, 7), x.delivered)
        assertFalse(state.keyboardEdits.awaitingInput)
    }

    @Test fun aModelSearchClearOrDirectFieldReplacementInvalidatesTheCapture() {
        val state = SessionState("fixture").apply { input = "上次输入" }
        val edits = state.keyboardEdits
        edits.begin()
        assertTrue(edits.matches())
        state.composerEditor.edit { replace(0, length, "") }
        assertFalse(edits.matches())
        state.input = "原稿"
        edits.begin()
        state.composerEditor.edit {
            selection =
                androidx.compose.ui.text
                    .TextRange(0)
        }
        assertFalse(edits.matches())
        edits.begin()
        state.input = "另一份"
        state.input = "原稿"
        state.composerEditor.edit {
            selection =
                androidx.compose.ui.text
                    .TextRange(0)
        }
        assertFalse(edits.matches())
        val store = ComposerDraftStore(SectionGhFakeSharedPreferences())
        state.bindDraft(store, "draft")
        edits.begin()
        state.reloadDraftFromStore()
        assertFalse(edits.matches())
        edits.begin()
        state.detachDraft()
        assertFalse(edits.matches())
    }

    @Test fun aConsumedFirstKeyIsNeverRecreatedEvenWithoutAnEcho() {
        val x = Fixture()
        x.fence.shown()
        x.before(14)
        x.before(15)
        x.after(15)
        x.settle()
        x.settle()
        assertEquals(listOf(15), x.delivered)
        x.after(55)
        assertEquals(listOf(15, 55), x.delivered)
    }

    @Test fun activeImeNormalDeliveryAndCompositionRemainImmediate() {
        for (mode in listOf("hardware", "open", "composition", "normal", "early-echo")) {
            val x = Fixture()
            if (mode != "hardware") x.fence.shown()
            x.before(1, visible = mode == "open")
            x.before(2, visible = mode == "open")
            if (mode == "normal") x.after(1)
            if (mode == "early-echo") x.after(41)
            if (mode == "composition") x.unchanged = false
            x.after(2)
            assertEquals(2, x.delivered.last())
            assertTrue(x.posted.isEmpty())
            // The optional expiry for a lone down must never dispatch it again.
            val before = x.delivered.toList()
            x.settle()
            assertEquals(before, x.delivered)
        }
    }

    @Test fun noDuplicateOrWrongTargetWhenFocusGrantOrLifecycleChanges() {
        for (change in listOf("detach", "grant", "shortcut")) {
            val state = SessionState("synthetic").apply { input = "原稿" }
            val x = Fixture(state.keyboardEdits)
            x.fence.shown()
            x.before(100)
            x.before(101)
            x.after(101)
            when (change) {
                "detach" -> x.fence.detach()
                "grant" -> x.active = false
                "shortcut" -> {
                    // Ctrl/Shift and a send attempt are not delivery events.
                    assertTrue(state.keyboardEdits.awaitingInput)
                    assertTrue(x.delivered.isEmpty())
                    x.after(53)
                    assertTrue(state.keyboardEdits.awaitingInput)
                    assertEquals(listOf(53), x.delivered)
                }
            }
            x.settle()
            if (change == "shortcut") assertEquals(listOf(53, 101), x.delivered) else assertTrue(x.delivered.isEmpty())
            assertFalse(state.keyboardEdits.awaitingInput)
            x.active = true
            x.before(102)
            x.after(102)
            x.settle()
            assertEquals(102, x.delivered.last())
            assertEquals(1, x.delivered.count { it == 102 })
        }
    }

    @Test fun inlineRewriteKeyboardGuardTracksEditorWithoutMutatingOriginal() {
        val draft =
            InlineRewrite(
                original = "orig",
                message = ChatMsg("user", listOf(Part.Text("orig")), serverId = 1L),
            )
        assertTrue(draft.keyboardEdits.editor === draft.editor)
        val x = Fixture(draft.keyboardEdits)
        x.fence.shown()
        x.before(200)
        x.before(201)
        x.after(201)
        assertTrue(draft.keyboardEdits.awaitingInput)
        assertTrue(x.delivered.isEmpty())
        x.after(253)
        assertEquals(listOf(253), x.delivered)
        x.settle()
        assertEquals(listOf(253, 201), x.delivered)
        assertFalse(draft.keyboardEdits.awaitingInput)
        assertEquals("orig", draft.original)
        assertEquals("orig", draft.editor.text.toString())

        x.fence.shown()
        x.before(202)
        x.before(203)
        x.after(203)
        assertTrue(draft.keyboardEdits.awaitingInput)
        assertEquals(listOf(253, 201), x.delivered)
        draft.submitting = true
        x.active = !draft.submitting
        x.settle()
        assertEquals(listOf(253, 201), x.delivered)
        assertFalse(draft.keyboardEdits.awaitingInput)
    }

    @Test fun inlineRewriteActionsSampleLiveEditorTextAndBlockChangedRewind() {
        val draft =
            InlineRewrite(
                original = "orig",
                message = ChatMsg("user", listOf(Part.Text("orig")), serverId = 1L),
                rewind = true,
            )
        // Simulate late IME commit landed in editor before recomposition updated any stale snapshot.
        draft.editor.edit { replace(0, length, "orig!") }
        val sent = mutableListOf<String>()
        val branched = mutableListOf<String>()
        var blocked = 0

        // Unsettled crossing blocks send and branch without mutating draft.
        draft.keyboardEdits.begin()
        assertFalse(
            draft.submitLiveText(
                valid = true,
                submit = {
                    sent += it
                    true
                },
                onBlocked = { blocked++ },
            ),
        )
        assertFalse(draft.branchLiveText(valid = true, branch = { branched += it }, onBlocked = { blocked++ }))
        assertEquals(2, blocked)
        assertTrue(sent.isEmpty())
        assertTrue(branched.isEmpty())
        draft.keyboardEdits.invalidate()

        // Destructive rewind aborts and preserves draft if text changed after confirmation opened.
        assertFalse(
            draft.submitLiveText(
                valid = true,
                expected = "orig",
                submit = {
                    sent += it
                    true
                },
                onBlocked = { blocked++ },
            ),
        )
        assertEquals(3, blocked)
        assertTrue(sent.isEmpty())
        assertEquals("orig!", draft.editor.text.toString())

        // Blank editor never submits or branches.
        draft.editor.edit { replace(0, length, "   ") }
        assertFalse(
            draft.submitLiveText(
                valid = true,
                submit = {
                    sent += it
                    true
                },
            ),
        )
        assertFalse(draft.branchLiveText(valid = true, branch = { branched += it }))
        assertTrue(sent.isEmpty())
        assertTrue(branched.isEmpty())

        // Live non-blank text matches both send and branch cleanly.
        draft.editor.edit { replace(0, length, "orig!") }
        assertTrue(draft.branchLiveText(valid = true, branch = { branched += it }))
        assertEquals(listOf("orig!"), branched)
        assertTrue(
            draft.submitLiveText(
                valid = true,
                expected = "orig!",
                submit = {
                    sent += it
                    true
                },
            ),
        )
        assertEquals(listOf("orig!"), sent)
        assertFalse(draft.failed)
        assertEquals("orig", draft.original)
    }

    @Test
    fun inlineRewriteBlocksDisallowedCommandsOnlyForPrivateChatAndLeavesOtherTextUnaffected() {
        val privateDraft =
            InlineRewrite(
                original = "orig",
                message = ChatMsg("user", listOf(Part.Text("orig")), serverId = 1L),
                rewind = false,
            )
        val rewindDraft =
            InlineRewrite(
                original = "orig",
                message = ChatMsg("user", listOf(Part.Text("orig")), serverId = 2L),
                rewind = true,
            )
        val groupDraft =
            InlineRewrite(
                original = "orig",
                roomEvent =
                    HostedGroupEvent(
                        seq = 1L,
                        id = "evt-1",
                        memberId = "me",
                        author = "me",
                        text = "orig",
                        mine = true,
                        threadId = "t-1",
                        files = emptyList(),
                    ),
                rewind = false,
            )
        val sent = mutableListOf<String>()
        val commandNotices = mutableListOf<String>()
        val branched = mutableListOf<String>()

        // Private chat non-rewind and rewind block disallowed commands without mutating failed/submitting/draft.
        for (blocked in listOf("!你好", "  !你好", "/shell whoami", "/SUDO id")) {
            val expectedNotice = requireNotNull(blockedCommandNotice(blocked))
            privateDraft.editor.edit { replace(0, length, blocked) }
            assertFalse(
                privateDraft.submitLiveText(
                    valid = true,
                    submit = {
                        sent += it
                        true
                    },
                    onCommandBlocked = { commandNotices += it },
                ),
            )
            assertEquals(expectedNotice, commandNotices.last())
            assertEquals(blocked, privateDraft.editor.text.toString())
            assertFalse(privateDraft.failed)
            assertFalse(privateDraft.submitting)

            rewindDraft.editor.edit { replace(0, length, blocked) }
            assertFalse(
                rewindDraft.submitLiveText(
                    valid = true,
                    expected = blocked,
                    submit = {
                        sent += it
                        true
                    },
                    onCommandBlocked = { commandNotices += it },
                ),
            )
            assertEquals(expectedNotice, commandNotices.last())
            assertEquals(blocked, rewindDraft.editor.text.toString())
            assertFalse(rewindDraft.failed)
            assertFalse(rewindDraft.submitting)
        }
        assertTrue(sent.isEmpty())

        // Draft-only branch stays unaffected even if text starts with '!'.
        rewindDraft.editor.edit { replace(0, length, "!你好") }
        assertTrue(rewindDraft.branchLiveText(valid = true, branch = { branched += it }))
        assertEquals(listOf("!你好"), branched)

        // Fixing text lets private chat submit normally; paths and ordinary punctuation stay allowed.
        for (allowed in listOf("你好！", "! 提示", "!", "/usr/local/bin", "/docs/readme.md")) {
            privateDraft.editor.edit { replace(0, length, allowed) }
            assertTrue(
                "Expected allowed for: $allowed",
                privateDraft.submitLiveText(
                    valid = true,
                    submit = {
                        sent += it
                        true
                    },
                    onCommandBlocked = { commandNotices += it },
                ),
            )
            assertEquals(allowed, sent.last())
        }

        // Workgroup rewrite stays unaffected by private-chat command guard.
        for (groupText in listOf("!你好", "/shell ls")) {
            groupDraft.editor.edit { replace(0, length, groupText) }
            assertTrue(
                groupDraft.submitLiveText(
                    valid = true,
                    submit = {
                        sent += it
                        true
                    },
                    onCommandBlocked = { commandNotices += it },
                ),
            )
            assertEquals(groupText, sent.last())
        }
    }
}
