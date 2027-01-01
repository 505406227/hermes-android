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

    private fun bindActiveFill(source: PhoneAssistReplySource) {
        val field = PhoneAssist::class.java.getDeclaredField("activeReplyFill").apply { isAccessible = true }
        field.set(PhoneAssist, source)
    }

    @Test
    fun revokeFinishSyncAndStopManageActiveReplyFillLifecycle() {
        try {
            PhoneAssist.stop()
            val account = syntheticAccount("lc")
            val msg = ChatMsg(role = "assistant", parts = listOf(Part.Text("reply text")), serverId = 77L)
            val source = makeSource(account, profile = "bot-a", sessionKey = "sess-a", message = msg)
            bindActiveFill(source)
            PhoneAssist.finishReplyFill(source)

            // Detached source is no longer tracked by activeReplyFill.
            PhoneAssist.syncActiveReplyChat(account, "bot-b", "sess-b", emptyList())
            assertFalse(source.isRevoked)

            // Active source is revoked when chat switches to Bot B.
            bindActiveFill(source)
            PhoneAssist.syncActiveReplyChat(account, "bot-b", "sess-b", emptyList())
            assertTrue(source.isRevoked)

            // Explicit revokeReplyFill marks source revoked immediately.
            val source2 = makeSource(account, profile = "bot-a", sessionKey = "sess-a", message = msg)
            bindActiveFill(source2)
            PhoneAssist.revokeReplyFill(source2)
            assertTrue(source2.isRevoked)

            // stop() clears and revokes an active source.
            val source3 = makeSource(account, profile = "bot-a", sessionKey = "sess-a", message = msg)
            bindActiveFill(source3)
            PhoneAssist.stop()
            assertTrue(source3.isRevoked)
        } finally {
            PhoneAssist.stop()
        }
    }

    @Test
    fun singleSessionRevocationInvalidatesOnlyTargetSessionAndChecksLiveSessionState() {
        try {
            PhoneAssist.stop()
            val account = syntheticAccount("sess")
            val allowFill = PhoneAssistPolicy(enabled = true, read = false, fill = true)
            val reply = ChatMsg(role = "assistant", parts = listOf(Part.Text("session secret")), serverId = 12L)
            val sessionA =
                SessionState("sess-a").apply {
                    botProfile = "bot-a"
                    sessionId = profileSessionKey("bot-a", "phys-1")
                    storedSessionId = profileSessionKey("bot-a", "stored-1")
                    confirmedRealSid = "phys-real-1"
                    messages = listOf(reply)
                }
            val aliasesA = sessionA.physicalAliases()
            assertTrue("phys-1" in aliasesA)
            assertTrue("stored-1" in aliasesA)
            assertTrue("phys-real-1" in aliasesA)
            val gcSafeSource =
                PhoneAssistReplySource(
                    account = account,
                    profile = "bot-a",
                    sessionKey = sessionA.key,
                    messageServerId = reply.serverId,
                    reply = reply.plainText,
                    messageRef = WeakReference(reply),
                    sessionRef = null,
                    physicalSessionAliases = aliasesA,
                )
            assertTrue(gcSafeSource.isAuthorized(account, allowFill))
            bindActiveFill(gcSafeSource)

            // Bot B denial leaves Bot A untouched.
            PhoneAssist.revokeReplyFillForSession("bot-b", "other-key")
            PhoneAssist.revokeReplyFillForPhysicalSession("bot-b", "stored-1")
            PhoneAssist.revokeReplyFillForPhysicalSession("bot-b", "phys-real-1")
            assertFalse(gcSafeSource.isRevoked)

            // Matching stored alias revokes Bot A even when sessionRef is null (GC-proof).
            PhoneAssist.revokeReplyFillForPhysicalSession("bot-a", "stored-1")
            assertTrue(gcSafeSource.isRevoked)
            assertFalse(gcSafeSource.isAuthorized(account, allowFill))

            // Dynamic sessionRef alias matching and canonical profileSessionKey matching.
            val dynamicSession =
                SessionState(profileSessionKey("bot-a", "canon-1")).apply {
                    botProfile = "bot-a"
                    confirmedRealSid = "late-alias"
                    messages = listOf(reply)
                }
            val dynamicSource =
                PhoneAssistReplySource(
                    account = account,
                    profile = "bot-a",
                    sessionKey = dynamicSession.key,
                    messageServerId = reply.serverId,
                    reply = reply.plainText,
                    messageRef = WeakReference(reply),
                    sessionRef = WeakReference(dynamicSession),
                )
            assertTrue(dynamicSource.matchesPhysicalSession("bot-a", "canon-1"))
            assertTrue(dynamicSource.matchesPhysicalSession("bot-a", "late-alias"))
            assertFalse(dynamicSource.matchesPhysicalSession("bot-b", "late-alias"))

            // Session-key revocation (clearUnavailableHistory path) revokes matching session only.
            val sourceA2 =
                PhoneAssistReplySource(
                    account = account,
                    profile = "bot-a",
                    sessionKey = sessionA.key,
                    messageServerId = reply.serverId,
                    reply = reply.plainText,
                    messageRef = WeakReference(reply),
                    sessionRef = WeakReference(sessionA),
                    expectedHistoryEpoch = sessionA.historyEpoch,
                    expectedAccessRevision = sessionA.accessRevision,
                    physicalSessionAliases = aliasesA,
                )
            bindActiveFill(sourceA2)
            PhoneAssist.revokeReplyFillForSession("bot-a", sessionA.key)
            assertTrue(sourceA2.isRevoked)

            // Live session state guards fail closed on profile, restriction flags, epoch, access loss, or edit.
            val sourceLive =
                PhoneAssistReplySource(
                    account = account,
                    profile = "bot-a",
                    sessionKey = sessionA.key,
                    messageServerId = reply.serverId,
                    reply = reply.plainText,
                    messageRef = WeakReference(reply),
                    sessionRef = WeakReference(sessionA),
                    expectedHistoryEpoch = sessionA.historyEpoch,
                    expectedAccessRevision = sessionA.accessRevision,
                    physicalSessionAliases = aliasesA,
                )
            assertTrue(sourceLive.isAuthorized(account, allowFill))

            sessionA.botProfile = "bot-b"
            assertFalse(sourceLive.isAuthorized(account, allowFill))
            sessionA.botProfile = "bot-a"
            assertTrue(sourceLive.isAuthorized(account, allowFill))

            sessionA.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable)
            assertFalse(sourceLive.isAuthorized(account, allowFill))
            sessionA.writePolicy = SessionWritePolicy.Writable
            assertTrue(sourceLive.isAuthorized(account, allowFill))

            sessionA.directoryLegacy = true
            assertFalse(sourceLive.isAuthorized(account, allowFill))
            sessionA.directoryLegacy = false
            assertTrue(sourceLive.isAuthorized(account, allowFill))

            sessionA.hostedRoomKey = "room-1"
            assertFalse(sourceLive.isAuthorized(account, allowFill))
            sessionA.hostedRoomKey = null
            assertTrue(sourceLive.isAuthorized(account, allowFill))

            sessionA.previewUnavailable = true
            assertFalse(sourceLive.isAuthorized(account, allowFill))
            sessionA.previewUnavailable = false
            assertTrue(sourceLive.isAuthorized(account, allowFill))

            sessionA.awaitingEarlierReply = true
            sessionA.cachedPreview = listOf(reply)
            assertTrue(sessionA.showingPreview)
            assertFalse(sourceLive.isAuthorized(account, allowFill))
            sessionA.awaitingEarlierReply = false
            sessionA.cachedPreview = emptyList()
            assertTrue(sourceLive.isAuthorized(account, allowFill))

            sessionA.historyEpoch++
            assertFalse(sourceLive.isAuthorized(account, allowFill))
            sessionA.historyEpoch--
            assertTrue(sourceLive.isAuthorized(account, allowFill))

            sessionA.messages = emptyList()
            assertFalse(sourceLive.isAuthorized(account, allowFill))
            sessionA.messages = listOf(reply)
            assertTrue(sourceLive.isAuthorized(account, allowFill))

            // Real accessRevision bump via holdForAccessLoss() permanently invalidates the captured source.
            sessionA.holdForAccessLoss()
            assertFalse(sourceLive.isAuthorized(account, allowFill))
        } finally {
            PhoneAssist.stop()
        }
    }
}
