package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ServerRequestDeviceTest {
    @get:Rule val ui = createComposeRule()

    @After
    fun resetClock() {
        ui.mainClock.autoAdvance = true
    }

    private class FakeWebSocket(
        private val onSend: ((JSONObject) -> Unit)? = null,
    ) : WebSocket {
        val sent = mutableListOf<JSONObject>()

        override fun request(): Request = Request.Builder().url("https://hermes.invalid/api/ws").build()

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean {
            val frame = JSONObject(text)
            sent.add(frame)
            onSend?.invoke(frame)
            return true
        }

        override fun send(bytes: ByteString): Boolean = true

        override fun close(
            code: Int,
            reason: String?,
        ): Boolean = true

        override fun cancel() = Unit
    }

    @Test
    fun longConnectionAndVoiceScopeListsAreFullyInspectableAndRequireExplicitHighRiskConfirmation() {
        val router = ServerRequestRouter()
        val sent = mutableListOf<JSONObject>()
        val connectionScopes = (1..45).map { "repo.scope.$it" }
        val voiceScopes = (1..36).map { "voice.live.scope.$it" }

        ui.setContent {
            HermesTheme(HermesThemePackSpec(reduceMotion = true, themeMode = HermesThemeMode.Light)) {
                ServerRequestDialogHost(router = router, activeAccountIdentity = "acct-1")
            }
        }
        ui.waitForIdle()

        ui.runOnIdle {
            assertTrue(
                router.dispatch(
                    method = "connection.request",
                    requestId = "srq-long-conn",
                    params =
                        JSONObject()
                            .put("session_id", "s1")
                            .put("connector_id", "github")
                            .put("name", "GitHub")
                            .put("provider", "GitHub Cloud")
                            .put("scopes", JSONArray(connectionScopes))
                            .put("reason", "读取并同步仓库状态"),
                    profile = "rose",
                    accountIdentity = "acct-1",
                    connectionGeneration = 1L,
                    sendFrame = {
                        sent.add(it)
                        true
                    },
                ),
            )
        }

        // First and last scopes must both be inspectable (never truncated at 32).
        ui.onNodeWithTag("connection-scope-0").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("connection-scope-44").performScrollTo().assertIsDisplayed()

        // First tap enters explicit confirmation; nothing sent yet!
        ui.onNodeWithTag("connection-allow").assertIsDisplayed().performClick()
        ui.runOnIdle { assertTrue(sent.isEmpty()) }
        ui.onNodeWithTag("connection-confirm-allow").assertIsDisplayed()
        // Back to review keeps nothing sent; deny remains immediately reachable.
        ui.onNodeWithTag("connection-back").performClick()
        ui.onNodeWithTag("connection-allow").performClick()
        ui.onNodeWithTag("connection-confirm-allow").performClick()

        ui.runOnIdle {
            assertEquals(1, sent.size)
            assertEquals("srq-long-conn", sent.single().getString("id"))
            assertTrue(sent.single().getJSONObject("result").getBoolean("approved"))
            // Now test voice.live.grant with 36 voice scopes + explicit confirm + deny path.
            assertTrue(
                router.dispatch(
                    method = "voice.live.grant",
                    requestId = "srq-long-voice",
                    params =
                        JSONObject()
                            .put("session_id", "s1")
                            .put("engine", "gemini-live")
                            .put("scopes", JSONArray(voiceScopes))
                            .put("capabilities", JSONArray(listOf("audio.in", "audio.out")))
                            .put("reason", "开启实时语音协助"),
                    profile = "rose",
                    accountIdentity = "acct-1",
                    connectionGeneration = 1L,
                    sendFrame = {
                        sent.add(it)
                        true
                    },
                ),
            )
        }

        ui.onNodeWithTag("voice-scope-0").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("voice-scope-35").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("voice-capability-0").performScrollTo().assertIsDisplayed()
        // One-tap deny stays directly reachable without forcing confirmation.
        ui.onNodeWithTag("voice-deny").assertIsDisplayed().performClick()

        ui.runOnIdle {
            assertEquals(2, sent.size)
            assertEquals("srq-long-voice", sent.last().getString("id"))
            assertFalse(sent.last().getJSONObject("result").getBoolean("granted"))
        }
    }

    @Test
    fun narrow320DoubleFontScaleWithImeAndDarkThemeKeepsSudoInputAndActionsUsableWithoutOverflow() {
        val router = ServerRequestRouter()
        val sent = mutableListOf<JSONObject>()

        ui.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
                LocalServerRequestViewport provides
                    ServerRequestViewportOverride(
                        maxWidth = 320.dp,
                        maxHeight = 620.dp,
                        imeBottomInset = 260.dp,
                    ),
            ) {
                HermesTheme(HermesThemePackSpec(reduceMotion = true, themeMode = HermesThemeMode.Dark)) {
                    ServerRequestDialogHost(router = router, activeAccountIdentity = "acct-1")
                }
            }
        }
        ui.waitForIdle()

        ui.runOnIdle {
            assertTrue(
                router.dispatch(
                    method = "sudo",
                    requestId = "srq-sudo-320",
                    params =
                        JSONObject()
                            .put("session_id", "s1")
                            .put("command", "systemctl restart hermes-worker --no-pager"),
                    profile = "rose",
                    accountIdentity = "acct-1",
                    connectionGeneration = 2L,
                    sendFrame = {
                        sent.add(it)
                        true
                    },
                ),
            )
        }

        ui.onNodeWithTag("sudo-submit").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithTag("sudo-cancel").performScrollTo().assertIsEnabled()

        // Verify button labels wrap cleanly with zero visual overflow under 320 dp + 2.0x text size.
        for (label in listOf("授权执行", "取消")) {
            val layouts = mutableListOf<TextLayoutResult>()
            ui
                .onNodeWithText(label, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertFalse("Overflow on $label", layouts.single().hasVisualOverflow)
        }

        ui.onNodeWithTag("server-request-sudo-input").performScrollTo().performTextInput("p@ss-320")
        ui
            .onNodeWithTag("sudo-submit")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()

        ui.runOnIdle {
            assertEquals(1, sent.size)
            assertEquals("srq-sudo-320", sent.single().getString("id"))
            assertEquals("p@ss-320", sent.single().getJSONObject("result").getString("value"))
        }
    }

    @Test
    fun serverCancelAndDeadlineExpiryDismissOpenDialogsWithoutLeakingSecrets() {
        val baseMs = 2_000_000L
        val router = ServerRequestRouter(clock = { baseMs + ui.mainClock.currentTime })
        val sent = mutableListOf<JSONObject>()

        ui.setContent {
            HermesTheme(HermesThemePackSpec(reduceMotion = true, themeMode = HermesThemeMode.Light)) {
                ServerRequestDialogHost(router = router, activeAccountIdentity = "acct-1")
            }
        }
        ui.waitForIdle()
        ui.mainClock.autoAdvance = false

        // 1) Server request.cancel closes open secret prompt without sending user input.
        ui.runOnIdle {
            assertTrue(
                router.dispatch(
                    method = "secret",
                    requestId = "srq-cancel-ui",
                    params = JSONObject().put("session_id", "s1").put("env_var", "API_TOKEN").put("prompt", "输入令牌"),
                    profile = "rose",
                    accountIdentity = "acct-1",
                    connectionGeneration = 3L,
                    sendFrame = {
                        sent.add(it)
                        true
                    },
                ),
            )
        }
        ui.mainClock.advanceTimeBy(100)
        ui.onNodeWithTag("server-request-secret").assertIsDisplayed()
        ui.onNodeWithTag("server-request-secret-input").performScrollTo().performTextInput("draft-secret")
        ui.runOnIdle { router.cancelRequest("rose", 3L, "srq-cancel-ui", method = "secret", sessionId = "s1") }
        ui.mainClock.advanceTimeBy(100)
        ui.onNodeWithTag("server-request-secret").assertDoesNotExist()
        ui.runOnIdle { assertTrue(sent.isEmpty()) }

        // 2) Deadline expiry auto-prunes prompt, replies 4404, and never transmits typed password.
        ui.runOnIdle {
            assertTrue(
                router.dispatch(
                    method = "sudo",
                    requestId = "srq-exp-ui",
                    params =
                        JSONObject()
                            .put("session_id", "s1")
                            .put("command", "id")
                            .put("timeout_seconds", 4),
                    profile = "rose",
                    accountIdentity = "acct-1",
                    connectionGeneration = 3L,
                    sendFrame = {
                        sent.add(it)
                        true
                    },
                ),
            )
        }
        ui.mainClock.advanceTimeBy(100)
        ui.onNodeWithTag("server-request-sudo").assertIsDisplayed()
        ui.onNodeWithTag("server-request-sudo-input").performScrollTo().performTextInput("expired-pw")
        ui.mainClock.advanceTimeBy(4_500)
        ui.mainClock.advanceTimeBy(100)
        ui.onNodeWithTag("server-request-sudo").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(1, sent.size)
            assertEquals("srq-exp-ui", sent.single().getString("id"))
            assertEquals(SERVER_REQUEST_NOT_SHOWN_CODE, sent.single().getJSONObject("error").getInt("code"))
            assertFalse(sent.single().toString().contains("expired-pw"))
        }
    }

    @Test
    fun numericAndStringIdsStayDistinctThroughCancelAndWireReply() {
        val router = ServerRequestRouter()
        val sent = mutableListOf<JSONObject>()

        ui.setContent {
            HermesTheme(HermesThemePackSpec(reduceMotion = true)) {
                ServerRequestDialogHost(router = router, activeAccountIdentity = "acct-1")
            }
        }
        ui.waitForIdle()

        ui.runOnIdle {
            assertTrue(
                router.dispatch(
                    method = "vault.code",
                    requestId = "42",
                    params = JSONObject().put("session_id", "s1").put("site", "string.example"),
                    profile = "rose",
                    accountIdentity = "acct-1",
                    connectionGeneration = 4L,
                    sendFrame = {
                        sent.add(it)
                        true
                    },
                ),
            )
            assertTrue(
                router.dispatch(
                    method = "vault.code",
                    requestId = 42L,
                    params = JSONObject().put("session_id", "s1").put("site", "numeric.example"),
                    profile = "rose",
                    accountIdentity = "acct-1",
                    connectionGeneration = 4L,
                    sendFrame = {
                        sent.add(it)
                        true
                    },
                ),
            )
            // Cancel only numeric 42; string "42" stays open.
            assertTrue(router.cancelRequest("rose", 4L, 42L, method = "vault.code", sessionId = "s1"))
        }

        ui.onNodeWithText("string.example").assertIsDisplayed()
        ui.onNodeWithTag("server-request-vault-code-input").performScrollTo().performTextInput("111222")
        ui.onNodeWithText("提交").performClick()

        ui.runOnIdle {
            assertEquals(1, sent.size)
            assertTrue(sent.single().opt("id") is String)
            assertEquals("42", sent.single().getString("id"))
            assertTrue(
                router.dispatch(
                    method = "vault.code",
                    requestId = 77L,
                    params = JSONObject().put("session_id", "s1").put("site", "num77.example"),
                    profile = "rose",
                    accountIdentity = "acct-1",
                    connectionGeneration = 4L,
                    sendFrame = {
                        sent.add(it)
                        true
                    },
                ),
            )
        }

        ui.onNodeWithText("num77.example").assertIsDisplayed()
        ui.onNodeWithTag("server-request-vault-code-input").performScrollTo().performTextInput("333444")
        ui.onNodeWithText("提交").performClick()

        ui.runOnIdle {
            assertEquals(2, sent.size)
            val id = sent.last().opt("id")
            assertTrue(id is Number)
            assertEquals(77L, (id as Number).toLong())
        }
    }

    @Test
    fun nonEssentialTipDoesNotStealFocusAndCoMountedReadOnlySocketStreamsWithInteractivePrompt() {
        val router = ServerRequestRouter()
        val resumeRpcId = CompletableDeferred<Long>()
        val ws =
            FakeWebSocket(
                onSend = { frame ->
                    if (frame.optString("method") == "session.resume") {
                        resumeRpcId.complete(frame.getLong("id"))
                    }
                },
            )
        val socket =
            NativeGatewaySocket(
                rpcTimeoutMillis = 5_000L,
                profile = "rose",
                accountIdentity = "acct-1",
                connectionGeneration = 5L,
                serverRequestRouter = router,
            )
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
                .put("params", JSONObject().put("type", "gateway.ready").put("payload", JSONObject().put("session_authority", true)))
                .toString(),
        )
        val interactive = socket.acquire(receivePrompts = true)
        runBlocking {
            val attach = async { socket.call(interactive, "session.resume", JSONObject().put("session_id", "s1")) }
            val rpcId = withTimeout(3_000L) { resumeRpcId.await() }
            socket.onMessage(
                ws,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", rpcId)
                    .put(
                        "result",
                        JSONObject()
                            .put("session_id", "s1")
                            .put("replay_epoch", "ep-1")
                            .put("last_sequence", 0L),
                    ).toString(),
            )
            withTimeout(3_000L) { attach.await() }
        }
        val readOnly = socket.acquire(receivePrompts = false).also { it.subscription = NativeGatewaySubscription("s1", "ep-1") }
        // Drain initial gateway.ready event from both handles and ignore session.resume RPC in ws.sent.
        assertTrue(readOnly.inbox.tryReceive().isSuccess)
        assertTrue(interactive.inbox.tryReceive().isSuccess)
        ws.sent.clear()

        var draft by mutableStateOf("")
        var focused by mutableStateOf(false)
        val focusRequester = FocusRequester()

        try {
            ui.setContent {
                HermesTheme(HermesThemePackSpec(reduceMotion = true)) {
                    Column(Modifier.fillMaxSize()) {
                        Spacer(Modifier.weight(1f))
                        OutlinedTextField(
                            value = draft,
                            onValueChange = { draft = it },
                            label = { Text("消息草稿") },
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .focusRequester(focusRequester)
                                    .onFocusChanged { focused = it.isFocused }
                                    .testTag("composer-editor"),
                        )
                        ServerRequestDialogHost(router = router, activeAccountIdentity = "acct-1")
                    }
                }
            }
            ui.runOnIdle { focusRequester.requestFocus() }
            ui.waitForIdle()
            assertTrue(focused)

            // Scoped read-only event streams to both handles while interactive requests remain active.
            ui.runOnIdle {
                socket.onMessage(
                    ws,
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("method", "event")
                        .put(
                            "params",
                            JSONObject()
                                .put("type", "message.interim")
                                .put("session_id", "s1")
                                .put("replay_epoch", "ep-1")
                                .put("seq", 1L)
                                .put("payload", JSONObject().put("text", "正在同步")),
                        ).toString(),
                )
                assertEquals(
                    "message.interim",
                    readOnly.inbox
                        .tryReceive()
                        .getOrNull()
                        ?.optString("type"),
                )
                assertEquals(
                    "message.interim",
                    interactive.inbox
                        .tryReceive()
                        .getOrNull()
                        ?.optString("type"),
                )
            }

            // Non-essential tip.show arrives on co-mounted socket: MUST NOT steal focus from composer!
            ui.runOnIdle {
                socket.onMessage(
                    ws,
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", "srq-tip-1")
                        .put("method", "tip.show")
                        .put("params", JSONObject().put("session_id", "s1").put("title", "快捷提示").put("body", "可稍后再看"))
                        .toString(),
                )
            }
            ui.onNodeWithTag("server-request-tip-banner").assertIsDisplayed()
            ui.runOnIdle { assertTrue("Non-essential tip must not steal focus", focused) }
            ui.onNodeWithTag("composer-editor").performTextInput("继续输入")
            ui.runOnIdle { assertEquals("继续输入", draft) }

            // Urgent interactive prompt preempts tip cleanly; after answering, tip returns and can be dismissed.
            ui.runOnIdle {
                socket.onMessage(
                    ws,
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", "srq-secret-urgent")
                        .put("method", "secret")
                        .put("params", JSONObject().put("session_id", "s1").put("env_var", "GH_TOKEN").put("prompt", "输入令牌"))
                        .toString(),
                )
            }
            ui.onNodeWithTag("server-request-secret").assertIsDisplayed()
            ui.onNodeWithTag("secret-skip").performClick()

            ui.onNodeWithTag("server-request-tip-banner").assertIsDisplayed()
            ui.onNodeWithText("知道了").performClick()
            ui.onNodeWithTag("server-request-tip-banner").assertDoesNotExist()
            ui.runOnIdle {
                assertEquals(2, ws.sent.size)
                assertEquals("srq-secret-urgent", ws.sent[0].getString("id"))
                assertEquals("srq-tip-1", ws.sent[1].getString("id"))
                assertEquals("dismissed", ws.sent[1].getJSONObject("result").getString("value"))
            }
        } finally {
            socket.release(readOnly)
            socket.release(interactive)
            socket.close()
        }
    }

    @Test
    fun aResizeCannotSubmitAndRevokingThenRestoringDoesNotReopenCredentials() {
        val router = ServerRequestRouter()
        var allowed by mutableStateOf(setOf("rose"))
        var compact by mutableStateOf(false)
        val wire = mutableListOf<JSONObject>()
        ui.setContent {
            CompositionLocalProvider(
                LocalServerRequestViewport provides
                    if (compact) {
                        ServerRequestViewportOverride(320.dp, 350.dp)
                    } else {
                        ServerRequestViewportOverride()
                    },
            ) {
                HermesTheme(HermesThemePackSpec(reduceMotion = true)) {
                    ServerRequestDialogHost(router, "acct-1", allowed)
                }
            }
        }
        ui.runOnIdle {
            assertTrue(
                router.dispatch("vault.code", "ui", JSONObject().put("session_id", "s1"), "rose", "acct-1", 1L) {
                    wire.add(it)
                },
            )
        }
        ui.onNodeWithTag("server-request-vault-code-input").performScrollTo().performTextInput("111222")
        ui.runOnIdle { compact = true }
        ui.onNodeWithTag("server-request-vault-code").assertExists()
        ui.runOnIdle {
            assertTrue(wire.isEmpty())
            allowed = emptySet()
        }
        ui.onNodeWithTag("server-request-vault-code").assertDoesNotExist()
        ui.runOnIdle { allowed = setOf("rose") }
        ui.onNodeWithTag("server-request-vault-code").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(SERVER_REQUEST_NOT_SHOWN_CODE, wire.single().getJSONObject("error").getInt("code"))
            assertFalse(wire.single().toString().contains("111222"))
        }
    }

    @Test
    fun respondFailureSurfacesNonSecretNoticeAndNeverResendsOnRecovery() {
        val router = ServerRequestRouter()
        var sendAttempts = 0

        ui.setContent {
            HermesTheme(HermesThemePackSpec(reduceMotion = true)) {
                ServerRequestDialogHost(router = router, activeAccountIdentity = "acct-1")
            }
        }
        ui.waitForIdle()

        ui.runOnIdle {
            assertTrue(
                router.dispatch(
                    method = "sudo",
                    requestId = "srq-respond-fail",
                    params = JSONObject().put("session_id", "s1").put("command", "id"),
                    profile = "rose",
                    accountIdentity = "acct-1",
                    connectionGeneration = 6L,
                    sendFrame = {
                        sendAttempts++
                        false
                    },
                ),
            )
        }

        ui.runOnIdle {
            assertTrue(
                router.dispatch(
                    "tip.show",
                    "background-tip",
                    JSONObject().put("session_id", "s1").put("title", "稍后提示"),
                    "rose",
                    "acct-1",
                    6L,
                ) { true },
            )
        }
        ui.onNodeWithTag("server-request-sudo-input").performScrollTo().performTextInput("never-resend-pw")
        ui.onNodeWithTag("sudo-submit").performClick()

        ui.onNodeWithTag("server-request-sudo").assertDoesNotExist()
        ui.onNodeWithTag("server-request-delivery-notice").assertIsDisplayed()
        ui.onNodeWithText("网络恢复后不会自动重发", substring = true).assertIsDisplayed()
        ui.onNodeWithText("never-resend-pw", substring = true).assertDoesNotExist()

        ui.runOnIdle {
            assertEquals(1, sendAttempts)
            assertEquals(
                "background-tip",
                router.pendingRequests.value
                    .single()
                    .requestId,
            )
            assertTrue(router.cancelRequest("rose", 6L, "background-tip", method = "tip.show", sessionId = "s1"))
            assertTrue(router.pendingRequests.value.isEmpty())
            // Simulating reconnect/re-attach never retries sending the failed response.
            router.setUiAttached(false)
            router.setUiAttached(true)
            assertEquals(1, sendAttempts)
        }

        ui.onNodeWithText("知道了").performClick()
        ui.onNodeWithTag("server-request-delivery-notice").assertDoesNotExist()
    }
}
