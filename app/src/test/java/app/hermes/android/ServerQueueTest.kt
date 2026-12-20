package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerQueueTest {
    @Test fun taskPaneRemainsDiscoverableWithoutAnyDelegation() {
        val pane = SplitSecondaryPane.SUBAGENT
        assertTrue(pane in computeAvailableSplitPanes(false, false, false, subagentAvailable = true))
        assertEquals("会话任务", pane.label)
        val collapsed = formatSplitPaneCollapsedSummary(pane, KanbanBoardSnapshot(), emptyList(), 0, 0, 7)
        assertEquals(pane.label, collapsed)
    }

    private fun row(
        id: String,
        vararg actions: String,
    ): JSONObject =
        JSONObject()
            .put("ref", JSONObject().put("session_id", "s"))
            .put("admission_id", id)
            .put("input_id", "input-$id")
            .put("text", "plain-$id")
            .put("status", "queued")
            .put("controls", JSONArray(actions.toList()))

    private fun attach(vararg items: JSONObject): NativeAttachment {
        val active = row("active").put("status", "started").put("execution_generation", 3)
        return NativeAttachment(
            "s",
            "s",
            JSONObject()
                .put("replay_epoch", "epoch")
                .put("running", true)
                .put("execution_generation", 3)
                .put("pending", JSONArray(listOf(active) + items)),
        )
    }

    @Test
    fun respectsPerRowControlsAndRejectsForeignDuplicateOrHiddenRows() {
        val mixed =
            attach(
                row("ordinary", "replace", "steer"),
                row("quoted", "replace"),
                row("phone"),
                row("hidden", "replace").put("display_kind", "hidden"),
                row("moved", "steer").put("steering", true),
            ).serverQueue()!!
        assertEquals(
            listOf("active", "ordinary", "quoted", "phone", "moved"),
            mixed.rows.map {
                it.id
            },
        )
        assertEquals(listOf("ordinary", "quoted"), mixed.rows.filter { it.canEdit }.map { it.id })
        assertEquals(listOf("ordinary"), mixed.rows.filter { it.canSteer }.map { it.id })
        assertNull(attach(row("x"), row("x")).serverQueue())
        assertNull(
            attach(row("x").put("ref", JSONObject().put("session_id", "elsewhere"))).serverQueue(),
        )
        assertNull(attach(row("x")).copy(contract = NativeChatContract.PlainDesktop).serverQueue())
    }

    @Test
    fun replacementBindsOriginalAndReusesSavedSubmissionWithoutSweepingMediaOrQuotes() {
        val queue = attach(row("q", "replace")).serverQueue()!!
        val edit =
            ServerQueueEdit(
                "q",
                "new",
                "persistent",
                true,
                PromptActionReceipt("s", "epoch", 2, "persistent", "q"),
            )
        assertEquals(edit, ServerQueueEdit.decode(edit.encode()))
        val change = QueueChange("s", "epoch", queue.rows.last(), queue.running, edit)
        assertTrue(queue.accepts(change))
        assertFalse(queue.copy(epoch = "different").accepts(change))
        assertFalse(queue.accepts(change.copy(edit = null)))
        assertEquals("persistent", change.params().getString("submission_id"))
        assertEquals(4, change.params().length())
        assertTrue(
            chatCallAllowed(NativeChatContract.SessionAuthority, change.method, change.params()),
        )
        assertFalse(
            chatCallAllowed(NativeChatContract.PlainDesktop, change.method, change.params()),
        )
        assertFalse(
            chatCallAllowed(
                NativeChatContract.SessionAuthority,
                change.method,
                change.params().put("attachments", JSONArray()),
            ),
        )
        assertFalse(change.acknowledged(row("q")))
        assertFalse(change.acknowledged(row("new")))
        assertTrue(change.acknowledged(row("new").put("input_id", edit.submissionId)))
        assertFalse(
            change.acknowledged(row("new").put("input_id", edit.submissionId).put("ok", false)),
        )
        assertFalse(
            change.acknowledged(row("new").put("ref", JSONObject().put("session_id", "foreign"))),
        )
    }

    @Test
    fun steerRequiresSameLiveGenerationStillQueuedAndMatchingReceipt() {
        val queue = attach(row("q", "steer")).serverQueue()!!
        val change = QueueChange("s", "epoch", queue.rows.last(), queue.running, null)
        assertTrue(queue.accepts(change))
        assertTrue(
            chatCallAllowed(NativeChatContract.SessionAuthority, change.method, change.params()),
        )
        assertFalse(
            chatCallAllowed(
                NativeChatContract.SessionAuthority,
                change.method,
                change.params().put("text", "other"),
            ),
        )
        assertFalse(queue.copy(held = true).accepts(change))
        assertFalse(queue.copy(running = NativeAdmission("active", 5)).accepts(change))
        assertFalse(
            attach(row("q", "steer").put("status", "started")).serverQueue()!!.accepts(change),
        )
        val reply = row("q").put("status", "started").put("execution_generation", 3)
        assertTrue(change.acknowledged(reply))
        assertFalse(change.acknowledged(JSONObject(reply.toString()).put("ok", false)))
        assertFalse(change.acknowledged(reply.put("execution_generation", 4)))
    }
}
