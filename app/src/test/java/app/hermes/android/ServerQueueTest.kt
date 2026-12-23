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
            .put("ref", JSONObject().put("session_id", "s").put("profile_id", "rose"))
            .put("authority_epoch", 7)
            .put(
                "sequence",
                if (id == "active") {
                    1
                } else if (id == "new") {
                    32
                } else {
                    9
                },
            ).put("admission_id", id)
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
                .put("session_id", "s")
                .put("replay_epoch", "epoch")
                .put("authority_epoch", 7)
                .put("queue_held", false)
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
                source = queue.rows.last().fingerprint,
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
        assertFalse(queue.accepts(change.copy(edit = edit.copy(source = null))))
        assertFalse(queue.accepts(change.copy(edit = edit.copy(source = "another"))))
        assertFalse(change.acknowledged(row("q")))
        assertFalse(change.acknowledged(row("new").put("sequence", 9).put("input_id", edit.submissionId)))
        assertFalse(
            change.acknowledged(
                row("new")
                    .put(
                        "ref",
                        JSONObject()
                            .put("session_id", "s")
                            .put("profile_id", "other"),
                    ).put("input_id", edit.submissionId),
            ),
        )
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

    @Test fun nestedContradictionsRejectQueueReadsAndAllActions() {
        val queue = requireNotNull(attach(row("q", "steer")).serverQueue())
        val change = QueueChange("s", "epoch", queue.rows.last(), queue.running, null)

        fun base() = row("q").put("status", "started").put("execution_generation", 3)
        assertTrue(change.acknowledged(base()))
        for ((field, wrong) in listOf(
            "success" to false,
            "accepted" to false,
            "ok" to false,
            "execution_generation" to 4,
            "admission_id" to "other",
            "input_id" to "other",
            "authority_epoch" to 10,
            "status" to "queued",
            "outcome" to "failed",
            "replay_epoch" to "other",
        )) {
            val invalid = base().also { it.getJSONObject("ref").put(field, wrong) }
            assertFalse(field, change.acknowledged(invalid))
            assertFalse(field, QueueCancelRequest("s", "epoch", "q").acknowledged(invalid))
            assertNull(field, attach(invalid).serverQueue())
        }
        assertFalse(change.acknowledged(base().put("session_id", "other")))
        assertFalse(change.acknowledged(base().put("success", false)))
    }

    @Test fun holdNeedsOneBoundHandleAndASecondFreshReadWithNoUnknownOrHeldEntries() {
        val queue = requireNotNull(attach(row("q")).serverQueue()).copy(held = true)
        val decision = QueueDecision(queue)
        val released = queue.copy(held = false)
        val handle =
            JSONObject()
                .put("ref", JSONObject().put("session_id", "s").put("profile_id", "rose"))
                .put("instance_id", "origin")
                .put("authority_epoch", 7)
                .put("revision", 4)
                .put("execution_generation", 3)
                .put("execution_state", "running")
        assertEquals("prompt.resume_queue", decision.method)
        assertEquals(1, decision.params().length())
        assertTrue(decision.accepts(queue))
        assertFalse(decision.accepts(queue.copy(epoch = "another")))
        assertFalse(decision.accepts(queue.copy(authorityEpoch = 8)))
        assertFalse(decision.accepts(queue.copy(rows = queue.rows.dropLast(1))))
        assertFalse(decision.accepts(queue.copy(hiddenUnknown = true)))
        listOf(
            null,
            queue,
            released.copy(supportsHold = false),
            released.copy(authorityEpoch = 9),
            released.copy(epoch = "new"),
            released.copy(hiddenUnknown = true),
        ).forEach { fresh ->
            assertTrue(decision.receipt(handle, fresh) is TaskReceipt.Unconfirmed)
        }
        listOf(
            JSONObject(),
            JSONObject().put("queue_held", false),
            JSONObject(handle.toString()).put("queue_held", true),
            JSONObject(handle.toString()).put("ok", false),
            JSONObject(handle.toString()).put("authority_epoch", 2),
            JSONObject(handle.toString()).put("ref", JSONObject().put("session_id", "s").put("profile_id", "other")),
        ).forEach { assertTrue(decision.receipt(it, released) is TaskReceipt.Unconfirmed) }
        assertTrue(decision.receipt(handle, released) is TaskReceipt.Completed)
    }

    @Test fun cancelMustEchoTheSelectedAdmissionAndStartedIsNotCompletion() {
        val queue = requireNotNull(attach(row("q")).serverQueue())
        val decision = QueueDecision(queue, queue.rows.last())
        val updated = requireNotNull(attach().serverQueue())
        assertEquals("prompt.cancel", decision.method)
        assertEquals("q", decision.params().getString("admission_id"))
        assertEquals(2, decision.params().length())
        assertTrue(decision.accepts(queue))
        val revoked = row("q").put("status", "terminal").put("outcome", "cancelled")
        listOf(
            JSONObject(),
            row("q"),
            JSONObject(revoked.toString()).put("admission_id", "x"),
            JSONObject(revoked.toString()).put("sequence", 10),
            JSONObject(revoked.toString()).put("input_id", "another"),
            JSONObject(revoked.toString()).put("ref", JSONObject().put("session_id", "elsewhere").put("profile_id", "rose")),
            JSONObject(revoked.toString()).put("ref", JSONObject().put("session_id", "s").put("profile_id", "another")),
        ).forEach { assertTrue(decision.receipt(it, updated) is TaskReceipt.Unconfirmed) }
        assertTrue(decision.receipt(revoked, queue) is TaskReceipt.Unconfirmed)
        assertTrue(decision.receipt(revoked, updated) is TaskReceipt.Completed)
        val started = row("q").put("status", "started").put("execution_generation", 4)
        assertTrue(decision.receipt(started, updated) is TaskReceipt.Acknowledged)
        assertFalse(decision.accepts(requireNotNull(attach(started).serverQueue())))
        assertFalse(decision.accepts(requireNotNull(attach(row("q").put("input_id", "new")).serverQueue())))
        assertFalse(decision.accepts(requireNotNull(attach(row("q").put("text", "changed")).serverQueue())))
    }

    @Test fun unknownNeedsOriginalGenerationAndNoHiddenMembersOrAutomation() {
        fun lost(id: String) = row(id).put("status", "unknown").put("execution_generation", 2)
        val queue = requireNotNull(attach(lost("lost")).serverQueue())
        val decision = QueueDecision(queue, queue.rows.last())
        assertEquals("prompt.resolve_unknown", decision.method)
        assertEquals(3, decision.params().length())
        assertEquals(2L, decision.params().getLong("execution_generation"))
        assertTrue(decision.accepts(queue))
        assertFalse(queue.copy(held = true).canRelease())
        val settled = lost("lost").put("status", "terminal").put("outcome", "completed")
        val updated = requireNotNull(attach().serverQueue())
        assertTrue(decision.receipt(settled, updated) is TaskReceipt.Completed)
        assertTrue(decision.receipt(settled.put("outcome", "interrupted"), updated) is TaskReceipt.Completed)
        assertTrue(decision.receipt(settled.put("execution_generation", 1), updated) is TaskReceipt.Unconfirmed)
        listOf(
            attach(lost("lost").put("execution_generation", JSONObject.NULL)),
            attach(lost("lost").put("automation", true)),
            attach(lost("lost"), lost("hidden").put("display_kind", "hidden")),
            attach(lost("lost"), lost("background").put("automation", true)),
        ).forEach {
            val blocked = requireNotNull(it.serverQueue())
            assertFalse(blocked.canSettle(blocked.rows[1]))
        }
    }
}
