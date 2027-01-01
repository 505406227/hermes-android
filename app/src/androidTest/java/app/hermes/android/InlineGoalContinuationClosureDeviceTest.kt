package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * API 34 UI closure test for inline goal resume -> continuation review -> re-entry -> clear.
 * Uses real [ChatComposer], [ComposerGoalStrip], [PendingGoalContinuationHost], [GoalControlDialog],
 * [ChatInlineGoalQueueOwner], [SessionActionOwner], isolated [SharedPreferences], and synthetic
 * control frames through [NativeGatewaySocket] with zero `prompt.submit` frames.
 */
@RunWith(AndroidJUnit4::class)
class InlineGoalContinuationClosureDeviceTest {
    @get:Rule val ui = createComposeRule()

    private class SyntheticControlSocket(
        private val sessionId: String,
        private val epoch: String,
        private val reply: (String, JSONObject) -> JSONObject,
    ) : WebSocket {
        val sent = CopyOnWriteArrayList<JSONObject>()
        lateinit var gateway: NativeGatewaySocket
        private val req = Request.Builder().url("https://goal-closure.test.invalid/api/ws").build()

        override fun request(): Request = req

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean {
            val frame = JSONObject(text)
            sent.add(frame)
            val method = frame.optString("method")
            val params = frame.optJSONObject("params") ?: JSONObject()
            val result =
                when (method) {
                    "session.resume" ->
                        JSONObject()
                            .put("session_id", sessionId)
                            .put("replay_epoch", epoch)
                            .put("last_sequence", 0L)
                            .put("subscription_id", "sub-closure")
                    "session.detach" -> JSONObject().put("detached", true)
                    else -> reply(method, params)
                }
            gateway.onMessage(
                this,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", frame.get("id"))
                    .put("result", result)
                    .toString(),
            )
            return true
        }

        override fun send(bytes: ByteString): Boolean = false

        override fun close(
            code: Int,
            reason: String?,
        ): Boolean = true

        override fun cancel() = Unit
    }

    private fun goalPayload(
        status: String,
        revision: String,
        title: String = "整理发布说明",
    ): JSONObject =
        JSONObject().put(
            "control",
            JSONObject()
                .put("revision", revision)
                .put("heartbeat", JSONObject.NULL)
                .put(
                    "loop",
                    JSONObject()
                        .put("status", "active")
                        .put("prompt", "核对变更项")
                        .put("deferred_by_goal", true),
                ).put(
                    "goal",
                    JSONObject()
                        .put("status", status)
                        .put("title", title)
                        .put("turns_used", 1)
                        .put("max_turns", 5),
                ),
        )

    @Test
    fun inlineGoalResumeReentryAndClearKeepDraftIntactWithZeroPromptSubmit() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val prefsName = "goal-closure-${UUID.randomUUID()}"
        val draftPrefsName = "goal-closure-drafts-${UUID.randomUUID()}"
        val prefs: SharedPreferences = ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val draftPrefs: SharedPreferences = ctx.getSharedPreferences(draftPrefsName, Context.MODE_PRIVATE)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val sessionId = "sid-closure"
        val draftSlot = localSessionSlot("default", sessionId, false)
        val epoch = "ep-1"
        val draftText = "保留的草稿内容"
        val continuationText = "请继续整理下一批变更项"
        val modern = HermesFeatures.parse("v1.0.8")
        var serverGoal = goalPayload(status = "paused", revision = "rev-paused")
        val ws =
            SyntheticControlSocket(sessionId = sessionId, epoch = epoch) { method, params ->
                when (method) {
                    "session.control.read" -> serverGoal
                    "session.control" -> {
                        assertEquals("goal.resume", params.optString("action"))
                        serverGoal = goalPayload(status = "active", revision = "rev-active")
                        JSONObject(serverGoal.toString())
                            .put("dispatch", JSONObject().put("type", "send").put("message", continuationText))
                            .put(
                                "goal_resume",
                                "1.0:2.0:" +
                                    "${continuationText.codePointCount(0, continuationText.length)}:" +
                                    phoneTextDigest(continuationText),
                            )
                    }
                    else -> error("Unexpected RPC method: $method")
                }
            }
        val socket =
            NativeGatewaySocket(
                rpcTimeoutMillis = 5_000L,
                profile = "default",
                accountIdentity = "goal-closure-acct",
            )
        ws.gateway = socket
        val api = Api(ctx, "https://goal-closure.test.invalid/".toHttpUrl())
        var conn: NativeGatewayConnection? = null
        try {
            socket.onOpen(
                ws,
                Response
                    .Builder()
                    .request(ws.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(101)
                    .message("Switching Protocols")
                    .header(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL)
                    .build(),
            )
            socket.onMessage(
                ws,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("method", "event")
                    .put(
                        "params",
                        JSONObject()
                            .put("type", "gateway.ready")
                            .put("payload", JSONObject().put("session_authority", true)),
                    ).toString(),
            )
            val attachedConn =
                runBlocking {
                    socket.acquire(receivePrompts = false, allowSessionControl = true).also {
                        it.call("session.resume", JSONObject().put("session_id", sessionId))
                    }
                }
            conn = attachedConn
            val attached = NativeAttachment(sessionId, sessionId, JSONObject().put("replay_epoch", epoch))

            val state = ChatState().apply { logged = true }
            val sprint =
                SprintWorkspaceController(
                    context = ctx,
                    api = api,
                    accountKey = "goal-closure-acct",
                    scope = scope,
                    currentAuthGeneration = { state.authGeneration },
                    isLogged = { state.logged },
                )
            val queueActions =
                ComposerQueueActions(
                    enqueue = {},
                    steerInput = { _, _ -> },
                    resume = {},
                    move = { _, _ -> },
                    edit = { _, _ -> },
                    remove = {},
                    toComposer = {},
                    steerCard = { _, _ -> },
                    dragging = {},
                )
            val localSends = mutableListOf<String>()

            fun newSessionAndHolder(initialDraft: String? = null): Triple<SessionState, SessionActionOwner, ChatInlineGoalQueueOwner> {
                val session =
                    SessionState("local").apply {
                        this.sessionId = sessionId
                        botProfile = "default"
                    }
                session.bindDraft(ComposerDraftStore(draftPrefs), draftSlot)
                if (initialDraft != null) {
                    session.input = initialDraft
                }
                state.sessions[session.key] = session
                state.order.clear()
                state.order += session.key
                state.currentKey = session.key
                val owner =
                    SessionActionOwner(
                        controller = sprint,
                        session = session,
                        profile = "default",
                        auth = state.authGeneration,
                        prefs = prefs,
                        onUnauthorized = {},
                        current = { true },
                    )
                val holder =
                    ChatInlineGoalQueueOwner(
                        owner = owner,
                        initialQueueReview = null,
                        initialHeld = false,
                        scope = scope,
                        featuresProvider = { modern },
                        inspectDetachedProgressProvider = {},
                        attachAction = { _, block -> block(attachedConn, attached) },
                        readGoalAction = { _, _ -> serverGoal.sessionGoal(epoch) },
                    )
                holder.updateGoalSnapshot(serverGoal.sessionGoal(epoch))
                return Triple(session, owner, holder)
            }

            var mounted by mutableStateOf(true)
            var currentTriple by mutableStateOf(newSessionAndHolder(initialDraft = draftText))

            ui.setContent {
                HermesTheme(
                    HermesThemePackSpec(
                        themePack = HermesThemePack.Window,
                        themeMode = HermesThemeMode.Light,
                    ),
                ) {
                    Surface(color = MaterialTheme.colorScheme.surface) {
                        if (mounted) {
                            val (session, _, holder) = currentTriple
                            ChatComposer(
                                p = LocalPalette.current,
                                session = session,
                                queue = session.queue,
                                actions = queueActions,
                                runningInput = RunningInput.Queue,
                                onSend = { localSends += it },
                                onStop = {},
                                features = modern,
                                nativeActions = null,
                                allowSend = true,
                                allowDraft = true,
                                goalSnapshot = holder.visibleGoal,
                                goalBusy = holder.goalBusy,
                                onPauseGoal = holder.onPauseGoal,
                                onResumeGoal = holder.onResumeGoal,
                                onDismissGoal = holder.onDismissGoal,
                                goalContinuationOwner = holder.owner,
                                onFollowGoalContinuation = holder.onFollowGoalTurn,
                            )
                        }
                    }
                }
            }
            ui.waitForIdle()

            // 1. Click goal-strip-resume -> continuation saved & GoalControlDialog opens with prompt visible.
            ui.onNodeWithTag("goal-strip-resume").assertIsDisplayed().performClick()
            ui.waitUntil(5_000L) {
                currentTriple.second.hasGoalContinuationRecord() &&
                    currentTriple.first.workflow.openGoal
            }
            ui.waitUntil(5_000L) { ui.onAllNodes(hasText("正在核对…")).fetchSemanticsNodes().isEmpty() }
            ui.onNodeWithText(continuationText).assertIsDisplayed()
            val initialContinuation =
                requireNotNull(GoalContinuation.decode(currentTriple.second.goalContinuationRaw()))
            assertFalse(initialContinuation.attempted)
            assertEquals(
                draftText,
                currentTriple.first.composerEditor.text
                    .toString(),
            )
            assertEquals(draftText, ComposerDraftStore(draftPrefs).read(draftSlot))

            // 2. Close dialog, verify continuation/draft unchanged, unmount, and reopen from persisted draft store.
            ui.onNodeWithText("关闭").assertIsEnabled().performClick()
            ui.waitForIdle()
            ui.onNodeWithText(continuationText).assertDoesNotExist()
            assertFalse(currentTriple.first.workflow.openGoal)
            ui.onNodeWithTag("goal-continuation-review").assertIsDisplayed()
            val afterCloseContinuation =
                requireNotNull(GoalContinuation.decode(currentTriple.second.goalContinuationRaw()))
            assertEquals(initialContinuation.id, afterCloseContinuation.id)
            assertFalse(afterCloseContinuation.attempted)
            assertEquals(
                draftText,
                currentTriple.first.composerEditor.text
                    .toString(),
            )
            ui.runOnIdle { mounted = false }
            ui.waitForIdle()
            ui.runOnIdle {
                currentTriple = newSessionAndHolder()
                mounted = true
            }
            ui.waitForIdle()
            val reopenedContinuation =
                requireNotNull(GoalContinuation.decode(currentTriple.second.goalContinuationRaw()))
            assertEquals(initialContinuation.id, reopenedContinuation.id)
            assertFalse(reopenedContinuation.attempted)
            assertEquals(
                draftText,
                currentTriple.first.composerEditor.text
                    .toString(),
            )

            // 3. Re-entry banner appears -> click goal-continuation-review -> prompt is still visible.
            ui.onNodeWithTag("goal-continuation-review").assertIsDisplayed().performClick()
            ui.waitUntil(5_000L) { ui.onAllNodes(hasText("正在核对…")).fetchSemanticsNodes().isEmpty() }
            ui.onNodeWithText(continuationText).assertIsDisplayed()

            // 4. Clear continuation via confirmation dialog.
            ui.onNodeWithText("清除提示").assertIsEnabled().performClick()
            ui.onNodeWithText("确认清除提示").assertIsDisplayed().performClick()
            ui.waitUntil(5_000L) { !currentTriple.second.hasGoalContinuationRecord() }
            ui.onNodeWithText(continuationText).assertDoesNotExist()
            ui.onNodeWithText("关闭").assertIsEnabled().performClick()
            ui.waitForIdle()

            // 5. Draft remains intact, review banner disappears, control ran once, and zero prompt.submit emitted.
            ui.onNodeWithTag("goal-continuation-review").assertDoesNotExist()
            assertNull(currentTriple.second.goalContinuationRaw())
            assertFalse(currentTriple.second.hasGoalContinuationRecord())
            assertEquals(
                draftText,
                currentTriple.first.composerEditor.text
                    .toString(),
            )
            assertEquals(draftText, ComposerDraftStore(draftPrefs).read(draftSlot))
            ui.onNodeWithTag("composer-text").assert(hasText(draftText))
            assertTrue(localSends.isEmpty())
            val methods = ws.sent.map { it.optString("method") }
            assertTrue(methods.contains("session.control.read"))
            assertEquals(1, methods.count { it == "session.control" })
            assertTrue("Expected zero prompt.submit frames, saw: $methods", methods.none { it == "prompt.submit" })
        } finally {
            conn?.close()
            socket.onClosed(ws, 1000, "test done")
            scope.cancel()
            api.deactivate()
            ctx.deleteSharedPreferences(prefsName)
            ctx.deleteSharedPreferences(draftPrefsName)
        }
    }
}
