package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class QuestionForkTest {
    private val question = ChatMsg("user", listOf(Part.Text("第一问")), serverId = 8L, attachmentNames = listOf("one.png"))

    private fun origin() =
        SessionState("chat").apply {
            botProfile = "alpha"
            sessionId = "s1"
            messages = listOf(question, ChatMsg("assistant", listOf(Part.Text("后续回复")), 9L))
        }

    private class Source : ParallelBackend {
        val calls = mutableListOf<JSONObject>()
        var revision = 4
        var rejected = false
        var onSnapshot: () -> Unit = {}

        override suspend fun snapshot(sessionId: String): JSONObject = error("No child open")

        override suspend fun comparisonRows(
            sessionId: String,
            throughRow: Long,
            manual: Boolean,
        ): ComparisonHistory = error("No comparison")

        override suspend fun atSource(
            sessionId: String,
            guard: () -> Unit,
            action: suspend (JSONObject, suspend (JSONObject) -> JSONObject) -> Unit,
        ) {
            guard()
            val rows =
                JSONArray()
                    .put(JSONObject().put("row_id", 8).put("role", "user").put("content", "第一问"))
                    .put(JSONObject().put("row_id", 9).put("role", "assistant").put("content", "后续回复"))
            val snapshot =
                JSONObject()
                    .put("session_id", sessionId)
                    .put("revision", revision)
                    .put("execution_generation", 2)
                    .put("messages", rows)
            onSnapshot()
            action(snapshot) { params ->
                guard()
                calls.add(params)
                if (rejected) throw NativeGatewayRpcException(409, "revision_conflict")
                JSONObject()
                    .put("operation", "branch")
                    .put("session_id", sessionId)
                    .put("branched_session_id", "child")
                    .put("copied_messages", 1)
            }
        }
    }

    @Test
    fun firstQuestionForkCopiesOnlyOriginalPromptAndNeverSubmitsDraft() =
        runBlocking {
            var encoded: String? = null
            val store =
                ParallelStore({ encoded }) {
                    encoded = it
                    true
                }
            val source = Source()
            val (plan, lane) = store.directFork(ForkSource(origin(), question).anchor())
            val destination = ParallelBranches(store, source).open(plan, lane.id)
            val call = source.calls.single()
            assertEquals(8, call.getJSONObject("payload").getInt("through_message_id"))
            assertFalse(call.has("text"))
            assertFalse(call.has("attachments"))
            assertEquals(listOf(8L), destination.sourceRowIds)
            assertEquals("child", destination.child)
            val readAgain = ParallelStore({ encoded }) { false }
            val persisted =
                readAgain
                    .list()
                    .single()
                    .lanes
                    .single()
            assertEquals("child", persisted.child)
            assertFalse(persisted.submitted)
            val original = origin()
            assertTrue(original.acceptsForkDraft())
            original.appendToDraft("existing")
            assertFalse(original.acceptsForkDraft())
            assertEquals("existing", original.input)
        }

    @Test
    fun revisionConflictRequiresAnotherExplicitTapAndRevocationStopsMutation() =
        runBlocking {
            var encoded: String? = null
            val store =
                ParallelStore({ encoded }) {
                    encoded = it
                    true
                }
            val source = Source()
            val anchor = ForkSource(origin(), question).anchor()
            val (plan, lane) = store.directFork(anchor)
            source.rejected = true
            try {
                ParallelBranches(store, source).open(plan, lane.id)
                fail("Expected stale revision")
            } catch (error: NativeGatewayRpcException) {
                assertEquals("revision_conflict", error.reason)
            }
            assertEquals(1, source.calls.size)
            assertNull(
                store
                    .get(plan.id)
                    .lanes
                    .single()
                    .fence,
            )
            var retained = true
            source.rejected = false
            source.revision = 5
            source.onSnapshot = { retained = false }
            try {
                ParallelBranches(store, source) { if (!retained) throw ParallelFailure("denied") }.open(plan, lane.id)
                fail("Expected grant mismatch")
            } catch (error: ParallelFailure) {
                assertEquals("denied", error.message)
            }
            assertEquals(1, source.calls.size)
            source.onSnapshot = {}
            val (updated, originalRequest) = store.directFork(anchor)
            assertEquals(lane.id, originalRequest.id)
            ParallelBranches(store, source).open(updated, originalRequest.id)
            assertEquals(2, source.calls.size)
            assertEquals(5, source.calls.last().getInt("expected_revision"))
        }

    @Test
    fun siblingPickerExcludesSameNameSameIdOtherBotAndUsesStoredPhysicalKeys() {
        fun row(
            profile: String,
            id: String,
            parent: String? = null,
        ): DirectorySession {
            val key = profileSessionKey(profile, id)
            return DirectorySession(key, setOf(key), "同名", 9000L, false, branchedFrom = parent)
        }
        val entries =
            listOf(
                row("alpha", "s1"),
                row("alpha", "s2", "s1"),
                row("beta", "s1"),
                row("beta", "s3", "s1"),
            ).mapNotNull { it.branchMeta("alpha") }
        val group = requireNotNull(resolveSiblingBranches("s2", entries))
        assertEquals(listOf("s1", "s2"), group.branches.map { it.sessionId })
        assertTrue(group.branches.all { it.profile == "alpha" })
        assertEquals("s1", group.previousSibling()?.sessionId)
    }
}
