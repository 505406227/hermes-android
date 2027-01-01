package app.hermes.android

import android.app.Notification
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class RelayDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val target = RelayTarget("a".repeat(64), "https://relay.invalid/push".toHttpUrl())
    private val scope = relayScope("synthetic", "rose", target.install)

    @Test
    fun onlyAnExplicitValidCodeCanConfirmRegistration() {
        val attempts = mutableListOf<String>()
        ui.setContent {
            HermesTheme {
                RelayEnrollmentDialog("rose", target, scope, {}, attempts::add)
            }
        }
        val summary = "将为 Bot「rose」连接中继 relay.invalid/push。中继只接收匿名范围、编号摘要和回执，不保存消息正文。"
        ui.onNodeWithText(summary).assertExists()
        ui.onNodeWithText("查看校验摘要").assertExists()
        ui.onNodeWithText(target.url.toString()).assertDoesNotExist()
        ui.onNodeWithText(target.install).assertDoesNotExist()
        ui.onNodeWithText(scope).assertDoesNotExist()
        ui.onNodeWithText("查看校验摘要").performScrollTo().performClick()
        ui.onNodeWithText("收起校验摘要").assertExists()
        ui.onNodeWithText(target.url.toString()).assertExists()
        ui.onNodeWithText(target.install).assertExists()
        ui.onNodeWithText(scope).assertExists()
        ui.onNodeWithText("确认登记").assertIsNotEnabled()
        ui.onNode(hasSetTextAction()).performTextInput("a".repeat(42))
        ui.onNodeWithText("确认登记").assertIsNotEnabled()
        ui.onNode(hasSetTextAction()).performTextInput("b")
        ui.runOnIdle { assertTrue(attempts.isEmpty()) }
        ui.onNodeWithText("确认登记").assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(listOf("a".repeat(42) + "b"), attempts) }
    }

    @Test
    fun theMergedManifestDoesNotOptInToFirebaseOrAutomaticCollection() {
        val flags = PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong())
        val data = requireNotNull(app.packageManager.getApplicationInfo(app.packageName, flags).metaData)
        for (name in listOf(
            "firebase_analytics_collection_enabled",
            "firebase_messaging_auto_init_enabled",
            "firebase_data_collection_default_enabled",
            "firebase_messaging_notification_delegation_enabled",
        )) {
            assertTrue(data.containsKey(name))
            assertFalse(data.getBoolean(name, true))
        }
        assertTrue(data.getBoolean("firebase_messaging_installation_id_enabled"))
        val packageFlags = PackageManager.PackageInfoFlags.of(PackageManager.GET_PROVIDERS.toLong())
        val providers =
            app.packageManager
                .getPackageInfo(app.packageName, packageFlags)
                .providers
                .orEmpty()
        assertFalse(providers.any { it.name == "com.google.firebase.provider.FirebaseInitProvider" })
    }

    @Test
    fun localRegistrationSurvivesReopeningButNeverRegeneratesADeletedKey() {
        val pending = RelayRegistration(relayNonce(), "rose", scope, target, RelayFlags(true, true))
        val name = "relay-fixture-" + pending.device
        val memory = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        val evidence = DeliveryEvidence(app, pending.device, "relay-test")
        val store = PushRelayStore(memory, evidence)
        try {
            assertTrue(store.reserve(pending))
            assertTrue(runCatching { RelayKeys.token(pending) }.isFailure)
            val secret = RelayKeys.token(pending, create = true)
            store.activate(pending)
            val reopened = PushRelayStore(memory, evidence)
            val active = reopened.all().single()
            assertTrue(reopened.current(active))
            assertEquals(secret, RelayKeys.token(active))
            assertFalse(memory.all.toString().contains(secret))
            val withdrawing = requireNotNull(reopened.retire(active.device))
            assertFalse(store.current(active))
            assertEquals(secret, RelayKeys.token(withdrawing))
            RelayKeys.forget(withdrawing)
            assertTrue(runCatching { RelayKeys.token(withdrawing) }.isFailure)
            assertTrue(store.forget(withdrawing))
        } finally {
            evidence.revoke(pending.device)
            RelayKeys.forget(pending)
            app.deleteSharedPreferences(name)
        }
    }

    @Test
    fun aReplyLaidOutUnderAnOverlayOnlyBecomesReadAfterTheReaderIsExposed() {
        val owner = relayNonce()
        val markers = MessageReadState(app.getSharedPreferences(owner, Context.MODE_PRIVATE), owner)
        val store = ResultInboxStore.get(app, owner)
        val state = ChatState()
        val session =
            state.composer.apply {
                botProfile = "rose"
                sessionId = "s1"
                noMore = true
            }
        val covered = mutableStateOf(true)
        val intake = AttachmentIntake(state, ComposerAttachmentStore(app)) { _, _ -> false }
        val actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val answer = TaskResult(ResultSource(ResultKind.Native, "rose", "s1", "task", "Lab"), 1L, "完成", "确认收到", 41L)
        try {
            ui.setContent {
                HermesTheme {
                    ChatScreen(
                        p = LocalPalette.current,
                        session = session,
                        access = ChatSessionAccess(),
                        history =
                            ChatHistoryPaging(
                                loadScope = rememberCoroutineScope(),
                                loadPage = { _, _ -> null },
                                onRetryHistory = {},
                                readState = markers.takeUnless { covered.value },
                                unreadResults = listOf(answer),
                                resultInbox = store,
                            ),
                        turns =
                            ChatTurnActions(
                                onSend = {},
                                onStop = {},
                                onRetry = {},
                                onSettled = {},
                                onTogglePart = { _, _ -> },
                                onApproval = { _, _, _ -> },
                                onClarify = { _, _, _ -> },
                            ),
                        composer =
                            ChatComposerSlice(
                                queue = ComposerQueue(),
                                queueActions = actions,
                                attachmentIntake = intake,
                                onSendDroppedPhoto = { _, _ -> false },
                            ),
                    )
                }
            }
            ui.runOnIdle {
                store.publish(answer)
                session.messages = listOf(ChatMsg("assistant", listOf(Part.Text(answer.body)), serverId = answer.rowId))
            }
            ui.onNodeWithText(answer.body, substring = true).assertIsDisplayed()
            ui.runOnIdle {
                assertTrue(
                    store.state.value.entries
                        .single()
                        .unread,
                )
                covered.value = false
            }
            ui.waitUntil(5000) {
                !store.state.value.entries
                    .single()
                    .unread
            }
        } finally {
            store.clear()
            store.deactivate()
            app.deleteSharedPreferences(owner)
        }
    }

    @Test
    fun openingAfterColdStartClearsOnlyCapturedHandlesAndNotTheOtherPhonesReadState() {
        val pending = RelayRegistration(relayNonce(), "rose", scope, target, RelayFlags(true, true))
        val name = "relay-entry-" + pending.device
        val prefs = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        val removed = mutableListOf<String>()
        val tokens = mutableSetOf<String>()
        val system = InstrumentationRegistry.getArguments().getString("relayNotifications") == "true"

        fun restored() =
            PushRelayStore(prefs, cancel = { token ->
                removed.add(token)
                if (system) RelayNotifications.cancel(app, token)
            })

        try {
            val store = restored()
            assertTrue(store.reserve(pending))
            val entry = store.activate(pending)
            val now = System.currentTimeMillis() / 1000L

            fun publish(seq: Long): String {
                val event = RelayEvent(phoneTextDigest(seq.toString()), "s1", "reply", seq, now, now + 120)
                val item = store.merge(entry, RelayPage(now, 0, mapOf(event to RelayDisposition.Ready)), now).single()
                val reserved = requireNotNull(store.beginClaim(entry, item))
                val posted =
                    store.publish(entry, reserved) { notice ->
                        tokens.add(requireNotNull(notice.token))
                        !system || RelayNotifications.post(app, notice)
                    }
                return requireNotNull(posted?.token)
            }

            val old = publish(1)
            val capture = restored().publishedForEntry(entry, setOf("s1"))
            val fresh = publish(2)
            if (system) ui.waitUntil(5000) { tokens.all { RelayNotifications.active(app, it) } }
            assertTrue(restored().dismissOnEntry(entry, capture))
            assertEquals(listOf(old), removed)
            assertTrue(restored().items(entry.device).none { it.read })
            assertEquals(fresh, restored().publishedForEntry(entry, setOf("s1")).single().token)
            if (system) ui.waitUntil(5000) { !RelayNotifications.active(app, old) && RelayNotifications.active(app, fresh) }
        } finally {
            if (system) tokens.forEach { RelayNotifications.cancel(app, it) }
            app.deleteSharedPreferences(name)
        }
    }

    @Test
    fun oneShotLinksNeverCarryAnAccountSessionOrCommandAndOnlyRevealAGenericReminder() {
        val token = relayNonce()
        val intent = RelayNotifications.intent(app, token)
        assertNull(intent.extras)
        assertEquals(Uri.parse("hermes-relay://open/$token"), intent.data)
        assertEquals(token, RelayNotifications.consume(intent))
        assertNull(RelayNotifications.consume(intent))
        val bad = RelayNotifications.intent(app, token)
        bad.data = requireNotNull(bad.data).buildUpon().appendQueryParameter("command", "approved").build()
        assertNull(RelayNotifications.consume(bad))
        try {
            for (prompt in listOf(false, true)) {
                val reminder = RelayNotifications.notification(app, token, prompt, 30_000)
                val expected = if (prompt) "有新的私聊请求待处理" else "有新的任务结果"
                assertEquals(expected, reminder.extras.getString(Notification.EXTRA_TEXT))
                assertTrue(reminder.actions.isNullOrEmpty())
                assertEquals(Notification.VISIBILITY_SECRET, reminder.visibility)
                assertEquals(30_000L, reminder.timeoutAfter)
            }
        } finally {
            RelayNotifications.cancel(app, token)
        }
    }
}
