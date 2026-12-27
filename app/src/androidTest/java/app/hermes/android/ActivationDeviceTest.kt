package app.hermes.android

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasImeAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.gateway.PhoneProtocol
import app.hermes.android.gateway.Provider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class ActivationDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private fun showRemoteEntry(
        requests: MutableList<String>,
        saves: MutableList<String>,
    ) {
        ui.setContent {
            HermesTheme {
                NousLoginScreen(
                    sharedCount = 0,
                    initialError = null,
                    activeServer = null,
                    servers = emptyList(),
                    onSelectServer = { error("No saved server") },
                    onRemoveServer = { error("No saved server") },
                    signIn = { error("Discovery must not start login") },
                    onCancel = {},
                    onSignedIn = { error("No user credentials") },
                    discoverProviders = { site ->
                        requests += site.originKey
                        emptyList()
                    },
                    confirmPrivateServer = { saves += it.originKey },
                )
            }
        }
    }

    @Test
    fun addressKeyboardAndButtonDiscoverOnlyTheConfirmedHttpsTarget() {
        val requests = mutableListOf<String>()
        val saves = mutableListOf<String>()
        showRemoteEntry(requests, saves)
        val address = ui.onNodeWithTag("login-address")
        address.performScrollTo().performTextReplacement("first.invalid")
        address.assert(hasImeAction(ImeAction.Go))
        ui.onNodeWithTag("login-continue").assertIsEnabled()
        ui.runOnIdle { assertTrue(requests.isEmpty() && saves.isEmpty()) }
        address.performImeAction()
        ui.onNodeWithText("修改地址").performScrollTo().performClick()
        ui.onNodeWithTag("login-address").performScrollTo().performTextReplacement("https://second.invalid:8443")
        ui.runOnIdle { assertEquals(listOf("https://first.invalid/"), requests) }
        ui
            .onNodeWithText("连接")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        ui.onNodeWithText("修改地址").performScrollTo().assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(listOf("https://first.invalid/", "https://second.invalid:8443/"), requests)
            assertTrue(saves.isEmpty())
        }
    }

    @Test
    fun keyboardNeverAcceptsAnInvalidAddressOrConfirmsPrivateHttp() {
        val requests = mutableListOf<String>()
        val saves = mutableListOf<String>()
        showRemoteEntry(requests, saves)
        val address = ui.onNodeWithTag("login-address")
        val submit = ui.onNodeWithTag("login-continue")
        for (input in listOf(
            "",
            "https://first.invalid/path",
            "https://first.invalid/?q=1",
            "http://first.invalid",
            "http://192.168.1.12",
        )) {
            address.performScrollTo().performTextReplacement(input)
            submit.assertIsNotEnabled()
            address.performImeAction()
            ui.runOnIdle { assertTrue(requests.isEmpty() && saves.isEmpty()) }
        }
        ui.onNodeWithText("改用 HTTPS").performScrollTo().performClick()
        submit.assertIsEnabled()
        ui.runOnIdle { assertTrue(requests.isEmpty() && saves.isEmpty()) }
        address.performScrollTo().performImeAction()
        ui.onNodeWithText("修改地址").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { assertEquals(listOf("https://192.168.1.12/"), requests) }
    }

    @Test
    fun questionFollowedByAnIdenticalShareKeepsBothAndRechecksTheLatestSavedText() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val name = "activation-test-" + UUID.randomUUID()
        val owner = "$name-owner"
        try {
            val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            val pending = SharedContentInbox(context, prefs, scope)
            val received = SharedContentInbox(context, context.getSharedPreferences(owner, Context.MODE_PRIVATE), scope)
            ui.setContent {
                HermesTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) { FirstQuestion(pending, allowCreate = true) }
                }
            }
            ui.onNodeWithTag("setup-write").performScrollTo().performClick()
            ui.onNodeWithTag("setup-question").performScrollTo().performTextReplacement("Same text")
            ui.onNodeWithTag("setup-save-question").performScrollTo().performClick()

            fun share() {
                ui.runOnIdle {
                    val intent =
                        Intent(Intent.ACTION_SEND)
                            .setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, "Same text")
                    assertTrue(pending.receive(intent))
                }
                ui.waitUntil(5_000L) { !pending.importing }
            }
            share()
            share()
            ui.runOnIdle {
                assertEquals(1, pending.unassignedCount)
                assertEquals(2, pending.batches.size)
                val second = SharedContentInbox(context, prefs, scope)
                assertTrue(second.saveFirstQuestion(requireNotNull(second.firstQuestion), "Edited"))
                received.acceptUnassigned(pending, owner)
                assertEquals("Edited", received.firstQuestion?.text)
                assertEquals("Same text", received.batches.single { !it.isFirstQuestion }.text)
                assertTrue(pending.batches.isEmpty())
                received.acceptUnassigned(pending, owner)
                assertEquals(2, received.batches.size)
            }
        } finally {
            scope.cancel()
            context.deleteSharedPreferences(name)
            context.deleteSharedPreferences(owner)
        }
    }

    @Test
    fun saveAddressDoesNotDiscoverLogInOrSwitch() {
        val saved = mutableListOf<String>()
        var dismissed = false
        ui.setContent {
            HermesTheme {
                AddHttpsServerDialog(
                    onAdd = {
                        saved += it.originKey
                        Result.success(Unit)
                    },
                    onDismiss = { dismissed = true },
                    onUse = { error("Saving an address must not start login or discovery") },
                )
            }
        }
        ui.onNodeWithTag("server-new-address").performTextReplacement("https://one.invalid")
        ui.runOnIdle { assertTrue(saved.isEmpty()) }
        ui.onNodeWithText("仅保存地址").performClick()
        ui.runOnIdle {
            assertEquals(listOf("https://one.invalid/"), saved)
            assertTrue(dismissed)
        }
    }

    @Test
    fun privateHttpRequiresConfirmationAndCannotSubmitCredentials() {
        val saved = mutableListOf<String>()
        ui.setContent {
            HermesTheme {
                AddHttpsServerDialog(
                    onAdd = {
                        saved += it.originKey
                        Result.success(Unit)
                    },
                    onDismiss = {},
                    onUse = { error("HTTP is never an authenticated session") },
                )
            }
        }
        ui.onNodeWithTag("server-new-address").performTextReplacement("http://192.168.1.12")
        ui.onNodeWithText("仅保存地址").assertIsNotEnabled()
        ui.onNodeWithText("登录并使用").assertIsNotEnabled()
        ui.onNodeWithText("改用 HTTPS").performScrollTo().performClick()
        ui.onNodeWithText("仅保存地址").assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(listOf("https://192.168.1.12/"), saved) }
    }

    @Test
    fun cancellingSecondaryPasswordIgnoresEvenALateSuccess() {
        val release = CompletableDeferred<Unit>()
        var captured: CharArray? = null
        val entry =
            SettingsServerEntry(
                originKey = "https://secondary.invalid/",
                name = "Secondary",
                address = "https://secondary.invalid",
                authProviders = listOf(DashboardAuthProviderOption("password", "Password", true)),
                discoveryChecked = true,
            )
        ui.setContent {
            HermesTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SettingsServerExpandableCard(
                        entry = entry,
                        expanded = true,
                        index = 0,
                        totalCount = 1,
                        canRemove = false,
                        onToggleExpand = {},
                        onSwitchToServer = { error("Cancelled login changed the active account") },
                        onCheck = null,
                        useHttps = {},
                        onStartNousLogin = null,
                        onRetryDiscovery = null,
                        onPasswordLogin = { _, _, _, chars ->
                            captured = chars
                            withContext(NonCancellable) { release.await() }
                            Result.success(Unit)
                        },
                        onSignOutCurrent = {},
                        onRename = null,
                        useAfterLogin = true,
                        onRequestRemove = {},
                    )
                }
            }
        }
        ui.onNodeWithTag("site-signin-user").performScrollTo().performTextReplacement("sample")
        ui.onNodeWithTag("site-signin-password").performScrollTo().performTextReplacement("synthetic")
        ui.onNodeWithText("密码登录").performScrollTo().performClick()
        ui.onNodeWithText("取消登录").performScrollTo().performClick()
        release.complete(Unit)
        ui.runOnIdle { assertTrue(requireNotNull(captured).all { it == '\u0000' }) }
        ui.onAllNodesWithText("已登录").assertCountEquals(0)
    }

    @Test
    fun explicitCatalogOnlyNoTypingProbeNoReconnectReplayAndNoLateReplacement() {
        val wifi = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true, metered = false)
        val routes = MutableStateFlow(wifi)
        val services = ServiceAvailability(routes = routes)
        val target = catalogTarget("sample", PhoneProtocol.endpoint(PhoneProtocol.OLLAMA), Provider.API_MODE_CHAT_COMPLETIONS)
        val release = CompletableDeferred<Unit>()
        val draft = mutableStateOf("initial")
        val revision = mutableStateOf(1)
        var reads = 0
        ui.setContent {
            HermesTheme {
                key(revision.value) {
                    PhoneModelPicker(
                        services,
                        target,
                        draft.value,
                        true,
                        onChange = { draft.value = it },
                        discover = {
                            reads++
                            withContext(NonCancellable) { release.await() }
                            listOf("result")
                        },
                    )
                }
            }
        }
        ui.onNodeWithTag("local-model").performTextReplacement("manual")
        ui.runOnIdle { revision.value++ }
        ui.runOnIdle { assertEquals(0, reads) }
        ui.onNodeWithTag("local-discover").performClick()
        ui.onNodeWithText("取消读取").performClick()
        release.complete(Unit)
        ui.runOnIdle { routes.value = wifi.transition(NetworkEnvironment(RouteKind.NONE), true) }
        ui.onNodeWithTag("local-discover").assertIsNotEnabled()
        ui.runOnIdle { routes.value = routes.value.transition(wifi, true) }
        ui.runOnIdle {
            assertEquals("manual", draft.value)
            assertEquals(1, reads)
        }
        ui.onAllNodesWithTag("local-choices").assertCountEquals(0)
        ui.onNodeWithTag("local-discover").performClick()
        ui.onNodeWithTag("local-choices").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals("manual", draft.value)
            assertEquals(2, reads)
        }
    }

    @Test
    fun setupShowsActualRuntimePhaseAndCancellationOnlyWhenSafe() {
        val phase = mutableStateOf(PhoneStartupPhase.BIND)
        var cancelled = 0
        ui.setContent { HermesTheme { PhoneStartupStatus(phase.value) { cancelled++ } } }
        for (next in PhoneStartupPhase.entries) {
            ui.runOnIdle { phase.value = next }
            ui.onNodeWithText(next.label).assertIsDisplayed()
            ui.onAllNodesWithTag("local-cancel").assertCountEquals(if (next.canCancel) 1 else 0)
        }
        ui.onNodeWithTag("local-cancel").performClick()
        ui.runOnIdle { assertEquals(1, cancelled) }
    }

    @Test
    fun startupStatusKeepsEditorCoordinatesStableAcrossTimePhasesAndReadyPriority() {
        val phase = mutableStateOf(PhoneStartupPhase.START)
        val resuming = mutableStateOf(true)
        val ready = mutableStateOf(false)
        val size = mutableStateOf(DpSize(390.dp, 844.dp))
        val scale = mutableStateOf(1f)
        val draft = mutableStateOf("offlinedraft")
        var entered = 0
        var cancelled = 0

        ui.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size.value)) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(scale.value)) {
                    HermesTheme {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            PhoneStartupStatus(
                                phase = phase.value,
                                resuming = resuming.value,
                                readyForChat = ready.value,
                                onEnterChat = if (ready.value) ({ entered++ }) else null,
                                cancel = { cancelled++ },
                            )
                            OutlinedTextField(
                                value = draft.value,
                                onValueChange = { draft.value = it },
                                label = { Text("本机草稿") },
                                modifier = Modifier.fillMaxWidth().testTag("draft-anchor"),
                            )
                        }
                    }
                }
            }
        }

        ui.onNodeWithText("正在打开本机对话").assertIsDisplayed()
        ui.onNodeWithText("取消后会保留配置和会话。").assertDoesNotExist()
        ui.onNodeWithTag("local-progress-note").assertDoesNotExist()
        val initialDraftBounds = ui.onNodeWithTag("draft-anchor").fetchSemanticsNode().boundsInRoot
        val stageBounds = ui.onNodeWithTag("local-stage-start").fetchSemanticsNode().boundsInRoot
        val cancelBounds = ui.onNodeWithTag("local-cancel").fetchSemanticsNode().boundsInRoot
        assertTrue(cancelBounds.left >= stageBounds.right - 1f)

        // Advancing past 12s while the user edits must never shift the editor coordinates.
        ui.mainClock.autoAdvance = false
        try {
            ui.onNodeWithTag("draft-anchor").performTextReplacement("offlinedraftz")
            ui.mainClock.advanceTimeBy(15_000L)
            ui.mainClock.advanceTimeByFrame()
        } finally {
            ui.mainClock.autoAdvance = true
        }
        assertEquals(initialDraftBounds, ui.onNodeWithTag("draft-anchor").fetchSemanticsNode().boundsInRoot)

        // Phase transitions and readyForChat keep the single-row status height invariant.
        for (next in listOf(PhoneStartupPhase.BIND, PhoneStartupPhase.CONFIGURE, PhoneStartupPhase.VERIFY)) {
            ui.runOnIdle { phase.value = next }
            assertEquals(next.name, initialDraftBounds, ui.onNodeWithTag("draft-anchor").fetchSemanticsNode().boundsInRoot)
        }
        ui.runOnIdle {
            phase.value = PhoneStartupPhase.UNPACK
            resuming.value = false
        }
        ui.onNodeWithText("首次运行需准备环境").assertIsDisplayed()
        ui.runOnIdle {
            resuming.value = true
            ready.value = true
        }
        ui.onNodeWithText("本机已就绪").assertIsDisplayed()
        ui.onNodeWithText("返回仍保留配置和会话。").assertDoesNotExist()
        ui.onNodeWithTag("local-progress-note").assertDoesNotExist()
        assertEquals(initialDraftBounds, ui.onNodeWithTag("draft-anchor").fetchSemanticsNode().boundsInRoot)

        val backBounds =
            ui
                .onNodeWithTag("local-cancel")
                .assertIsEnabled()
                .fetchSemanticsNode()
                .boundsInRoot
        val enterBounds =
            ui
                .onNodeWithTag("local-status-enter")
                .assertIsEnabled()
                .fetchSemanticsNode()
                .boundsInRoot
        assertTrue(enterBounds.left >= backBounds.right - 1f)
        ui.onNodeWithTag("local-status-enter").performClick()
        ui.onNodeWithTag("local-cancel").performClick()
        ui.runOnIdle {
            assertEquals(1, entered)
            assertEquals(1, cancelled)
        }

        // Large-font 2x mode wraps cleanly without time-induced shift.
        ui.runOnIdle {
            ready.value = false
            phase.value = PhoneStartupPhase.START
            size.value = DpSize(320.dp, 680.dp)
            scale.value = 2f
        }
        val largeFontBounds = ui.onNodeWithTag("draft-anchor").fetchSemanticsNode().boundsInRoot
        ui.mainClock.autoAdvance = false
        try {
            ui.mainClock.advanceTimeBy(15_000L)
            ui.mainClock.advanceTimeByFrame()
        } finally {
            ui.mainClock.autoAdvance = true
        }
        assertEquals(largeFontBounds, ui.onNodeWithTag("draft-anchor").fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun startupStatusWithCachedPreviewKeepsRealDraftSteadyAndOmitsUnverifiedModelLabel() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val home = UUID.randomUUID().toString().replace("-", "")
        val storage = AccountStorageScope.forAccount(phoneOrigin, NativeAccountIdentity(home, "device"))
        val lock =
            object : PhoneLock {
                override fun unlocked(): Boolean = true

                override fun observe(onLock: () -> Unit): AutoCloseable = AutoCloseable {}
            }
        try {
            BotProfileCache(context, storage.key).saveDirectory(NativeProfileDirectory("default", listOf("default", "coder")))
            val editorSlot = newComposerSlot("coder")
            val prefs = storage.chatPreferences(context)
            val drafts = ComposerDraftStore(context, storage)
            prefs.edit().putString("mo_current_editor:${storage.key}", editorSlot).commit()
            drafts.write(editorSlot, "offlinedraft")

            val phase = mutableStateOf(PhoneStartupPhase.START)
            val ready = mutableStateOf(false)
            var entered = 0
            ui.setContent {
                HermesTheme {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        PhoneStartupStatus(
                            phase = phase.value,
                            resuming = true,
                            readyForChat = ready.value,
                            cancel = {},
                        )
                        PhoneStartupPreview(
                            home = home,
                            configuredModel = null,
                            canSwitchRemote = phase.value.canCancel,
                            onSwitchRemote = {},
                            phoneLock = lock,
                            onEnterChat = if (ready.value) ({ entered++ }) else null,
                        ) { true }
                    }
                }
            }
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithTag("local-cached-draft").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("coder", substring = true).assertIsDisplayed()
            ui.onAllNodesWithText("配置 ", substring = true).assertCountEquals(0)

            val editorBefore = ui.onNodeWithTag("local-cached-draft").fetchSemanticsNode().boundsInRoot
            ui.mainClock.autoAdvance = false
            try {
                ui.onNodeWithTag("local-cached-draft").performTextReplacement("offlinedraftz")
                ui.mainClock.advanceTimeBy(15_000L)
                ui.mainClock.advanceTimeByFrame()
            } finally {
                ui.mainClock.autoAdvance = true
            }
            assertEquals(editorBefore, ui.onNodeWithTag("local-cached-draft").fetchSemanticsNode().boundsInRoot)

            ui.runOnIdle {
                phase.value = PhoneStartupPhase.VERIFY
                ready.value = true
            }
            assertEquals(
                editorBefore.top,
                ui
                    .onNodeWithTag("local-cached-draft")
                    .fetchSemanticsNode()
                    .boundsInRoot.top,
                0.5f,
            )
            ui.onAllNodesWithText("进入对话").assertCountEquals(1)
            ui.onAllNodesWithText("返回配置").assertCountEquals(1)
            ui.onNodeWithTag("local-enter-chat").performClick()
            ui.runOnIdle { assertEquals(1, entered) }
        } finally {
            storage
                .chatPreferences(context)
                .edit()
                .clear()
                .commit()
            BotProfileCache(context, storage.key).apply {
                forgetDirectory(denied = false)
                clear()
            }
            DeliveryEvidence(context, storage.key, "profile-cache").revoke("directory:restricted")
            DeliveryEvidence(context, storage.key, "template-owners").revoke("index")
            for (feature in listOf("groups", "templates", "mobile_reminder_roster", "library_artifacts", "artifact_discovery")) {
                context
                    .accountPreferences(feature, storage.key)
                    .edit()
                    .clear()
                    .commit()
            }
            context
                .accountPreferences("deniedPhysicalSessions", storage.key)
                .edit()
                .clear()
                .commit()
            context
                .accountPreferences("sessionDirectoryAccess", storage.key)
                .edit()
                .clear()
                .commit()
            context
                .accountPreferences("personalAccess", storage.key)
                .edit()
                .clear()
                .commit()
            context
                .accountPreferences("readingPositions", storage.key)
                .edit()
                .clear()
                .commit()
            context.deleteDatabase(storage.searchDatabaseName)
        }
    }
}
