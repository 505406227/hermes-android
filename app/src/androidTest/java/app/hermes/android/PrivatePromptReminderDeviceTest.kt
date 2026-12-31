package app.hermes.android

import android.app.Notification
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class PrivatePromptReminderDeviceTest {
    @get:Rule val ui = createComposeRule()

    private fun inboxAccount(): DashboardAccount {
        val origin = "https://reminders.invalid/".toHttpUrl()
        val identity = NativeAccountIdentity(UUID.randomUUID().toString(), "test")
        val transport = OkHttpClient.Builder().addInterceptor { error("Local inbox must not use the network") }.build()
        val memory =
            object : NativeCredentialStore {
                private val synthetic =
                    NativeCredentials(
                        accessToken = UUID.randomUUID().toString(),
                        refreshToken = UUID.randomUUID().toString(),
                        expiresAtSeconds = System.currentTimeMillis() / 1000 + 3600L,
                        userId = identity.userId,
                        provider = identity.provider,
                    )

                override fun read() = synthetic

                override fun write(credentials: NativeCredentials?) = error("Local inbox must not write sign-in data")
            }
        val api = Api(origin, transport, HermesNativeAuth(origin, transport, memory))
        return DashboardAccount(api, AccountStorageScope.forAccount(origin, identity), identity.userId)
    }

    @Test
    fun inactiveInboxAndAReadPreparedBeforeResetCannotAcknowledgeTheSameReceipt() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val account = inboxAccount()
        val id = account.storage.key
        val store = ResultInboxStore.get(app, id)
        val markers = MessageReadState(app.getSharedPreferences(id, 0), id)
        val reads = ConversationReads(store, markers) { true }
        val receipt = TaskResult(ResultSource(ResultKind.Native, "lab", "sid", "old", "A"), 1L, "完成", "first")
        val snapshot = UnreadSnapshot(results = setOf(receipt.key))
        try {
            store.publish(receipt)
            store.readOnEntry(snapshot.results)
            assertTrue(
                store.state.value.entries
                    .single()
                    .unread,
            )

            store.activate(account)
            val pending = requireNotNull(reads.prepareMark(snapshot))
            // Reuse the exact receipt so only the generation distinguishes the new inbox contents.
            store.clear()
            store.publish(receipt)
            assertFalse(pending.finish(snapshot))
            assertTrue(
                store.state.value.entries
                    .single()
                    .unread,
            )

            store.readOnEntry(snapshot.results)
            assertFalse(
                store.state.value.entries
                    .single()
                    .unread,
            )
        } finally {
            store.clear()
            store.deactivate()
            app.deleteSharedPreferences(id)
        }
    }

    @Test fun viewingOneResultOnlyAcknowledgesOtherPagesAfterTheDiscussionIsVisible() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val account = inboxAccount()
        val id = account.storage.key
        val store = ResultInboxStore.get(app, id)
        val markers = MessageReadState(app.getSharedPreferences(id, 0), id)
        val reads = ConversationReads(store, markers) { true }
        val source = ResultSource(ResultKind.Native, "lab", "sid", "old", "A")
        val old = TaskResult(source, 1L, "完成", "first")
        val selected = old.copy(source = source.copy(task = "selected"))
        val other = old.copy(source = source.copy(owner = "other", storedId = "other"))
        val fresh = old.copy(source = source.copy(task = "after"))
        val a =
            SessionState("a").apply {
                botProfile = "lab"
                sessionId = "sid"
            }
        try {
            store.activate(account)
            store.publish(old)
            store.publish(other)
            store.publish(selected)
            markers.mark("local:a", true)
            markers.mark("local:b", true)
            store.read(selected.key)
            val showing = mutableStateOf(false)
            ui.setContent { reads.AcknowledgeEntry(a, showing.value, allowed = true) }
            ui.runOnIdle {
                assertTrue(markers.marked("local:a"))
                assertEquals(
                    setOf(old.key, other.key),
                    store.state.value.entries
                        .filter { it.unread }
                        .map { it.key }
                        .toSet(),
                )
                val entry = requireNotNull(selected.source.discussionEntry(a, reads.snapshot(a, null) { true }))
                store.publish(fresh)
                reads.entering(entry)
            }
            ui.runOnIdle {
                assertTrue(markers.marked("local:a"))
                showing.value = true
            }
            ui.waitUntil(5_000) { !markers.marked("local:a") }
            assertTrue(markers.marked("local:b"))
            val remaining =
                store.state.value.entries
                    .filter { it.unread }
                    .map { it.key }
                    .toSet()
            assertEquals(setOf(fresh.key, other.key), remaining)
        } finally {
            store.clear()
            store.deactivate()
            app.deleteSharedPreferences(id)
        }
    }

    @Test fun aNotificationEntryMarksOnlyThePreTapResultsRequestsAndManualUnread() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val account = inboxAccount()
        val id = account.storage.key
        val store = ResultInboxStore.get(app, id)
        val markers = MessageReadState(app.getSharedPreferences(id, 0), id)
        val reads = ConversationReads(store, markers) { true }
        val source = ResultSource(ResultKind.Native, "lab", "sid", "old", "A")
        val old = TaskResult(source, 1L, "完成", "first")
        val fresh = old.copy(source = source.copy(task = "new"))
        val other = old.copy(source = source.copy(owner = "other", storedId = "other"))
        val a =
            SessionState("a").apply {
                botProfile = "lab"
                sessionId = "sid"
                live =
                    LiveTurn().also {
                        it.parts = listOf(Part.Approval("approval", "private", "", listOf("once", "deny")))
                    }
            }
        try {
            store.activate(account)
            store.publish(old)
            store.publish(other)
            markers.mark("local:a", true)
            markers.mark("local:b", true)
            val captured = ConversationReads.Entry(a, reads.snapshot(a, null) { true })
            store.publish(fresh)
            reads.entering(captured)
            val showing = mutableStateOf(false)
            ui.setContent { reads.AcknowledgeEntry(a, showing.value, allowed = true) }
            ui.runOnIdle {
                assertTrue(markers.marked("local:a"))
                assertTrue(
                    store.state.value.entries
                        .all { it.unread },
                )
                showing.value = true
            }
            ui.waitUntil(5_000) { !markers.marked("local:a") }
            assertTrue(markers.marked("local:b"))
            assertTrue(markers.hasRead(a.messageRequests().single().key))
            val remaining =
                store.state.value.entries
                    .filter { it.unread }
                    .map { it.key }
                    .toSet()
            assertEquals(setOf(fresh.key, other.key), remaining)
        } finally {
            store.clear()
            store.deactivate()
            app.deleteSharedPreferences(id)
        }
    }

    @Test fun serverPairingDoesNotEnableThisPhoneOrClaimRemoteDelivery() {
        val enabled = mutableStateOf(false)
        val status = mutableStateOf<String?>(null)
        ui.setContent {
            HermesTheme {
                Column {
                    MobilePushStatus(enabled.value, false, status.value) {
                        status.value = ServerPushConfiguration.Plugin.description
                    }
                }
            }
        }
        ui.onNodeWithText("只读核对服务器推送设置").assertIsNotEnabled()
        ui.runOnIdle { enabled.value = true }
        ui.onNodeWithText("服务器 · 尚未核对").assertExists()
        ui.onNodeWithText("只读核对服务器推送设置").assertIsEnabled().performClick()
        ui.onNodeWithText("服务器 · 连接器已有服务器配对").assertExists()
        ui.onNodeWithText("这台手机 · 尚未登记这个 Bot 的远程提醒", substring = true).assertExists()
        ui.onNodeWithText("本地通知 · 应用仍在运行", substring = true).assertExists()
    }

    @Test fun privatePromptClicksContainOnlyAOneTimeHandleAndNotificationsHideContent() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val system = PromptNotifications(app)
        val id = UUID.randomUUID().toString()
        val intent = system.intent(id)
        assertNull(intent.extras)
        assertEquals("hermes-prompt://open/$id", intent.dataString)
        assertEquals(id, system.consume(intent))
        assertNull(system.consume(intent))
        val bad = system.intent(id)
        bad.data =
            bad.data!!
                .buildUpon()
                .appendQueryParameter("other", "value")
                .build()
        assertNull(system.consume(bad))
        try {
            val notification = system.notification(id)
            assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
            assertEquals("有新的私聊请求待处理", notification.extras.getString(Notification.EXTRA_TEXT))
            assertTrue(notification.actions.isNullOrEmpty())
        } finally {
            system.cancel(id)
        }
    }

    @Test fun mobileHandoffUsesASeparateOneTimeRouteWithoutIdentityOrActions() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val handoff = PromptNotifications(app, handoff = true)
        val prompts = PromptNotifications(app)
        val id = UUID.randomUUID().toString()
        val intent = handoff.intent(id)
        assertNull(intent.extras)
        assertEquals("hermes-handoff://open/$id", intent.dataString)
        assertNull(prompts.consume(intent))
        assertEquals(id, handoff.consume(intent))
        assertNull(handoff.consume(intent))
        assertNull(handoff.consume(prompts.intent(id)))
        val tampered = handoff.intent(id)
        tampered.data =
            tampered.data!!
                .buildUpon()
                .appendQueryParameter("bot", "other")
                .build()
        assertNull(handoff.consume(tampered))
        try {
            val notification = handoff.notification(id, 12_345L)
            assertEquals(PROMPT_NOTICE_CHANNEL, notification.channelId)
            assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
            assertEquals("有请求待查看", notification.extras.getString(Notification.EXTRA_TEXT))
            assertEquals(12_345L, notification.timeoutAfter)
            assertTrue(notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            assertTrue(notification.actions.isNullOrEmpty())
        } finally {
            handoff.release(id)
        }
    }

    @Test fun onlyLiveAuthorizedPrivatePromptsSurviveFiltering() {
        val turn =
            LiveTurn().apply {
                parts =
                    listOf(
                        Part.Approval("approve", "private-command", "", listOf("once", "deny")),
                        Part.Clarify("question", emptyList(), false),
                        Part.Approval("answered", "", "", emptyList(), resolved = "deny"),
                        Part.Approval("expired", "", "", emptyList(), expiresAt = 1L),
                    )
            }
        val session =
            SessionState("session").apply {
                botProfile = "lab"
                sessionId = "primary"
                confirmedRealSid = "physical"
                live = turn
            }

        fun active(
            allowed: Boolean = true,
            denied: String? = null,
        ) = privatePromptNotices(
            listOf(session),
            {
                allowed && it == "lab"
            },
            { _, id -> denied != null && id == denied },
        )
        val sections = active().map { it.target.section }.toSet()
        assertEquals(setOf("approval:approve", "clarify:question"), sections)
        assertTrue(active(allowed = false).isEmpty())
        assertTrue(active(denied = "primary").isEmpty())
        assertTrue(active(denied = "physical").isEmpty())
        session.previewUnavailable = true
        assertTrue(active().isEmpty())
        session.previewUnavailable = false
        session.hostedRoomKey = "group"
        assertTrue(active().isEmpty())
        session.hostedRoomKey = null
        session.sourceChannel = "telegram"
        assertTrue(active().isEmpty())
        session.sourceChannel = null
        turn.finished = true
        assertTrue(active().isEmpty())
    }

    @Test fun aForkDiscoveredWhileOpeningCannotConsumeTheOtherBranchesUnreadResults() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val account = inboxAccount()
        val id = account.storage.key
        val store = ResultInboxStore.get(app, id)
        val markers = MessageReadState(app.getSharedPreferences(id, 0), id)
        val parent = profileSessionKey("lab", "parent")
        val child = profileSessionKey("lab", "child")
        val root = DirectorySession(parent, setOf(parent, child), "Same", 1L, false)
        val branch = DirectorySession(child, setOf(parent, child), "Same", 2L, false, lineageRootId = parent)
        val directory = SessionDirectory(stored = listOf(root, branch))
        val links = mutableStateOf<List<SessionForkLink>>(emptyList())
        val reads =
            ConversationReads(
                store,
                markers,
                identities = { SessionIdentityIndex.from(directory, forkLinks = links.value) },
            ) { true }
        val session =
            SessionState("draft").apply {
                botProfile = "lab"
                sessionId = "parent"
            }
        val rootResult = TaskResult(ResultSource(ResultKind.Native, "lab", "parent", "first", "A"), 1L, "完成", "first")
        val branchResult = TaskResult(ResultSource(ResultKind.Native, "lab", "child", "second", "A"), 2L, "完成", "second")
        val fresh = rootResult.copy(source = rootResult.source.copy(task = "later"))
        val visible = mutableStateOf(false)

        fun remaining() =
            store.state.value.entries
                .filter { it.unread }
                .map { it.key }
                .toSet()
        try {
            store.activate(account)
            store.publish(rootResult)
            store.publish(branchResult)
            markers.mark("lineage:$parent", true)
            markers.mark("fork:$child", true)
            val before = reads.snapshot(session, root) { true }
            assertEquals(setOf(rootResult.key, branchResult.key), before.results)
            reads.entering(session, before)
            ui.setContent { reads.AcknowledgeEntry(session, visible.value, allowed = true) }
            ui.runOnIdle {
                links.value = listOf(SessionForkLink(parent, child, "Same", "Same"))
                visible.value = true
            }
            ui.runOnIdle {
                assertEquals(setOf(rootResult.key, branchResult.key), remaining())
                assertTrue(markers.marked("lineage:$parent"))
                assertTrue(markers.marked("fork:$child"))
                val next = reads.snapshot(session, root) { true }
                assertEquals(setOf(rootResult.key), next.results)
                assertEquals(setOf(parent), next.privateScope?.sessions)
                store.publish(fresh)
                reads.entering(session, next)
            }
            ui.waitUntil(5_000) { !markers.marked("lineage:$parent") }
            assertEquals(setOf(branchResult.key, fresh.key), remaining())
            assertTrue(markers.marked("fork:$child"))
        } finally {
            store.clear()
            store.deactivate()
            app.deleteSharedPreferences(id)
        }
    }
}
