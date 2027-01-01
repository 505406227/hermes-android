package app.hermes.android

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.ref.WeakReference
import java.util.UUID

class PhoneAssistReplySourceTest {
    private fun syntheticAccount(name: String): DashboardAccount {
        val origin = "https://synth-$name-${UUID.randomUUID()}.invalid".toHttpUrl()
        val identity = NativeAccountIdentity("synth-$name", "synthetic")
        val transport =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    Response
                        .Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(503)
                        .message("Offline synthetic")
                        .body("{}".toResponseBody("application/json".toMediaType()))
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

                override fun write(credentials: NativeCredentials?) = error("Must not persist")
            }
        val api = Api(origin, transport, HermesNativeAuth(origin, transport, creds))
        val scope = AccountStorageScope.forAccount(origin, identity)
        return DashboardAccount(api, scope, identity.userId)
    }

    private fun makeSource(
        account: DashboardAccount,
        profile: String = "bot-a",
        sessionKey: String = "sess-a",
        message: ChatMsg = ChatMsg(role = "assistant", parts = listOf(Part.Text("private reply")), serverId = 42L),
    ): PhoneAssistReplySource =
        PhoneAssistReplySource(
            account = account,
            profile = profile,
            sessionKey = sessionKey,
            messageServerId = message.serverId,
            reply = message.plainText,
            messageRef = WeakReference(message),
        )

    @Test
    fun policyRejectsManualFillWithoutActiveSource() {
        val allowFill = PhoneAssistPolicy(enabled = true, read = false, fill = true)
        assertFalse(allowFill.permits(PhoneAssistPage.Pick("hello", replySource = null)))

        val account = syntheticAccount("pol")
        val source = makeSource(account)
        assertTrue(allowFill.permits(PhoneAssistPage.Pick("hello", replySource = source)))
        source.revoke()
        assertFalse(allowFill.permits(PhoneAssistPage.Pick("hello", replySource = source)))
    }

    @Test
    fun authorizationFailsOnAccountSwitchPolicyRevokeGrantRevokeAndRegrant() {
        val accountA = syntheticAccount("a")
        val accountB = syntheticAccount("b")
        val grants = PhoneProfileGrants()
        val msg = ChatMsg(role = "assistant", parts = listOf(Part.Text("private reply")), serverId = 42L)
        val source =
            PhoneAssistReplySource(
                account = accountA,
                profile = "bot-a",
                sessionKey = "sess-a",
                messageServerId = msg.serverId,
                reply = msg.plainText,
                profileAccess = grants.capture("bot-a"),
                messageRef = WeakReference(msg),
            )
        val allowFill = PhoneAssistPolicy(enabled = true, read = false, fill = true)

        assertTrue(source.isAuthorized(accountA, allowFill))
        assertFalse(source.isAuthorized(accountB, allowFill))
        assertFalse(source.isAuthorized(null, allowFill))
        assertFalse(source.isAuthorized(accountA, allowFill.copy(fill = false)))
        assertFalse(source.isAuthorized(accountA, allowFill.copy(enabled = false)))

        grants.restrict(listOf("bot-b"))
        assertFalse(source.isAuthorized(accountA, allowFill))

        // Even if Bot A is re-granted later, the old captured grant stays revoked.
        grants.retain(listOf("bot-a", "bot-b"))
        assertFalse(source.isAuthorized(accountA, allowFill))

        // Default gateway-captured access works and stays distinct from unrelated profiles.
        assertTrue(makeSource(accountA).isAuthorized(accountA, allowFill))
    }

    @Test
    fun authorizationFailsWhenAuthenticationGenerationChanges() {
        val account = syntheticAccount("auth")
        val original = account.api.nativeGateway.authenticationGeneration
        val staleSource =
            PhoneAssistReplySource(
                account = account,
                profile = "bot-a",
                sessionKey = "sess-a",
                messageServerId = 1L,
                reply = "secret",
                authentication = original - 1L,
            )
        assertFalse(staleSource.isAuthorized(account, PhoneAssistPolicy(enabled = true, read = false, fill = true)))
    }

    @Test
    fun ticketsForgetPreservesActiveSourceWhileRevokeAndReplaceInvalidate() {
        var now = 100L
        val tickets = PhoneAssistTickets { now }
        val account = syntheticAccount("tkt")
        val sourceA = makeSource(account, profile = "bot-a", sessionKey = "sess-a")

        val tokenA = tickets.issue(PhoneAssistPage.Pick(sourceA.reply, replySource = sourceA))
        assertNotNull(tickets.get(tokenA))

        // Simulates PhoneAssistActivity finishing after handing the source to PhoneAssistService.
        tickets.forget(tokenA)
        assertNull(tickets.get(tokenA))
        assertFalse(sourceA.isRevoked)

        // Revoking the source while the ticket is open clears the ticket and marks source revoked.
        val tokenA2 = tickets.issue(PhoneAssistPage.Pick(sourceA.reply, replySource = sourceA))
        tickets.revokeReplyFill(sourceA)
        assertTrue(sourceA.isRevoked)
        assertNull(tickets.get(tokenA2))

        // Issuing a replacement ticket revokes the previous unstarted source.
        val sourceB = makeSource(account, profile = "bot-b", sessionKey = "sess-b")
        val sourceC = makeSource(account, profile = "bot-c", sessionKey = "sess-c")
        val tokenB = tickets.issue(PhoneAssistPage.Pick(sourceB.reply, replySource = sourceB))
        val tokenC = tickets.issue(PhoneAssistPage.Pick(sourceC.reply, replySource = sourceC))
        assertTrue(sourceB.isRevoked)
        assertNull(tickets.get(tokenB))
        assertFalse(sourceC.isRevoked)
        assertSame(sourceC, (tickets.get(tokenC) as PhoneAssistPage.Pick).replySource)

        // Policy restriction clears and revokes.
        tickets.restrict(PhoneAssistPolicy(enabled = true, read = true, fill = false))
        assertTrue(sourceC.isRevoked)
        assertNull(tickets.get(tokenC))

        // Expiry revokes source.
        val sourceD = makeSource(account, profile = "bot-d", sessionKey = "sess-d")
        val tokenD = tickets.issue(PhoneAssistPage.Pick(sourceD.reply, replySource = sourceD))
        now += 10 * 60_000L
        assertNull(tickets.get(tokenD))
        assertTrue(sourceD.isRevoked)
    }

    @Test
    fun matchesChatAndMessageSurviveOrdinaryBackgroundingAndRejectChanges() {
        val accountA = syntheticAccount("mc")
        val msg = ChatMsg(role = "assistant", parts = listOf(Part.Text("bot a answer")), serverId = 99L)
        val source = makeSource(accountA, profile = "bot-a", sessionKey = "sess-a", message = msg)

        // Same chat and message (ordinary target app switch / refreshed identical copy).
        val copy = ChatMsg(role = "assistant", parts = listOf(Part.Text("bot a answer")), serverId = 99L)
        assertTrue(source.matchesChat(accountA, "bot-a", "sess-a"))
        assertTrue(source.matchesMessage(listOf(copy)))

        // Switch to Bot B or different session fails.
        assertFalse(source.matchesChat(accountA, "bot-b", "sess-a"))
        assertFalse(source.matchesChat(accountA, "bot-a", "sess-b"))
        assertFalse(source.matchesChat(null, "bot-a", "sess-a"))

        // Message edited or removed fails.
        val edited = ChatMsg(role = "assistant", parts = listOf(Part.Text("different text")), serverId = 99L)
        assertFalse(source.matchesMessage(listOf(edited)))
        assertFalse(source.matchesMessage(emptyList()))
    }

    @Test
    fun matchesLocalAndWorkgroupMessagesAccurately() {
        val account = syntheticAccount("lwg")
        val localMsg = ChatMsg(role = "assistant", parts = listOf(Part.Text("local reply")), serverId = null)
        val localSource = makeSource(account, message = localMsg)
        assertTrue(localSource.matchesMessage(listOf(localMsg)))
        val distinctCopy = ChatMsg(role = "assistant", parts = listOf(Part.Text("local reply")), serverId = null)
        assertFalse(localSource.matchesMessage(listOf(distinctCopy)))
        val editedLocal = ChatMsg(role = "assistant", parts = listOf(Part.Text("changed")), serverId = null)
        assertFalse(localSource.matchesMessage(listOf(editedLocal)))

        val proposal =
            "~~~mo-workroom\n" +
                "{\"project\":\"样例项目\",\"stage\":\"requirements\",\"brief\":\"确认交付范围\"}\n" +
                "~~~"
        val wgMsg = ChatMsg(role = "assistant", parts = listOf(Part.Text(proposal)), serverId = 55L)
        val readable = wgMsg.workgroupMessageAction()?.readableBody
        assertNotNull(readable)
        val wgSource =
            PhoneAssistReplySource(
                account = account,
                profile = "bot-a",
                sessionKey = "sess-a",
                messageServerId = wgMsg.serverId,
                reply = readable!!,
                messageRef = WeakReference(wgMsg),
                allowWorkgroupBody = true,
            )
        assertTrue(wgSource.matchesMessage(listOf(wgMsg)))
        val rawSource =
            PhoneAssistReplySource(
                account = account,
                profile = "bot-a",
                sessionKey = "sess-a",
                messageServerId = wgMsg.serverId,
                reply = readable,
                messageRef = WeakReference(wgMsg),
                allowWorkgroupBody = false,
            )
        assertFalse(rawSource.matchesMessage(listOf(wgMsg)))
    }

    @Test
    fun restoreReplyFillReArmsSyncAndRejectsRevokedSources() {
        try {
            PhoneAssist.stop()
            val account = syntheticAccount("rst")
            val msg = ChatMsg(role = "assistant", parts = listOf(Part.Text("reply text")), serverId = 77L)
            val source = makeSource(account, profile = "bot-a", sessionKey = "sess-a", message = msg)
            assertTrue(PhoneAssist.restoreReplyFill(source))
            PhoneAssist.finishReplyFill(source)

            // While detached, sync cannot see source until restoreReplyFill re-arms it (M1).
            PhoneAssist.syncActiveReplyChat(account, "bot-b", "sess-b", emptyList())
            assertFalse(source.isRevoked)

            // Restoring re-arms syncActiveReplyChat so switching to Bot B revokes source.
            assertTrue(PhoneAssist.restoreReplyFill(source))
            PhoneAssist.syncActiveReplyChat(account, "bot-b", "sess-b", emptyList())
            assertTrue(source.isRevoked)

            // Revoked sources cannot be restored.
            assertFalse(PhoneAssist.restoreReplyFill(source))

            // stop() clears and revokes an active restored source.
            val source2 = makeSource(account, profile = "bot-a", sessionKey = "sess-a", message = msg)
            assertTrue(PhoneAssist.restoreReplyFill(source2))
            PhoneAssist.stop()
            assertTrue(source2.isRevoked)
        } finally {
            PhoneAssist.stop()
        }
    }
}
