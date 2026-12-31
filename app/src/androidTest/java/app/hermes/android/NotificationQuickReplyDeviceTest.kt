package app.hermes.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import androidx.compose.runtime.MutableState
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * End-to-end API 34 instrumentation tests for notification inline quick replies through the real
 * production `Notification.Action` / `RemoteInput` -> `PendingIntent.send()` -> Android AMS ->
 * `NotificationQuickReplyReceiver.onReceive` -> `goAsync()` -> `NotificationManager` path.
 *
 * Uses isolated synthetic accounts/channels/tags, saves & restores `DashboardSessions.account` and
 * `NotificationQuickReplySupport.customSender`, revokes only its own issued nonces, and waits
 * deterministically on real `NotificationManager.activeNotifications` updates.
 */
@RunWith(AndroidJUnit4::class)
class NotificationQuickReplyDeviceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val manager: NotificationManager = context.getSystemService(NotificationManager::class.java)
    private val createdPrefNames = mutableSetOf<String>()
    private val createdEvidenceDirs = mutableSetOf<File>()
    private val postedNotifications = mutableListOf<Pair<String, Int>>()
    private val issuedNonces = mutableListOf<String>()

    @Before
    fun setUp() {
        runShell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        manager.createNotificationChannel(
            NotificationChannel(ResultReminders.CHANNEL, "任务完成通知", NotificationManager.IMPORTANCE_DEFAULT).apply {
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            },
        )
        assertTrue(
            "ResultReminders notification channel must be enabled on API 34 AVD",
            awaitCondition { notificationAvailable(context, ResultReminders.CHANNEL) },
        )
    }

    @After
    fun tearDown() {
        val nonceStore = NotificationQuickReplySupport.nonceStore(context)
        issuedNonces.forEach { nonce ->
            try {
                nonceStore.revoke(nonce)
            } catch (_: Exception) {
            }
        }
        issuedNonces.clear()
        postedNotifications.forEach { (tag, id) ->
            try {
                manager.cancel(tag, id)
            } catch (_: Exception) {
            }
        }
        postedNotifications.clear()
        createdPrefNames.forEach { context.deleteSharedPreferences(it) }
        createdPrefNames.clear()
        createdEvidenceDirs.forEach { dir ->
            try {
                dir.deleteRecursively()
            } catch (_: Exception) {
            }
        }
        createdEvidenceDirs.clear()
    }

    private fun runShell(command: String) {
        ParcelFileDescriptor
            .AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes() }
            .let { Unit }
    }

    private fun awaitCondition(
        timeoutMs: Long = 5_000L,
        predicate: () -> Boolean,
    ): Boolean {
        val deadlineMs = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadlineMs) {
            if (predicate()) return true
            Thread.sleep(50L)
        }
        return predicate()
    }

    private fun syntheticAccount(
        userId: String = UUID.randomUUID().toString(),
        profiles: Set<String> = setOf("default"),
    ): DashboardAccount {
        val origin = "https://quick-reply-test.invalid/".toHttpUrl()
        val identity = NativeAccountIdentity(userId, "test")
        val profileArray = profiles.joinToString(",") { """{"name":"$it"}""" }
        val primary = profiles.first()
        val transport =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val path = chain.request().url.encodedPath
                    val json =
                        when {
                            path == "/api/profiles/active" || path == "/api/profile" ->
                                """{"current":"$primary","active":"$primary"}"""
                            path == "/api/profiles" ->
                                """{"profiles":[$profileArray]}"""
                            else -> error("Unexpected synthetic quick-reply request: $path")
                        }
                    Response
                        .Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(json.toResponseBody("application/json".toMediaType()))
                        .build()
                }.build()
        val creds =
            object : NativeCredentialStore {
                private val current =
                    NativeCredentials(
                        accessToken = UUID.randomUUID().toString(),
                        refreshToken = UUID.randomUUID().toString(),
                        expiresAtSeconds = System.currentTimeMillis() / 1000 + 3600L,
                        userId = identity.userId,
                        provider = identity.provider,
                    )

                override fun read() = current

                override fun write(credentials: NativeCredentials?) = error("Synthetic test must not persist credentials")
            }
        val api = Api(origin, transport, HermesNativeAuth(origin, transport, creds))
        api.nativeGateway.activatePhoneAccess(true)
        val scope = AccountStorageScope.forAccount(origin, identity)
        createdPrefNames += scope.chatFile
        createdEvidenceDirs += File(context.filesDir, "delivery-evidence/${phoneTextDigest(scope.key)}")
        return DashboardAccount(api, scope, identity.userId)
    }

    private fun withBoundAccount(
        account: DashboardAccount?,
        sender: QuickReplySender?,
        block: () -> Unit,
    ) {
        val sessions = DashboardSessions.get(context)
        val stateField =
            DashboardSessions::class.java
                .getDeclaredField("account\$delegate")
                .apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        val accountState = stateField.get(sessions) as MutableState<DashboardAccount?>
        var previousAccount: DashboardAccount? = null
        val previousSender = NotificationQuickReplySupport.customSender
        instrumentation.runOnMainSync {
            previousAccount = accountState.value
            accountState.value = account
        }
        NotificationQuickReplySupport.customSender = sender
        try {
            block()
        } finally {
            NotificationQuickReplySupport.customSender = previousSender
            instrumentation.runOnMainSync {
                accountState.value = previousAccount
            }
        }
    }

    private fun issueAction(
        account: DashboardAccount,
        profile: String,
        sessionId: String,
        tag: String,
        notifId: Int,
        requestCode: Int,
    ): Notification.Action {
        postedNotifications += tag to notifId
        val (action, nonce) =
            NotificationQuickReplySupport.buildQuickReplyActionWithNonce(
                context = context,
                binding =
                    QuickReplyBinding(
                        accountKeyHash = externalHandoffAccountHash(account.storage.identity),
                        origin = account.api.origin.toString(),
                        profile = profile,
                        sessionId = sessionId,
                        notificationTag = tag,
                        notificationId = notifId,
                        requestCode = requestCode,
                    ),
            )
        issuedNonces += nonce
        return action
    }

    private fun sendQuickReplyAction(
        action: Notification.Action,
        replyText: String,
    ) {
        val fillIn = Intent()
        val results = Bundle().apply { putCharSequence(KEY_NOTIFICATION_QUICK_REPLY_TEXT, replyText) }
        RemoteInput.addResultsToIntent(requireNotNull(action.remoteInputs), fillIn, results)
        action.actionIntent.send(context, 0, fillIn)
    }

    private fun notificationText(sbn: StatusBarNotification): String =
        sbn.notification.extras
            .getCharSequence(Notification.EXTRA_TEXT)
            ?.toString()
            .orEmpty()

    private fun awaitNotification(
        tag: String,
        notifId: Int,
        predicate: (String) -> Boolean,
    ): StatusBarNotification {
        var found: StatusBarNotification? = null
        val ok =
            awaitCondition {
                val match =
                    manager.activeNotifications.firstOrNull {
                        it.tag == tag && it.id == notifId && predicate(notificationText(it))
                    }
                if (match != null) {
                    found = match
                    true
                } else {
                    false
                }
            }
        assertTrue("Expected notification ($tag, $notifId) matching predicate", ok)
        return checkNotNull(found)
    }

    @Test
    fun validActionDispatchesOnceThroughReceiverAndRejectsReplay() {
        val account = syntheticAccount(profiles = setOf("default"))
        val sessionId = "sess-${UUID.randomUUID()}"
        val tag = "qr-ok-${UUID.randomUUID()}"
        val notifId = 41101
        val recorded = CopyOnWriteArrayList<Triple<String, String, String>>()
        val sender = QuickReplySender { profile, sid, text -> recorded += Triple(profile, sid, text) }

        withBoundAccount(account, sender) {
            val action = issueAction(account, "default", sessionId, tag, notifId, requestCode = 7201)
            sendQuickReplyAction(action, "收到，马上处理")
            awaitNotification(tag, notifId) { it == "已发送快捷回复" }
            assertEquals(listOf(Triple("default", sessionId, "收到，马上处理")), recorded)

            // Replay exact same PendingIntent / nonce through AMS; must reject without re-sending.
            sendQuickReplyAction(action, "收到，马上处理")
            val replayed = awaitNotification(tag, notifId) { it.contains("已失效") || it.contains("已使用") }
            assertFalse(notificationText(replayed).contains("已发送"))
            assertEquals(1, recorded.size)
        }
    }

    @Test
    fun accountAndBotSwitchRejectStaleActionWithoutSendingToNewTarget() {
        val accountA = syntheticAccount(profiles = setOf("alpha"))
        val accountB = syntheticAccount(profiles = setOf("alpha"))
        val sessionA = "sess-a-${UUID.randomUUID()}"
        val tagAcct = "qr-acct-${UUID.randomUUID()}"
        val notifAcct = 41102
        val recorded = CopyOnWriteArrayList<Triple<String, String, String>>()
        val sender = QuickReplySender { profile, sid, text -> recorded += Triple(profile, sid, text) }

        // Subcase A: action issued for accountA must be rejected after switching to accountB.
        val staleAccountAction = issueAction(accountA, "alpha", sessionA, tagAcct, notifAcct, requestCode = 7202)
        withBoundAccount(accountB, sender) {
            sendQuickReplyAction(staleAccountAction, "should-not-cross-account")
            val notice = awaitNotification(tagAcct, notifAcct) { it.contains("已拒绝") }
            assertFalse(notificationText(notice).contains("已发送"))
            assertTrue(recorded.isEmpty())
            val slotB = localSessionSlot("alpha", sessionA, localArchive = false)
            assertEquals("", ComposerDraftStore(context, accountB.storage).read(slotB))
        }

        // Subcase B: action issued for bot "alpha" must be rejected when active account only allows "beta".
        val betaOnlyAccount = syntheticAccount(profiles = setOf("beta"))
        val tagBot = "qr-bot-${UUID.randomUUID()}"
        val notifBot = 41103
        runBlocking {
            assertEquals(
                listOf("beta"),
                betaOnlyAccount.api.nativeGateway
                    .profileDirectory()
                    .profiles,
            )
        }
        val staleBotAction = issueAction(betaOnlyAccount, "alpha", "sess-b-${UUID.randomUUID()}", tagBot, notifBot, requestCode = 7203)
        withBoundAccount(betaOnlyAccount, sender) {
            sendQuickReplyAction(staleBotAction, "should-not-cross-bot")
            val notice = awaitNotification(tagBot, notifBot) { it.contains("已拒绝") }
            assertFalse(notificationText(notice).contains("已发送"))
            assertTrue(recorded.isEmpty())
        }
    }

    @Test
    fun preSendFailureThroughReceiverPreservesDraftAndPostsReturnIntentWithoutRetrying() {
        val account = syntheticAccount(profiles = setOf("default"))
        val sessionId = "sess-${UUID.randomUUID()}"
        val slot = localSessionSlot("default", sessionId, localArchive = false)
        val tag = "qr-fail-${UUID.randomUUID()}"
        val notifId = 41104
        val unsentText = "保留这段未发送回复"
        val recorded = CopyOnWriteArrayList<Triple<String, String, String>>()
        val sender =
            QuickReplySender { profile, sid, text ->
                recorded += Triple(profile, sid, text)
                throw QuickReplyDeferredToSessionException("原会话排队已暂停，原文已保留在原会话草稿")
            }

        runBlocking {
            assertEquals(
                listOf("default"),
                account.api.nativeGateway
                    .profileDirectory()
                    .profiles,
            )
        }
        withBoundAccount(account, sender) {
            val action = issueAction(account, "default", sessionId, tag, notifId, requestCode = 7204)
            sendQuickReplyAction(action, unsentText)
            val failureNotice = awaitNotification(tag, notifId) { it.contains("原文已保留") }
            assertNotNull("Failure notification must attach return PendingIntent", failureNotice.notification.contentIntent)
            assertEquals(1, recorded.size)
            val draftStore = ComposerDraftStore(context, account.storage)
            assertTrue("External quick-reply draft must be absorbable", draftStore.absorbExternalDrafts(slot))
            assertTrue("Draft must retain unsent quick reply text", draftStore.read(slot).contains(unsentText))
        }
    }

    @Test
    fun unauthenticatedBroadcastThroughReceiverPostsRejectionWithoutDispatching() {
        val orphanAccount = syntheticAccount(profiles = setOf("default"))
        val tag = "qr-unauth-${UUID.randomUUID()}"
        val notifId = 41105
        val recorded = CopyOnWriteArrayList<Triple<String, String, String>>()
        val sender = QuickReplySender { profile, sid, text -> recorded += Triple(profile, sid, text) }
        val action = issueAction(orphanAccount, "default", "sess-${UUID.randomUUID()}", tag, notifId, requestCode = 7205)

        withBoundAccount(null, sender) {
            sendQuickReplyAction(action, "no-account")
            val rejected = awaitNotification(tag, notifId) { it.contains("已拒绝") }
            assertFalse(notificationText(rejected).contains("已发送"))
            assertTrue(recorded.isEmpty())
        }
    }
}
