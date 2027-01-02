package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UnwireParityAndSecurityTest {
    // ------------------------------------------------------------------------
    // 4A. ApprovalCard / nativeApproval / approval.respond (always + reason + sandbox fields)
    // ------------------------------------------------------------------------

    @Test
    fun approvalParsesPermanentFlagAndSandboxFieldsAndEnforcesAlwaysGating() {
        val contract = NativeChatContract.SessionAuthority
        val payload =
            JSONObject()
                .put("prompt_id", "apr-1")
                .put("command", "curl https://api.example.com")
                .put("description", "Allow outbound network access")
                .put("choices", JSONArray(listOf("once", "session", "always", "deny")))
                .put("allow_permanent", true)
                .put("kind", "network")
                .put("host", "api.example.com")
                .put("access", "read_write")
                .put("risk", "high: sends data outside sandbox")
                .put("tool_name", "terminal")

        val info = requireNotNull(nativeApproval(payload))
        val part = info.toPart()
        assertTrue(part.allowPermanent)
        assertEquals("network", part.kind)
        assertEquals("api.example.com", part.host)
        assertEquals("read_write", part.access)
        assertEquals("terminal", part.toolName)
        assertTrue(part.risk.orEmpty().contains("high"))
        assertTrue(part.canRespond("always", contract))
        assertTrue(part.canRespond("deny", contract))
        assertTrue(part.canRespond("once", contract))
        assertTrue(part.canRespond("session", contract))

        val badges = formatApprovalSandboxBadges(part)
        assertTrue(badges.any { it.first == "读写" && it.second == HermesBadgeTone.Warning })
        assertTrue(badges.any { it.first == "高风险" && it.second == HermesBadgeTone.Danger })

        // Without allow_permanent == true, "always" remains strictly blocked
        val noPermanent =
            requireNotNull(
                nativeApproval(JSONObject(payload.toString()).put("allow_permanent", false)),
            ).toPart()
        assertFalse(noPermanent.allowPermanent)
        assertFalse(noPermanent.canRespond("always", contract))

        // Upstream OpenRPC contract: access without path and network without host are rejected
        assertNull(nativeApproval(JSONObject(payload.toString()).removeAndReturn("host")))
        assertNull(
            nativeApproval(
                JSONObject()
                    .put("prompt_id", "apr-access-bad")
                    .put("choices", JSONArray(listOf("once", "deny")))
                    .put("kind", "access"),
            ),
        )
    }

    @Test
    fun approvalRespondAllowsOptionalDenialReasonInChatCallGate() {
        val withReason =
            JSONObject()
                .put("session_id", "s-1")
                .put("prompt_id", "apr-1")
                .put("execution_generation", 2)
                .put("choice", "deny")
                .put("reason", "Do not contact production endpoint")
        assertFalse(chatCallAllowed(NativeChatContract.SessionAuthority, "approval.respond", withReason))
        val canonical = JSONObject(withReason.toString()).removeAndReturn("reason")
        assertTrue(chatCallAllowed(NativeChatContract.SessionAuthority, "approval.respond", canonical))

        val plainWithReason =
            JSONObject()
                .put("session_id", "s-1")
                .put("request_id", "apr-1")
                .put("choice", "deny")
                .put("reason", "Rejected by user")
        assertTrue(chatCallAllowed(NativeChatContract.PlainDesktop, "approval.respond", plainWithReason))

        val oversizedReason = JSONObject(withReason.toString()).put("reason", "x".repeat(501))
        assertFalse(chatCallAllowed(NativeChatContract.SessionAuthority, "approval.respond", oversizedReason))
        assertFalse(
            chatCallAllowed(
                NativeChatContract.PlainDesktop,
                "approval.respond",
                JSONObject(plainWithReason.toString()).put("reason", "x".repeat(501)),
            ),
        )
        assertFalse(
            chatCallAllowed(
                NativeChatContract.PlainDesktop,
                "approval.respond",
                JSONObject(plainWithReason.toString()).put("choice", "once"),
            ),
        )
    }

    @Test
    fun desktopDenialIncludesOnlyTheApprovedReasonAndExactIdentity() =
        runBlocking {
            val wire =
                AuthoritySocketFixture { method, params ->
                    assertEquals("approval.respond", method)
                    assertEquals(setOf("profile", "session_id", "request_id", "choice", "reason"), params.keys().asSequence().toSet())
                    assertEquals("default", params.getString("profile"))
                    assertEquals("a", params.getString("session_id"))
                    assertEquals("apr-1", params.getString("request_id"))
                    assertEquals("deny", params.getString("choice"))
                    assertEquals("Do not delete temp dir", params.getString("reason"))
                    JSONObject().put("resolved", 1)
                }
            val conn = wire.attach(sessionAuthority = false)
            try {
                val card = Part.Approval("apr-1", "delete", "Dangerous action", listOf("once", "deny"), kind = "access", path = "/tmp/demo")
                assertEquals(NativeChatContract.PlainDesktop, conn.contract)
                assertEquals(NativePromptStatus.Resolved, conn.respondNativeApproval("a", null, card, "deny", "  Do not delete temp dir  "))
                assertTrue(runCatching { conn.respondNativeApproval("a", null, card, "once", "No") }.isFailure)
                assertTrue(runCatching { conn.respondNativeApproval("a", null, card.copy(kind = null), "deny", "No") }.isFailure)
                assertEquals(listOf("session.resume", "approval.respond"), wire.methods)
            } finally {
                conn.close()
            }
        }

    @Test
    fun respondNativeApprovalWithReasonValidatesSessionAuthorityContract() =
        runBlocking {
            val captured = mutableListOf<JSONObject>()
            var nextReply = JSONObject().put("prompt_id", "apr-1").put("status", "resolved")
            val fixture =
                AuthoritySocketFixture { method, params ->
                    assertEquals("approval.respond", method)
                    captured.add(params)
                    nextReply
                }
            val conn = fixture.attach()
            try {
                val prompt =
                    Part.Approval(
                        requestId = "apr-1",
                        command = "rm -rf /tmp/demo",
                        description = "Dangerous action",
                        choices = listOf("once", "deny"),
                    )
                val rejected =
                    runCatching {
                        conn.respondNativeApproval("a", 4L, prompt, "deny", "Do not send this to a canonical session")
                    }
                assertTrue(rejected.exceptionOrNull() is IllegalArgumentException)
                assertTrue(captured.isEmpty())
                val resolved =
                    conn.respondNativeApproval(
                        sessionId = "a",
                        generation = 4L,
                        prompt = prompt,
                        choice = "deny",
                    )
                assertEquals(NativePromptStatus.Resolved, resolved)
                assertEquals(
                    setOf("profile", "session_id", "execution_generation", "prompt_id", "choice"),
                    captured
                        .last()
                        .keys()
                        .asSequence()
                        .toSet(),
                )
                assertEquals("default", captured.last().getString("profile"))
                assertEquals("a", captured.last().getString("session_id"))
                assertEquals(4L, captured.last().getLong("execution_generation"))
                assertEquals("apr-1", captured.last().getString("prompt_id"))
                assertFalse(captured.last().has("reason"))
                assertEquals("deny", captured.last().getString("choice"))

                nextReply = JSONObject().put("prompt_id", "apr-1").put("status", "already_resolved")
                assertEquals(
                    NativePromptStatus.AlreadyResolved,
                    conn.respondNativeApproval(
                        sessionId = "a",
                        generation = 4L,
                        prompt = prompt,
                        choice = "deny",
                    ),
                )

                assertFalse(prompt.offersDenialReason(NativeChatContract.SessionAuthority))
                assertFalse(prompt.offersDenialReason(NativeChatContract.PlainDesktop))
                assertTrue(prompt.copy(kind = "network").offersDenialReason(NativeChatContract.PlainDesktop))
                assertFalse(prompt.copy(kind = "access").offersDenialReason(NativeChatContract.SessionAuthority))
                val previous = captured.size
                val refused =
                    runCatching {
                        conn.respondNativeApproval("a", 4L, prompt, "deny") { error("grant changed") }
                    }.exceptionOrNull()
                assertTrue(refused != null)
                assertEquals(previous, captured.size)

                for ((name, value) in listOf("session_id" to "b", "execution_generation" to 9L, "request_id" to "apr-2", "ok" to false)) {
                    nextReply = JSONObject().put("prompt_id", "apr-1").put("status", "resolved").put(name, value)
                    val bad = runCatching { conn.respondNativeApproval("a", 4L, prompt, "deny") }.exceptionOrNull()
                    assertTrue("foreign reply for $name", bad is ApiException && bad.maybeAccepted)
                }
                // Malformed reply lacking prompt_id / status MUST fail closed (never silently return Resolved)
                nextReply = JSONObject().put("resolved", true)
                val malformed =
                    runCatching {
                        conn.respondNativeApproval(
                            sessionId = "a",
                            generation = 4L,
                            prompt = prompt,
                            choice = "deny",
                        )
                    }.exceptionOrNull()
                assertTrue(malformed is ApiException && malformed.maybeAccepted)
            } finally {
                conn.close()
            }
        }

    // ------------------------------------------------------------------------
    // 4B. NativeAttachmentUpload: media.attach_bytes (audio/video) & pdf.attach (PDF)
    // ------------------------------------------------------------------------

    @Test
    fun attachmentStagingRoutesMediaToMediaAttachBytesAndPdfToPdfAttach() =
        runBlocking {
            val audio = ComposerAttachment("aud1", "voice.mp3", "audio/mpeg", 16)
            val video = ComposerAttachment("vid1", "clip.mp4", "video/mp4", 20)
            val pdf = ComposerAttachment("pdf1", "report.pdf", "application/pdf", 24)
            assertEquals("media.attach_bytes", attachmentUploadMethod(audio))
            assertEquals("media.attach_bytes", attachmentUploadMethod(video))
            assertEquals("pdf.attach", attachmentUploadMethod(pdf))

            val seenMethods = mutableListOf<Pair<String, JSONObject>>()
            val checkpoint =
                NativeCheckpoint(
                    attachments = listOf(audio, video, pdf),
                    uploads = NativeUploadState(owner = NativeUploadOwner("acct", "rose")),
                )
            val staged =
                checkpoint.stageAttachments(
                    sessionId = "sess-1",
                    rpc = { method, params ->
                        seenMethods.add(method to params)
                        assertTrue(
                            "chatCallAllowed must accept $method",
                            chatCallAllowed(NativeChatContract.SessionAuthority, method, params),
                        )
                        when (method) {
                            "media.attach_bytes" -> {
                                val fn = params.getString("filename")
                                val ext = fn.substringAfterLast('.')
                                val mime = if (ext == "mp3") "audio/mpeg" else "video/mp4"
                                JSONObject().put("attached", true).put("path", "/cache/clip_01234567.$ext").put("mime", mime)
                            }
                            "pdf.attach" ->
                                JSONObject()
                                    .put("attached", true)
                                    .put("filename", "report.pdf")
                                    .put("pages_attached", 2)
                                    .put("count", 2)
                                    .put("text", "Rendered 2 pages")
                                    .put(
                                        "pages",
                                        JSONArray()
                                            .put(JSONObject().put("page", 1).put("path", "/cache/report_p1.png"))
                                            .put(JSONObject().put("page", 2).put("path", "/cache/report_p2.png")),
                                    )
                            else -> error("Unexpected RPC $method")
                        }
                    },
                    read = { item -> ByteArray(item.size.toInt()) { 0x25 } },
                    retry = null,
                    save = { true },
                    allowUpload = { true },
                )

            assertEquals(listOf("media.attach_bytes", "media.attach_bytes", "pdf.attach"), seenMethods.map { it.first })
            assertEquals(3, staged.uploads.receipts.size)

            // Verify checkpoint JSON round-trip preserves rendered PDF page paths
            val decoded = NativeUploadState.decode(JSONObject().put("uploads", staged.uploads.encode()))
            assertEquals(listOf("/cache/report_p1.png", "/cache/report_p2.png"), decoded.receipts[2].mediaPaths)

            // Verify prompt.submit emits media attachments + both rendered PDF pages
            val submit = staged.submitParams("sess-1", "Please analyze", "sub-1", batch = false)
            val attachments = submit.getJSONArray("attachments")
            assertEquals(4, attachments.length())
            assertEquals("audio/mpeg", attachments.getJSONObject(0).getString("mime"))
            assertEquals("video/mp4", attachments.getJSONObject(1).getString("mime"))
            assertEquals("/cache/report_p1.png", attachments.getJSONObject(2).getString("path"))
            assertEquals("/cache/report_p2.png", attachments.getJSONObject(3).getString("path"))
            assertTrue(chatCallAllowed(NativeChatContract.SessionAuthority, "prompt.submit", submit))
        }

    @Test
    fun pdfAttachFallsBackToFileAttachOnlyOnMethodNotFound() =
        runBlocking {
            val pdf = ComposerAttachment("pdf2", "legacy.pdf", "application/pdf", 12)
            val methods = mutableListOf<String>()
            val staged =
                NativeCheckpoint(attachments = listOf(pdf)).stageAttachments(
                    sessionId = "sess-2",
                    rpc = { method, _ ->
                        methods.add(method)
                        if (method == "pdf.attach") {
                            throw NativeGatewayRpcException(-32601, "method_not_found")
                        }
                        JSONObject().put("attached", true).put("ref_text", "@file:legacy.pdf")
                    },
                    read = { ByteArray(12) { 1 } },
                    retry = null,
                    save = { true },
                    allowUpload = { true },
                )
            assertEquals(listOf("pdf.attach", "file.attach"), methods)
            assertEquals(
                "@file:legacy.pdf",
                staged.uploads.receipts
                    .single()
                    .reference,
            )
        }

    @Test
    fun attachmentStagingRejectsUnvalidatedMediaPathsAndNonRefPdfFallbackAndKeepsSteerRestricted() =
        runBlocking {
            val audio = ComposerAttachment("aud-bad", "voice.mp3", "audio/mpeg", 16)
            val badClipFailure =
                runCatching {
                    NativeCheckpoint(attachments = listOf(audio)).stageAttachments(
                        sessionId = "sess-bad",
                        rpc = { _, _ ->
                            JSONObject().put("attached", true).put("path", "/cache/voice.mp3").put("mime", "audio/mpeg")
                        },
                        read = { ByteArray(16) { 2 } },
                        retry = null,
                        save = { true },
                        allowUpload = { true },
                    )
                }.exceptionOrNull()
            assertTrue("Non-clip media receipt must fail closed", badClipFailure is NativeSubmissionUnconfirmed)

            val pdf = ComposerAttachment("pdf-bad", "notes.pdf", "application/pdf", 12)
            val badPdfFallback =
                runCatching {
                    NativeCheckpoint(attachments = listOf(pdf)).stageAttachments(
                        sessionId = "sess-bad",
                        rpc = { _, _ ->
                            JSONObject().put("attached", true).put("pages", JSONArray()).put("text", "Plain prose summary")
                        },
                        read = { ByteArray(12) { 3 } },
                        retry = null,
                        save = { true },
                        allowUpload = { true },
                    )
                }.exceptionOrNull()
            assertTrue("Non-@file PDF fallback without pages must fail closed", badPdfFallback is NativeSubmissionUnconfirmed)

            // Valid clip_ receipt works on prompt.submit but NEVER widens session.steer or /review
            val clipRows = JSONArray().put(JSONObject().put("path", "/cache/clip_abcd1234.mp4").put("mime", "video/mp4"))
            assertTrue(
                chatCallAllowed(
                    NativeChatContract.SessionAuthority,
                    "prompt.submit",
                    JSONObject()
                        .put("session_id", "s1")
                        .put("text", "hi")
                        .put("submission_id", "sub1")
                        .put("attachments", clipRows),
                ),
            )
            assertFalse(
                chatCallAllowed(
                    NativeChatContract.SessionAuthority,
                    "session.steer",
                    JSONObject()
                        .put("session_id", "s1")
                        .put("execution_generation", 2)
                        .put("text", "hi")
                        .put("attachments", clipRows),
                ),
            )
            assertFalse(
                chatCallAllowed(
                    NativeChatContract.SessionAuthority,
                    "slash.exec",
                    JSONObject().put("session_id", "s1").put("command", "/review hi").put("attachments", clipRows),
                ),
            )
        }

    // ------------------------------------------------------------------------
    // 4C. Wave2WorkspaceController capability unwiring
    // ------------------------------------------------------------------------

    @Test
    fun workspaceFeatureAvailabilityEnablesKanbanRoutinesAnalyticsForeignImportAndTemplatesWhenSupported() {
        val full =
            resolveWorkspaceFeatureAvailability(
                loggedIn = true,
                kanbanAvailable = true,
                kanbanSupport = CapabilitySupport.SUPPORTED,
                routinesSnapshot = RoutinesInboxSnapshot(supported = true),
                routinesSupport = CapabilitySupport.SUPPORTED,
                isSessionAuthority = true,
                analyticsAvailable = true,
                foreignImportSupported = true,
                subagentAvailable = true,
            )
        assertTrue(full.kanbanAvailable)
        assertTrue(full.routinesInboxSupported)
        assertTrue(full.analyticsAvailable)
        assertTrue(full.foreignSessionImportAvailable)
        assertTrue(full.taskTemplateDialogAvailable)
        assertEquals(
            setOf(
                SplitSecondaryPane.KANBAN,
                SplitSecondaryPane.SUBAGENT,
                SplitSecondaryPane.CRON,
                SplitSecondaryPane.ROUTINES_INBOX,
                SplitSecondaryPane.LIBRARY,
                SplitSecondaryPane.ANALYTICS,
            ),
            full.splitPanes,
        )

        // Unsupported server probes cleanly hide only unavailable panes without touching Cron/Library
        val degraded =
            resolveWorkspaceFeatureAvailability(
                loggedIn = true,
                kanbanAvailable = false,
                kanbanSupport = CapabilitySupport.UNSUPPORTED,
                routinesSnapshot = RoutinesInboxSnapshot(supported = false),
                routinesSupport = CapabilitySupport.UNSUPPORTED,
                isSessionAuthority = true,
                analyticsAvailable = false,
                foreignImportSupported = false,
                subagentAvailable = false,
            )
        assertEquals(setOf(SplitSecondaryPane.CRON, SplitSecondaryPane.LIBRARY), degraded.splitPanes)
        assertFalse(degraded.foreignSessionImportAvailable)
        assertTrue(degraded.taskTemplateDialogAvailable)

        // Logged-out state disables all panes cleanly
        val signedOut =
            resolveWorkspaceFeatureAvailability(
                loggedIn = false,
                kanbanAvailable = true,
                kanbanSupport = CapabilitySupport.SUPPORTED,
                routinesSnapshot = RoutinesInboxSnapshot(supported = true),
                routinesSupport = CapabilitySupport.SUPPORTED,
                isSessionAuthority = true,
                analyticsAvailable = true,
                foreignImportSupported = true,
                subagentAvailable = true,
            )
        assertFalse(signedOut.kanbanAvailable)
        assertFalse(signedOut.routinesInboxSupported)
        assertFalse(signedOut.analyticsAvailable)
        assertFalse(signedOut.taskTemplateDialogAvailable)
    }

    // ------------------------------------------------------------------------
    // 4D. DashboardServerStore private LAN & Tailscale HTTP confirmation
    // ------------------------------------------------------------------------

    @Test
    fun dashboardServerAllowsExplicitUserConfirmedPrivateLanAndTailscaleHttpWhileKeepingHttpsDefault() {
        // Bare hostnames (both public and private) MUST keep https:// default
        val publicBare = enteredDashboardAddress("hermes.example.com") as DashboardServerInput.Valid
        assertEquals("https://hermes.example.com", publicBare.server.display)
        assertEquals(DashboardTransportSecurity.HTTPS, publicBare.transportSecurity)
        assertFalse(publicBare.server.isCleartextHttp)

        val lanBare = enteredDashboardAddress("192.168.1.50:8642") as DashboardServerInput.Valid
        assertEquals("https://192.168.1.50:8642", lanBare.server.display)
        assertFalse(lanBare.server.isCleartextHttp)

        // Public hosts & loopback MUST reject http:// even when allowConfirmedPrivateHttp == true
        val rejectedHttp =
            listOf(
                "http://hermes.example.com",
                "http://8.8.8.8:8642",
                "http://127.0.0.1:8642",
                "http://localhost:8642",
                "http://100.63.255.254:8642",
                "http://100.128.0.1:8642",
                "http://172.15.0.1:8642",
                "http://172.32.0.1:8642",
                "http://192.167.1.1:8642",
                "http://ts.net:8642",
            )
        for (url in rejectedHttp) {
            val res = parseDashboardServer(url, allowConfirmedPrivateHttp = true)
            assertTrue("Expected $url to be rejected", res is DashboardServerInput.Invalid)
            assertFalse("Expected $url not to offer HTTP confirmation", (res as DashboardServerInput.Invalid).requiresHttpConfirmation)
        }

        // All allowed private LAN & Tailscale ranges require explicit user confirmation first
        val privateHttpCases =
            listOf(
                "http://10.0.0.5:8642" to DashboardTransportSecurity.LAN_HTTP_UNENCRYPTED,
                "http://100.64.0.1:8642" to DashboardTransportSecurity.TAILSCALE_HTTP_UNENCRYPTED,
                "http://100.127.255.254:8642" to DashboardTransportSecurity.TAILSCALE_HTTP_UNENCRYPTED,
                "http://172.16.0.10:8642" to DashboardTransportSecurity.LAN_HTTP_UNENCRYPTED,
                "http://172.31.255.1:8642" to DashboardTransportSecurity.LAN_HTTP_UNENCRYPTED,
                "http://192.168.1.42:8642" to DashboardTransportSecurity.LAN_HTTP_UNENCRYPTED,
                "http://hermes-box.tail9a1b.ts.net:8642" to DashboardTransportSecurity.TAILSCALE_HTTP_UNENCRYPTED,
            )
        for ((url, expectedSecurity) in privateHttpCases) {
            // Unconfirmed -> Invalid with requiresHttpConfirmation=true and suggestion
            val unconfirmed = parseDashboardServer(url, allowConfirmedPrivateHttp = false) as DashboardServerInput.Invalid
            assertTrue("Expected confirmation gate for $url", unconfirmed.requiresHttpConfirmation)
            assertNotNull("Expected suggested server for $url", unconfirmed.suggestion)

            // User-confirmed -> Valid with clear transport security indicator
            val confirmed = parseDashboardServer(url, allowConfirmedPrivateHttp = true) as DashboardServerInput.Valid
            assertEquals(expectedSecurity, confirmed.transportSecurity)
            assertTrue(confirmed.server.isCleartextHttp)
            assertNotNull(confirmed.server.transportSecurityNotice)
        }

        // DashboardServerStore enforces explicit confirmation on persistence & revokes on remove
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val store = DashboardServerStore(prefs)
        val lanServer = DashboardServer("http://192.168.1.42:8642/".toHttpUrl())
        assertThrows(IllegalStateException::class.java) { store.select(lanServer, confirmPrivateHttp = false) }
        assertTrue(store.servers.isEmpty())

        store.select(lanServer, confirmPrivateHttp = true)
        assertTrue(store.isHttpConfirmed(lanServer))
        assertEquals(listOf(lanServer), store.servers)
        assertEquals(lanServer, store.active)

        // Removing revokes the persisted HTTP confirmation too
        store.remove(lanServer)
        assertFalse(store.isHttpConfirmed(lanServer))
        assertTrue(store.servers.isEmpty())
        assertNull(store.active)
    }

    @Test
    fun imageAttachSkipsFileFallbackAndMediaPdfBuildFallbackLazily() {
        val image = ComposerAttachment("img-1", "photo.png", "image/png", 8)
        val (imageParams, imageFallback, imageDigest) =
            attachmentParams("sess-1", image, "image.attach_bytes") { ByteArray(8) { 0x11 } }
        assertTrue(imageParams.has("content_base64"))
        assertFalse(imageParams.has("data_url"))
        assertNull("image.attach_bytes must never construct a fileFallback", imageFallback)
        assertNotNull(imageDigest)

        val pdf = ComposerAttachment("pdf-1", "doc.pdf", "application/pdf", 8)
        val (pdfParams, pdfFallbackBuilder, _) =
            attachmentParams("sess-1", pdf, "pdf.attach") { ByteArray(8) { 0x22 } }
        assertTrue(pdfParams.has("content_base64"))
        assertFalse(pdfParams.has("data_url"))
        assertNotNull(pdfFallbackBuilder)
        val builtPdfFallback = requireNotNull(pdfFallbackBuilder).invoke()
        assertEquals("doc.pdf", builtPdfFallback.getString("name"))
        assertTrue(builtPdfFallback.getString("data_url").startsWith("data:application/pdf;base64,"))
    }

    @Test
    fun stageAttachmentsClearsInFlightOnlyOnProvablyPreAcceptanceRejection() =
        runBlocking {
            val file = ComposerAttachment("doc-1", "notes.pdf", "application/pdf", 8)
            val base = NativeCheckpoint(attachments = listOf(file))

            // 1. Fresh pre-send ensureAllowed revocation clears inFlight before rethrowing.
            var allowed = true
            val savedStates1 = mutableListOf<String>()
            val revokedPreSend =
                runCatching {
                    base.stageAttachments(
                        sessionId = "sess-1",
                        rpc = { _, _ -> error("must not call rpc") },
                        read = { ByteArray(8) },
                        retry = null,
                        save = {
                            savedStates1 += it.uploads.inFlight
                            if (savedStates1.size == 1) allowed = false
                            true
                        },
                        allowUpload = { allowed },
                    )
                }.exceptionOrNull()
            assertTrue(revokedPreSend is ApiException)
            assertEquals(listOf("doc-1", ""), savedStates1)

            // 2. Provably pre-acceptance ApiException(401, maybeAccepted=false) clears inFlight.
            val savedStates2 = mutableListOf<String>()
            val preAcceptedAuthErr =
                runCatching {
                    base.stageAttachments(
                        sessionId = "sess-1",
                        rpc = { _, _ -> throw ApiException("unauthorized", httpCode = 401, maybeAccepted = false) },
                        read = { ByteArray(8) },
                        retry = null,
                        save = {
                            savedStates2 += it.uploads.inFlight
                            true
                        },
                        allowUpload = { true },
                    )
                }.exceptionOrNull()
            assertTrue(preAcceptedAuthErr is ApiException)
            assertEquals(listOf("doc-1", ""), savedStates2)

            // 3. Uncertain ApiException(403, maybeAccepted=true) keeps inFlight set.
            val savedStates3 = mutableListOf<String>()
            val uncertainAuthErr =
                runCatching {
                    base.stageAttachments(
                        sessionId = "sess-1",
                        rpc = { _, _ -> throw ApiException("forbidden after send", httpCode = 403, maybeAccepted = true) },
                        read = { ByteArray(8) },
                        retry = null,
                        save = {
                            savedStates3 += it.uploads.inFlight
                            true
                        },
                        allowUpload = { true },
                    )
                }.exceptionOrNull()
            assertTrue(uncertainAuthErr is ApiException)
            assertEquals(listOf("doc-1"), savedStates3)

            // 4. Prior uncertain inFlight stays set if pre-send allowUpload fails before retry.consume().
            val retry = NativeSubmissionRetry()
            val uncertainBase =
                NativeCheckpoint(
                    attachments = listOf(file),
                    uploads = NativeUploadState(sessionId = "sess-1", inFlight = "doc-1"),
                )
            var allowRetry = true
            val savedStates4 = mutableListOf<String>()
            val priorUncertainErr =
                runCatching {
                    uncertainBase.stageAttachments(
                        sessionId = "sess-1",
                        rpc = { _, _ -> error("must not call rpc") },
                        read = { ByteArray(8) },
                        retry = retry,
                        save = {
                            savedStates4 += it.uploads.inFlight
                            allowRetry = false
                            true
                        },
                        allowUpload = { allowRetry },
                    )
                }.exceptionOrNull()
            assertTrue(priorUncertainErr is ApiException)
            assertEquals(listOf("doc-1"), savedStates4)

            // 5. Prior uncertain inFlight stays set when retry #2 hits pre-send 401/403 (maybeAccepted=false).
            for (status in listOf(401, 403)) {
                val savedStates5 = mutableListOf<String>()
                val retryErr =
                    runCatching {
                        uncertainBase.stageAttachments(
                            sessionId = "sess-1",
                            rpc = { _, _ -> throw ApiException("denied", httpCode = status, maybeAccepted = false) },
                            read = { ByteArray(8) },
                            retry = NativeSubmissionRetry(),
                            save = {
                                savedStates5 += it.uploads.inFlight
                                true
                            },
                            allowUpload = { true },
                        )
                    }.exceptionOrNull()
                assertTrue(retryErr is ApiException)
                assertEquals("status=$status must keep prior uncertain inFlight", listOf("doc-1"), savedStates5)
            }

            // 6. Prior uncertain inFlight stays set when retry #2 hits non-auth ApiException(maybeAccepted=false).
            val savedStates6 = mutableListOf<String>()
            val retryRateLimitErr =
                runCatching {
                    uncertainBase.stageAttachments(
                        sessionId = "sess-1",
                        rpc = { _, _ -> throw ApiException("busy", httpCode = 429, maybeAccepted = false) },
                        read = { ByteArray(8) },
                        retry = NativeSubmissionRetry(),
                        save = {
                            savedStates6 += it.uploads.inFlight
                            true
                        },
                        allowUpload = { true },
                    )
                }.exceptionOrNull()
            assertTrue(retryRateLimitErr is ApiException)
            assertEquals(listOf("doc-1"), savedStates6)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun imageAttachDropReplyThenRevokeAndColdStartUploadsOnceSubmitsZeroAndPreservesDraft() =
        runBlocking {
            val image = ComposerAttachment("img-drop-1", "receipt.png", "image/png", 8)
            val owner = NativeUploadOwner("acct-1", "default")
            val fixture =
                AuthoritySocketFixture(owner = owner).apply {
                    dropReply = "image.attach_bytes"
                }
            val connection = fixture.attach()
            try {
                val base =
                    NativeCheckpoint(
                        attachments = listOf(image),
                        uploads = NativeUploadState(owner = owner),
                    )
                var saved = base
                val savedInFlights = mutableListOf<String>()
                val uploadErr =
                    runCatching {
                        base.stageAttachments(
                            sessionId = "a",
                            rpc = { method, params -> connection.uploadAttachment(owner, method, params) },
                            read = { ByteArray(8) { 0x42 } },
                            retry = null,
                            save = { next ->
                                saved = next
                                savedInFlights += next.uploads.inFlight
                                true
                            },
                            allowUpload = { true },
                        )
                    }.exceptionOrNull()
                assertTrue(uploadErr is NativeSubmissionUnconfirmed)
                assertEquals(1, fixture.methods.count { it == "image.attach_bytes" })
                val submitMethods =
                    setOf("prompt.submit", "session.steer", "prompt.btw", "prompt.background", "slash.exec")
                assertEquals(0, fixture.methods.count { it in submitMethods })
                assertEquals(listOf(image.id), savedInFlights)
                assertEquals(image.id, saved.uploads.inFlight)
                assertTrue(saved.uploads.receipts.isEmpty())
                assertFalse(saved.maybeAccepted)
                assertEquals("", saved.admissionId)

                val session =
                    SessionState("sess-drop").apply {
                        botProfile = owner.profile
                        sessionId = "a"
                        pendingText = "保留原文字与图片"
                        lastCreateKey = "sub-drop-1"
                        nativePending = saved
                        live = LiveTurn("sub-drop-1")
                    }
                val liveTurn = requireNotNull(session.live)
                assertFalse(session.noSubmissionEffects(liveTurn, saved))

                // Revoke access before any retry or cold-start restore.
                assertTrue(session.holdPendingIfDenied(denied = true))
                assertNull(session.live)
                assertTrue(session.previewUnavailable)
                assertEquals(1L, session.accessRevision)
                assertEquals(saved, session.nativePending)

                for (retry in listOf(null, NativeSubmissionRetry())) {
                    val deniedErr =
                        runCatching {
                            saved.stageAttachments(
                                sessionId = "a",
                                rpc = { _, _ -> error("revoked session must not re-upload") },
                                read = { ByteArray(8) { 0x42 } },
                                retry = retry,
                                save = { true },
                                allowUpload = { false },
                            )
                        }.exceptionOrNull()
                    assertTrue(deniedErr is ApiException && deniedErr.httpCode == 403)
                    if (retry != null) assertTrue(retry.available)
                }
                val noRetryErr =
                    runCatching {
                        saved.stageAttachments(
                            sessionId = "a",
                            rpc = { _, _ -> error("must not re-upload without retry grant") },
                            read = { ByteArray(8) { 0x42 } },
                            retry = null,
                            save = { true },
                            allowUpload = { true },
                        )
                    }.exceptionOrNull()
                assertTrue(noRetryErr is NativeSubmissionUnconfirmed)
                assertEquals(1, fixture.methods.count { it == "image.attach_bytes" })

                // Cold-start round-trip: denied stays withheld; restored access returns draft without sending.
                val decoded = NativeCheckpoint.decode(saved.encode())
                assertEquals(saved, decoded)
                assertEquals(image.id, decoded.uploads.inFlight)
                assertFalse(decoded.uploads.damaged)
                Dispatchers.setMain(Dispatchers.Unconfined)
                try {
                    val freshState = ChatState().apply { logged = true }
                    val reloadedDenied =
                        SessionState("sess-drop-cold-denied").apply {
                            botProfile = owner.profile
                            sessionId = "a"
                            pendingText = "保留原文字与图片"
                            lastCreateKey = "sub-drop-1"
                            nativePending = decoded
                        }
                    freshState.sessions[reloadedDenied.key] = reloadedDenied
                    // ColdStartRestoreCoordinator checks holdPendingIfDenied before returnUnsubmittedExisting.
                    assertTrue(reloadedDenied.holdPendingIfDenied(denied = true))
                    assertTrue(reloadedDenied.previewUnavailable)
                    assertEquals(decoded, reloadedDenied.nativePending)
                    assertEquals("", reloadedDenied.input)
                    assertTrue(reloadedDenied.draftAttachments.isEmpty())

                    val reloaded =
                        SessionState("sess-drop-cold").apply {
                            botProfile = owner.profile
                            sessionId = "a"
                            pendingText = "保留原文字与图片"
                            lastCreateKey = "sub-drop-1"
                            nativePending = decoded
                        }
                    freshState.sessions[reloaded.key] = reloaded
                    assertFalse(reloaded.holdPendingIfDenied(denied = false))
                    assertTrue(freshState.returnUnsubmittedExisting(reloaded) { false })
                    assertNull(reloaded.nativePending)
                    assertEquals("保留原文字与图片", reloaded.input)
                    assertEquals(listOf(image), reloaded.draftAttachments)
                    assertEquals(ComposerQueue(), reloaded.queue)
                    assertTrue(freshState.returnedDrafts.waiting)
                    assertEquals(1, fixture.methods.count { it == "image.attach_bytes" })
                    assertEquals(0, fixture.methods.count { it in submitMethods })
                    freshState.lockAccount()
                    assertFalse(freshState.returnedDrafts.waiting)
                } finally {
                    Dispatchers.resetMain()
                }
            } finally {
                connection.close()
            }

            // Explicit non-success and wrong-session replies must fail closed with zero message submissions.
            val submitMethods =
                setOf("prompt.submit", "session.steer", "prompt.btw", "prompt.background", "slash.exec")
            val badReplies =
                listOf(
                    JSONObject().put("attached", false).put("path", "/cache/staged.png").put("mime", "image/png"),
                    JSONObject()
                        .put("attached", true)
                        .put("session_id", "other")
                        .put("path", "/cache/staged.png")
                        .put("mime", "image/png"),
                )
            for ((idx, reply) in badReplies.withIndex()) {
                val f =
                    AuthoritySocketFixture(owner = owner).apply {
                        imageAttachReply = { reply }
                    }
                val conn = f.attach()
                try {
                    val base =
                        NativeCheckpoint(
                            attachments = listOf(image),
                            uploads = NativeUploadState(owner = owner),
                        )
                    val err =
                        runCatching {
                            base.stageAttachments(
                                sessionId = "a",
                                rpc = { method, params -> conn.uploadAttachment(owner, method, params) },
                                read = { ByteArray(8) { 0x42 } },
                                retry = null,
                                save = { true },
                                allowUpload = { true },
                            )
                        }.exceptionOrNull()
                    if (idx == 0) {
                        assertTrue(err is NativeSubmissionUnconfirmed)
                    } else {
                        assertTrue(err is NativeAttachmentInvalid)
                    }
                    assertEquals(1, f.methods.count { it == "image.attach_bytes" })
                    assertEquals(0, f.methods.count { it in submitMethods })
                } finally {
                    conn.close()
                }
            }
        }

    private fun JSONObject.removeAndReturn(key: String): JSONObject {
        remove(key)
        return this
    }
}
