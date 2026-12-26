package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceWidgetTest {
    private val labels = linkedMapOf("one" to "一", "two" to "二", "three" to "三")

    private fun row(
        key: String,
        bot: String = "one",
        time: Long = 10L,
        reason: WidgetReason? = null,
        group: Boolean = false,
        archived: Boolean = false,
    ) = WidgetConversation(key, bot, time, 1, reason, group, archived)

    @Test
    fun emptyOrRevokedScopeShowsOnlyGenericLaunchers() {
        val rows = listOf(row("private", reason = WidgetReason.Approval))
        assertEquals(WorkspaceWidgetState(), workspaceWidgetState("", "one", labels, rows, false))
        assertEquals(WorkspaceWidgetState(), workspaceWidgetState("a", "one", emptyMap(), rows, false, 18))
        val empty = workspaceWidgetState("a", null, labels, emptyList(), false)
        assertTrue(empty.items.isEmpty())
        assertEquals(0, empty.unread)
        assertEquals(widgetToken("a", "one"), empty.newChat)
    }

    @Test
    fun preferredThenFrequentBotsOpenTheirLatestPrivateConversation() {
        val rows =
            listOf(
                row("recent", "two", 20),
                row("earlier", "two", 10),
                row("group", "two", 40, group = true),
                row("archived", "two", 60, archived = true),
                row("other", "one", 30),
            )
        val state = workspaceWidgetState("a", "three", labels, rows, false)
        assertEquals(listOf("三", "二"), state.bots.map { it.label })
        assertEquals(widgetToken("a", "three"), state.newChat)
        assertEquals(state.newChat, state.bots.first().token)
        assertEquals(widgetToken("a", "two", "recent"), state.bots.last().token)
    }

    @Test
    fun waitingBeatsNewerResultsAndResolvingItImmediatelyChangesTheShortcuts() {
        val action = row("urgent", time = 2, reason = WidgetReason.Approval)
        val question = row("question", time = 3, reason = WidgetReason.Input)
        val results =
            listOf(
                row("new", time = 8, reason = WidgetReason.Result),
                row("failed", time = 7, reason = WidgetReason.Failed),
                row("old", time = 6, reason = WidgetReason.Result),
            )
        val before = workspaceWidgetState("a", null, labels, results + question + action, false, 13)
        assertEquals(listOf(WidgetReason.Approval, WidgetReason.Input), before.items.map { it.reason })
        assertEquals(widgetToken("a", "one", "urgent"), before.items.first().token)
        assertEquals(13, before.unread)
        val after = workspaceWidgetState("a", null, labels, results, false)
        assertEquals(listOf(WidgetReason.Result, WidgetReason.Failed), after.items.map { it.reason })
        assertEquals(3, after.unread)
    }

    @Test
    fun minimalModeAndRevocationsCannotLeakHiddenRowsOrCounts() {
        val rows =
            listOf(
                row("room", group = true, reason = WidgetReason.Approval),
                row("expired", "retired", reason = WidgetReason.Approval),
                row("allowed", reason = WidgetReason.Result),
                row("allowed", reason = WidgetReason.Result),
            )
        val state = workspaceWidgetState("a", null, labels, rows, true, 12)
        assertEquals(1, state.unread)
        assertEquals(widgetToken("a", "one", "allowed"), state.items.single().token)
    }

    @Test
    fun tokensAreOpaqueAccountBoundAndNeverDependOnListPosition() {
        val key = widgetToken("account", "bot", "conversation")
        assertEquals(64, key.length)
        assertTrue(key.startsWith(widgetOwner("account")))
        assertFalse(key.contains("conversation"))
        assertNotEquals(widgetToken("other", "bot", "conversation"), key)
        assertNotEquals(widgetToken("account", "bot"), key)
        assertNotEquals(widgetToken("account", "b", "otconversation"), key)
        assertNotEquals(widgetToken("account", "different", "conversation"), key)
    }

    @Test
    fun syncingAndUnsentStatusesNeverYieldWidgetFailedReason() {
        val unreadResult = UnreadSnapshot(results = setOf("r1"))

        fun feedRow(
            status: MessageStatus,
            unread: UnreadSnapshot = UnreadSnapshot(),
        ) = MessageFeedRow(
            item =
                SessionSidebarItem(
                    key = "session:one:s",
                    title = "Chat",
                    status = null,
                    selected = false,
                    lastActiveAt = 10L,
                    onSelect = {},
                    profileName = "one",
                ),
            summary = MessageSummary("preview", 10L, unread.results.size, status, unreadItems = unread),
            shelf = null,
        )
        assertEquals(null, widgetReasonForRow(feedRow(MessageStatus.Unsent), emptySet(), emptySet()))
        assertEquals(WidgetReason.Result, widgetReasonForRow(feedRow(MessageStatus.Unsent, unreadResult), emptySet(), emptySet()))
        assertEquals(WidgetReason.Result, widgetReasonForRow(feedRow(MessageStatus.Syncing, unreadResult), emptySet(), emptySet()))
        assertEquals(WidgetReason.Result, widgetReasonForRow(feedRow(MessageStatus.Idle, unreadResult), emptySet(), emptySet()))
        assertEquals(WidgetReason.Failed, widgetReasonForRow(feedRow(MessageStatus.Failed, unreadResult), emptySet(), emptySet()))
        assertEquals(null, widgetReasonForRow(feedRow(MessageStatus.Failed), emptySet(), emptySet()))
    }

    @Test
    fun shortcutLabelsCannotInjectNewLinesOrOverrideDirection() {
        val raw = "\nA\u202E\t" + "😀".repeat(40)
        val state = workspaceWidgetState("a", null, mapOf("bot" to raw), emptyList(), false)
        assertEquals("A" + "😀".repeat(31), state.bots.single().label)
        assertFalse(
            state.bots
                .single()
                .toString()
                .contains("😀"),
        )
        assertFalse(state.toString().contains(state.newChat))
    }
}
