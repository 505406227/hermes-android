package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class HermesV111ProtocolTest {
    private val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)

    private fun fakeClient(handler: (okhttp3.Request) -> Response): OkHttpClient =
        OkHttpClient
            .Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()

    private fun jsonResponse(
        request: okhttp3.Request,
        code: Int,
        body: String,
        loginIdHeader: String? = null,
    ): Response =
        Response
            .Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "ERR")
            .apply { if (loginIdHeader != null) header("X-Hermes-Login-Id", loginIdHeader) }
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    @Test
    fun authCapturesLoginIdHeaderPreservesFallbackAndSkipsLogoutWithoutLoginId() =
        runBlocking {
            val origin = "https://hermes.example.test/".toHttpUrl()
            var capturedLogoutBody: JSONObject? = null
            var logoutCalls = 0
            val futureExpiry = System.currentTimeMillis() / 1000 + 3600
            val client =
                fakeClient { req ->
                    when (req.url.encodedPath) {
                        "/auth/native/refresh" ->
                            jsonResponse(
                                req,
                                200,
                                JSONObject()
                                    .put("access_token", "acc_new")
                                    .put("refresh_token", "ref_new")
                                    .put("token_type", "Bearer")
                                    .put("user_id", "u1")
                                    .put("provider", "nous")
                                    .put("expires_at", futureExpiry)
                                    .toString(),
                                loginIdHeader = "native:0123456789abcdef0123456789abcdef",
                            )
                        "/auth/native/logout" -> {
                            logoutCalls++
                            val buf = okio.Buffer()
                            req.body?.writeTo(buf)
                            capturedLogoutBody = JSONObject(buf.readUtf8())
                            jsonResponse(req, 200, """{"revoked":true}""")
                        }
                        else -> jsonResponse(req, 404, "{}")
                    }
                }
            val protocol = HermesLoginProtocol(origin, client)
            val oldCreds = NativeCredentials("acc_old", "ref_old", futureExpiry - 10, "u1", provider = "nous")
            assertFalse(protocol.logout(oldCreds))
            assertEquals(0, logoutCalls)

            val refreshed = requireNotNull(protocol.refresh(protocol.refreshCall(oldCreds), expectedProvider = "nous"))
            assertEquals("native:0123456789abcdef0123456789abcdef", refreshed.loginId)
            assertTrue(protocol.logout(refreshed))
            assertEquals(1, logoutCalls)
            val sent = requireNotNull(capturedLogoutBody)
            assertEquals("native:0123456789abcdef0123456789abcdef", sent.getString("login_id"))
            assertEquals("ref_new", sent.getString("token"))
            assertEquals("acc_new", sent.getString("access_token"))

            val noHeaderClient =
                fakeClient { req ->
                    jsonResponse(
                        req,
                        200,
                        JSONObject()
                            .put("access_token", "acc_2")
                            .put("refresh_token", "ref_2")
                            .put("token_type", "Bearer")
                            .put("user_id", "u1")
                            .put("provider", "nous")
                            .put("expires_at", futureExpiry)
                            .toString(),
                    )
                }
            val noHeaderProtocol = HermesLoginProtocol(origin, noHeaderClient)
            val rotated =
                requireNotNull(
                    noHeaderProtocol.refresh(
                        noHeaderProtocol.refreshCall(refreshed),
                        expectedProvider = "nous",
                        fallbackLoginId = refreshed.loginId,
                    ),
                )
            assertEquals(refreshed.loginId, rotated.loginId)

            val revokedClient =
                fakeClient { req ->
                    when (req.url.encodedPath) {
                        "/auth/native/refresh" -> jsonResponse(req, 401, """{"detail":"Native sign-in has ended"}""")
                        else -> jsonResponse(req, 500, "{}")
                    }
                }
            val revokedProtocol = HermesLoginProtocol(origin, revokedClient)
            assertNull(revokedProtocol.refresh(revokedProtocol.refreshCall(refreshed), expectedProvider = "nous"))
            assertFalse(revokedProtocol.logout(refreshed))
            val unrevokedClient = fakeClient { req -> jsonResponse(req, 200, """{"revoked":false}""") }
            assertFalse(HermesLoginProtocol(origin, unrevokedClient).logout(refreshed))

            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val blockingClient =
                fakeClient { req ->
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    jsonResponse(req, 200, """{"revoked":true}""")
                }
            val blockingProtocol = HermesLoginProtocol(origin, blockingClient)
            val job = launch(Dispatchers.IO) { blockingProtocol.logout(refreshed) }
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                job.cancelAndJoin()
                assertTrue(job.isCancelled)
            } finally {
                release.countDown()
            }
        }

    @Test
    fun phoneProtocolEnforcesV111AllowlistConnectionsAndUpgradeRequired() {
        val v108 =
            PhoneProtocol.read(
                JSONObject()
                    .put("device_bridge", true)
                    .put("device_bridge_profiles", true)
                    .put("device_bridge_connections", true),
            )
        assertFalse(v108.allowlist)
        assertEquals(GuideRouteStatus.UpgradeRequired, v108.route())
        assertFalse(v108.accepts("rose", "rose"))

        val noConn = PhoneProtocol(supported = true, profiles = true, connections = false, allowlist = true)
        assertEquals(GuideRouteStatus.UpgradeRequired, noConn.route())
        assertFalse(noConn.addressedTo("rose", "rose"))
        assertFalse(noConn.accepts("rose", "rose"))

        val v111 =
            PhoneProtocol.read(
                JSONObject()
                    .put("device_bridge", true)
                    .put("device_bridge_profiles", true)
                    .put("device_bridge_connections", true)
                    .put("device_bridge_allowlist", true),
            )
        assertTrue(v111.allowlist)
        assertEquals(GuideRouteStatus.Ready, v111.route())
        assertTrue(v111.accepts("rose", "rose"))
        assertFalse(v111.accepts("rose", "lily"))
        assertFalse(v111.accepts("rose", null))
        assertTrue(SERVER_UPGRADE_REQUIRED_MESSAGE.contains("v1.1.1"))
    }

    @Test
    fun nativeApprovalRedactsAllV111FieldsAndRendersBoundaryHostAccess() {
        val mounts =
            JSONObject()
                .put("scope", "listed")
                .put("source", "verified")
                .put("host_access", true)
                .put("paths", JSONArray(listOf("workspace/notes", "C:\\Users\\alice\\secret")))
        val boundary =
            JSONObject()
                .put("host", "device")
                .put("availability", "verified")
                .put("mounts", mounts)
                .put("network", JSONObject().put("policy", "on").put("source", "configured"))
        val recipients =
            JSONArray(
                listOf(
                    "alice@example.com",
                    "Alice <user:pw1@mail.test>",
                    "work:\u00A0user:pw2@mail.test",
                    "mailto:user:pw3@mail.test",
                    "MAILTO:alice@example.com",
                    "imap://user:pw4@mail.test/inbox",
                    "smtp://user:pw5@mail.test",
                    "user:p@ss@mail.test",
                    "(note)user:pw6@mail.test",
                    "C:\\Users\\alice\\list.txt",
                    "mailto:user:pw7@",
                    "socks5://user:pw8@proxy.test:1080",
                    "git+ssh://user:pw9@git.test/repo",
                    "rtsp://user:pw10@cam.local/live",
                ),
            )
        val cleanBasePayload =
            JSONObject()
                .put("prompt_id", "ap-clean")
                .put("command", "echo hello")
                .put("description", "clean base")
                .put("choices", JSONArray(listOf("once", "always", "session", "deny")))
                .put("allow_permanent", true)
        val parsedClean = requireNotNull(nativeApproval(cleanBasePayload))
        assertTrue(parsedClean.allowPermanent)
        assertTrue("session" in parsedClean.choices)

        val payload =
            JSONObject(cleanBasePayload.toString())
                .put("prompt_id", "ap-111")
                .put("command", "curl imap://user:s3cr3t@mail.test/inbox")
                .put("description", "调用远端接口")
                .put("runs_on", "C:\\Users\\alice\\runner")
                .put("why", "通知 work: bob:whysecret@mail.test")
                .put("boundary", boundary)
                .put(
                    "rule_proposal",
                    JSONObject()
                        .put("kind", "command_patterns")
                        .put("scope", "profile")
                        .put("pattern_keys", JSONArray(listOf("curl_\u202Enet"))),
                ).put(
                    "effect",
                    JSONObject()
                        .put("action", "send")
                        .put("recipients", recipients)
                        .put("unreadable", JSONArray(listOf("C:\\Users\\alice\\body.eml"))),
                ).put(
                    "jobs",
                    JSONArray().put(JSONObject().put("index", 1).put("name", "日报").put("summary", "每天 09:00")),
                )
        val parsed = requireNotNull(nativeApproval(payload))
        assertFalse(parsed.command.contains("s3cr3t"))
        assertFalse(parsed.runsOn.orEmpty().contains("alice"))
        assertFalse(parsed.why.orEmpty().contains("whysecret"))
        assertEquals("listed", parsed.boundary?.mounts?.scope)
        assertEquals(true, parsed.boundary?.mounts?.hostAccess)
        val paths =
            parsed.boundary
                ?.mounts
                ?.paths
                .orEmpty()
        assertEquals("workspace/notes", paths[0])
        assertFalse(paths[1].contains("alice"))
        assertEquals("curl_net", parsed.ruleProposal?.patternKeys?.single())
        val recips = parsed.effect?.recipients.orEmpty()
        assertEquals("alice@example.com", recips[0])
        val redactionCases =
            listOf(
                1 to "pw1",
                2 to "pw2",
                3 to "pw3",
                5 to "pw4",
                6 to "pw5",
                8 to "pw6",
                10 to "pw7",
                11 to "pw8",
                12 to "pw9",
                13 to "pw10",
            )
        for ((idx, tag) in redactionCases) {
            assertFalse("leaked $tag in ${recips[idx]}", recips[idx].contains(tag))
        }
        assertEquals("MAILTO:alice@example.com", recips[4])
        assertFalse(recips[7].contains("p@ss"))
        assertFalse(recips[9].contains("alice"))
        assertNull(parsed.effect?.account)
        assertNull(parsed.effect?.reversible)
        val firstUnreadable =
            parsed.effect
                ?.unreadable
                ?.single()
                .orEmpty()
        assertFalse(firstUnreadable.contains("alice"))
        assertEquals(1, parsed.jobs.single().index)
        val firstJob = parsed.toPart().jobs.single()
        assertEquals("日报", firstJob.name)

        // Review model renders host_access, source labels, mount paths, unknown effect states, and job summaries.
        val review = buildApprovalReviewModel(parsed.toPart(), resolvedDevice = null, resources = zhRes)
        val boundaryFact = review.scopeFacts.first { it.label == "执行边界" }.value
        assertTrue(boundaryFact.contains("含宿主访问权限"))
        assertTrue(boundaryFact.contains("[已核实]"))
        assertTrue(boundaryFact.contains("[已配置]"))
        assertTrue(boundaryFact.contains("workspace/notes"))
        val effectFact = review.scopeFacts.first { it.label == "操作影响" }.value
        assertTrue(effectFact.contains("账号：未知"))
        assertTrue(effectFact.contains("是否可撤销：未知"))
        val emptyRecipientsReview =
            buildApprovalReviewModel(
                parsed.toPart().copy(effect = ApprovalEffect("send", emptyList(), null, null, emptyList())),
                resolvedDevice = null,
                resources = zhRes,
            )
        assertTrue(
            emptyRecipientsReview.scopeFacts
                .first { it.label == "操作影响" }
                .value
                .contains("对象：未知"),
        )
        val jobFact = review.scopeFacts.first { it.label == "关联任务" }.value
        assertTrue(jobFact.contains("日报"))
        assertTrue(jobFact.contains("每天 09:00"))

        val editCard =
            parsed.toPart().copy(
                edit = ApprovalEditPreview("notes.md", listOf("notes.md"), "a", "b", isPatch = false),
            )
        val editReview = buildApprovalReviewModel(editCard, resolvedDevice = null, resources = zhRes)
        assertTrue(editReview.scopeFacts.any { it.label == "运行位置" })
        assertTrue(editReview.scopeFacts.any { it.label == "执行边界" })
        assertTrue(editReview.scopeFacts.any { it.label == "触发原因" })
        assertTrue(editReview.scopeFacts.any { it.label == "操作影响" })
        assertTrue(editReview.scopeFacts.any { it.label == "关联任务" })
        assertTrue(editReview.scopeFacts.any { it.label == "规则建议" })

        val editUnavailableCard = parsed.toPart().copy(edit = null, editUnavailable = true)
        val unavailReview = buildApprovalReviewModel(editUnavailableCard, resolvedDevice = null, resources = zhRes)
        assertTrue(unavailReview.scopeFacts.any { it.label == "执行边界" })
        assertTrue(unavailReview.scopeFacts.any { it.label == "操作影响" })
        assertTrue(unavailReview.scopeFacts.any { it.label == "关联任务" })
        assertTrue(unavailReview.scopeFacts.any { it.label == "规则建议" })

        // Floating bubble renders all v1.1.1 fields and routes high-impact cards to full session review.
        val bubbleFull = buildBubbleDirectApproval(parsed.toPart(), NativeChatContract.SessionAuthority, resources = zhRes)
        assertFalse(bubbleFull.canApproveInline)
        assertTrue(bubbleFull.canDenyInline)
        assertTrue(bubbleFull.summary.contains("运行位置："))
        assertTrue(bubbleFull.summary.contains("执行边界："))
        assertTrue(bubbleFull.summary.contains("含宿主访问权限"))
        assertTrue(bubbleFull.summary.contains("触发原因："))
        assertTrue(bubbleFull.summary.contains("操作影响："))
        assertTrue(bubbleFull.summary.contains("账号：未知"))
        assertTrue(bubbleFull.summary.contains("关联任务："))
        assertTrue(bubbleFull.summary.contains("规则建议："))
        val hostAccessOnly =
            parsedClean.toPart().copy(
                boundary =
                    ApprovalBoundary(
                        host = "device",
                        availability = "verified",
                        mounts = ApprovalBoundaryMounts("listed", "verified", listOf("notes"), hostAccess = true),
                        network = ApprovalBoundaryNetwork("on", "verified"),
                    ),
            )
        assertFalse(buildBubbleDirectApproval(hostAccessOnly, NativeChatContract.SessionAuthority, resources = zhRes).canApproveInline)
        val unrestrictedNet =
            parsedClean.toPart().copy(
                boundary =
                    ApprovalBoundary(
                        host = "device",
                        availability = "verified",
                        mounts = ApprovalBoundaryMounts("listed", "verified", listOf("notes"), hostAccess = false),
                        network = ApprovalBoundaryNetwork("unrestricted", "verified"),
                    ),
            )
        assertFalse(buildBubbleDirectApproval(unrestrictedNet, NativeChatContract.SessionAuthority, resources = zhRes).canApproveInline)
        val effectOnly =
            parsedClean.toPart().copy(
                effect = ApprovalEffect("send", listOf("alice@example.com"), "me@example.com", true, emptyList()),
            )
        assertFalse(buildBubbleDirectApproval(effectOnly, NativeChatContract.SessionAuthority, resources = zhRes).canApproveInline)
        assertTrue(buildBubbleDirectApproval(parsedClean.toPart(), NativeChatContract.SessionAuthority, resources = zhRes).canApproveInline)

        // Redact-before-truncate prevents cutting secrets in half on all fields, including HTTP error details.
        val tailSecret =
            JSONObject(cleanBasePayload.toString())
                .put("why", "a".repeat(500) + "user:mysecret@mail.test")
        assertFalse(requireNotNull(nativeApproval(tailSecret)).why.orEmpty().contains("mysecret"))

        val truncateFields =
            listOf(
                "host" to 500,
                "risk" to 245,
                "access" to 55,
                "tool_name" to 118,
            )
        for ((field, padLen) in truncateFields) {
            val fieldPayload =
                JSONObject(cleanBasePayload.toString())
                    .put(field, "a".repeat(padLen) + "user:tailsecret@mail.test")
            val parsedField = requireNotNull(nativeApproval(fieldPayload))
            val rendered =
                when (field) {
                    "host" -> parsedField.host.orEmpty()
                    "risk" -> parsedField.risk.orEmpty()
                    "access" -> parsedField.access.orEmpty()
                    else -> parsedField.toolName.orEmpty()
                }
            assertFalse("leaked tailsecret in $field=$rendered", rendered.contains("tailsecret"))
        }
        val errDetail =
            extractServerErrorDetail(
                JSONObject().put("detail", "x".repeat(230) + "user:errsecret@mail.test").toString(),
            ).orEmpty()
        assertFalse("leaked errsecret in $errDetail", errDetail.contains("errsecret"))

        val oversizedWhy =
            JSONObject(cleanBasePayload.toString())
                .put("why", "a".repeat(4100))
        assertEquals("[内容过长已隐藏]", requireNotNull(nativeApproval(oversizedWhy)).why)

        // Long 32-bit wraparound & malformed, partial, duplicate, or oversized jobs trigger jobsUnavailable.
        val over64Jobs =
            JSONArray().apply {
                for (i in 1..65) put(JSONObject().put("index", i).put("name", "j$i"))
            }
        val malformedJobsPayloads =
            listOf(
                JSONObject(payload.toString())
                    .put("jobs", JSONArray().put(JSONObject().put("index", 4294967297L).put("name", "bad"))),
                JSONObject(payload.toString()).put("jobs", "malformed"),
                JSONObject(payload.toString())
                    .put("jobs", JSONArray().put(JSONObject().put("index", "1").put("name", "hidden"))),
                JSONObject(payload.toString()).put("jobs", JSONArray().put(JSONObject.NULL)),
                JSONObject(payload.toString())
                    .put(
                        "jobs",
                        JSONArray()
                            .put(JSONObject().put("index", 1).put("name", "ok"))
                            .put(JSONObject().put("index", "bad").put("name", "hidden")),
                    ),
                JSONObject(payload.toString())
                    .put(
                        "jobs",
                        JSONArray()
                            .put(JSONObject().put("index", 1).put("name", "first"))
                            .put(JSONObject().put("index", 1).put("name", "dup")),
                    ),
                JSONObject(cleanBasePayload.toString()).put("jobs", over64Jobs),
                JSONObject(cleanBasePayload.toString())
                    .put("jobs", JSONArray().put(JSONObject().put("index", 1).put("name", 123))),
                JSONObject(cleanBasePayload.toString())
                    .put("jobs", JSONArray().put(JSONObject().put("index", 1).put("summary", JSONObject()))),
            )
        for (badJobPayload in malformedJobsPayloads) {
            val badParsed = requireNotNull(nativeApproval(badJobPayload))
            assertTrue(badParsed.jobsUnavailable)
            assertFalse(badParsed.allowPermanent)
            assertFalse("session" in badParsed.choices)
            assertFalse("once" in badParsed.choices)
            assertTrue("deny" in badParsed.choices)
            assertFalse(badParsed.toPart().canRespond("once", NativeChatContract.PlainDesktop, include = null))
            assertFalse(badParsed.toPart().canRespond("once", NativeChatContract.PlainDesktop, include = emptyList()))
            assertFalse(approvalHasIdentifyingTarget(badParsed.toPart()))
        }

        // Punctuation passwords, symmetric mailto delimiter stop, empty-username URL, and non-word-boundary scheme.
        val edgeAddresses =
            listOf(
                "user:pass,123@mail.test" to "pass,123",
                "user:p;w@mail.test" to "p;w",
                "user:p(1)@mail.test" to "p(1)",
                "user:p[1]@mail.test" to "p[1]",
                "user:p{1}@mail.test" to "p{1}",
                "redis://:secret@host:6379" to "secret",
                "foo_ssh://user:pw99@host" to "pw99",
            )
        for ((input, secret) in edgeAddresses) {
            val out = sanitizeApprovalHost(input)
            assertFalse("leaked $secret in $out", out.contains(secret))
        }
        val mailtoComma = sanitizeApprovalHost("mailto:user:pw@mail.test,bob@example.com")
        assertFalse(mailtoComma.contains("pw"))
        assertTrue(mailtoComma.contains("bob@example.com"))
        val mailtoNbsp = sanitizeApprovalHost("mailto:user:pw@mail.test\u00A0bob@example.com")
        assertFalse(mailtoNbsp.contains("pw"))
        assertTrue(mailtoNbsp.contains("bob@example.com"))
        val httpsNbsp = sanitizeApprovalHost("https://user:pw1@host\u00A0bob@example.com")
        assertFalse(httpsNbsp.contains("pw1"))
        assertTrue(httpsNbsp.contains("bob@example.com"))
        val sshNbsp = sanitizeApprovalHost("ssh://user:pw@host\u00A0,bob@example.com")
        assertFalse(sshNbsp.contains("pw"))
        assertTrue(sshNbsp.contains("bob@example.com"))
        val slashPrefix = sanitizeApprovalHost("dir/user:pw@mail.test")
        assertFalse(slashPrefix.contains("pw"))
        val nestedAtParen = sanitizeApprovalHost("user:p@ss(1)@mail.test")
        assertFalse(nestedAtParen.contains("p@ss(1)"))
        val mailtoNestedAtParen = sanitizeApprovalHost("mailto:user:p@ss(1)@mail.test")
        assertFalse(mailtoNestedAtParen.contains("p@ss(1)"))

        // R7 bypass regressions: @ + ,/;, Unicode line/space separators, C1/ZW stripping, extra delimiters, long secrets.
        val r7Secrets =
            listOf(
                "user:p@ss,1@mail.test" to "p@ss,1",
                "mailto:user:p@ss,1@mail.test" to "p@ss,1",
                "user:p@ss;1@mail.test" to "p@ss;1",
                "mailto:user:p@ss;1@mail.test" to "p@ss;1",
                "mailto:user:pw1@mail.test\u2028bob:pw2@mail.test" to "pw2",
                "user:pw1@mail.test\u2029bob:pw2@mail.test" to "pw2",
                "user:pw1@mail.test\u0085bob:pw2@mail.test" to "pw2",
                "user:pw1@mail.test\u180Ebob:pw2@mail.test" to "pw2",
                "a@b?user:pw@mail.test" to "pw",
                "a@b#user:pw@mail.test" to "pw",
                "a@b|user:pw@mail.test" to "pw",
                "a@b&user:pw@mail.test" to "pw",
                "a@b\\user:pw@mail.test" to "pw",
                "postgres://admin:${"p".repeat(260)}@db.internal/prod" to "p".repeat(260),
                "user:${"q".repeat(260)}@mail.test" to "q".repeat(260),
                "Authorization: Bearer\u00A0secretTokenValue" to "secretTokenValue",
                "X-API-Key:\u00A0apiKeySecretValue" to "apiKeySecretValue",
                """{"token":\u00A0"jsonSecretValue"}""".replace("\\u00A0", "\u00A0") to "jsonSecretValue",
            )
        for ((input, secret) in r7Secrets) {
            val out = sanitizeApprovalFreeText(input)
            assertFalse("leaked $secret in $out", out.contains(secret))
        }
        val stripped = sanitizeApprovalFreeText("ok\u009B\u200B\uFEFFend")
        assertEquals("okend", stripped)

        // R8 regressions: oversized placeholder fail-closed, VT/FF/Cf/quotes/@ delimiters, 5k secrets, linear scan.
        val over4096 = "x".repeat(4097)
        val oversizedPath =
            requireNotNull(
                nativeApproval(
                    JSONObject(cleanBasePayload.toString())
                        .put("command", "")
                        .put("kind", "access")
                        .put("path", over4096),
                ),
            )
        assertEquals(APPROVAL_OVERSIZED_PLACEHOLDER, oversizedPath.path)
        assertFalse(oversizedPath.allowPermanent)
        assertFalse("session" in oversizedPath.choices)
        assertFalse(isConcreteApprovalTarget(APPROVAL_OVERSIZED_PLACEHOLDER))
        assertFalse(
            buildBubbleDirectApproval(oversizedPath.toPart(), NativeChatContract.SessionAuthority, resources = zhRes).canApproveInline,
        )

        val oversizedHost =
            requireNotNull(
                nativeApproval(
                    JSONObject(cleanBasePayload.toString())
                        .put("command", "")
                        .put("kind", "network")
                        .put("host", over4096),
                ),
            )
        assertEquals(APPROVAL_OVERSIZED_PLACEHOLDER, oversizedHost.host)
        assertFalse(oversizedHost.allowPermanent)
        assertFalse("session" in oversizedHost.choices)

        val oversizedAccount =
            requireNotNull(
                nativeApproval(
                    JSONObject(cleanBasePayload.toString())
                        .put(
                            "effect",
                            JSONObject()
                                .put("action", "send")
                                .put("account", over4096)
                                .put("recipients", JSONArray().put("a@b.test")),
                        ),
                ),
            )
        assertFalse(oversizedAccount.allowPermanent)
        assertFalse("session" in oversizedAccount.choices)

        val oversizedRecipient =
            requireNotNull(
                nativeApproval(
                    JSONObject(cleanBasePayload.toString())
                        .put(
                            "effect",
                            JSONObject()
                                .put("action", "send")
                                .put("account", "me@b.test")
                                .put("recipients", JSONArray().put(over4096)),
                        ),
                ),
            )
        assertFalse(oversizedRecipient.allowPermanent)
        assertFalse("session" in oversizedRecipient.choices)

        val r8Secrets =
            listOf(
                "alice@mail.test\u000Bbob:pw2@mail.test" to "pw2",
                "alice@mail.test\u000Cbob:pw3@mail.test" to "pw3",
                "Bearer\u000BsecretToken123" to "secretToken123",
                "Bearer\u000CsecretToken456" to "secretToken456",
                """{"token": "part1\u2028part2"}""".replace("\\u2028", "\u2028") to "part2",
                "password\u2028=\u2028secretVal" to "secretVal",
                "--token\u2028flagSecret" to "flagSecret",
                "password=\"part1\u2028part2\"" to "part2",
                "https://user:p'ss@host" to "p'ss",
                "\"https://user:p'ss@host/p\"" to "p'ss",
                "user:p\"ss@mail.test" to "p\"ss",
                "a@user:pw@mail.test" to "pw",
            )
        for ((input, secret) in r8Secrets) {
            val out = sanitizeApprovalFreeText(input)
            assertFalse("leaked $secret in $out", out.contains(secret))
        }
        val bubbleInvisibleBearer =
            buildBubbleDirectApproval(
                Part.Approval(
                    requestId = "req-inv-1",
                    command = "Bearer\u2061secretToken123",
                    description = "alice@mail.test\u2061bob:pwHidden@mail.test",
                    choices = listOf("once", "deny"),
                ),
                NativeChatContract.SessionAuthority,
                resources = zhRes,
            )
        assertFalse(bubbleInvisibleBearer.summary.contains("secretToken123"))
        assertFalse(bubbleInvisibleBearer.summary.contains("pwHidden"))

        val hugeSecret = "z".repeat(5000)
        val longCmdApproval =
            requireNotNull(
                nativeApproval(
                    JSONObject(cleanBasePayload.toString())
                        .put("command", "curl https://admin:$hugeSecret@db.internal/prod")
                        .put("description", "user:$hugeSecret@mail.test"),
                ),
            )
        assertFalse(longCmdApproval.command.contains(hugeSecret))
        assertFalse(longCmdApproval.description.contains(hugeSecret))
        val colonSpamStart = System.nanoTime()
        sanitizeApprovalFreeText("a:".repeat(25_000))
        val colonSpamMs = (System.nanoTime() - colonSpamStart) / 1_000_000L
        assertTrue("Expected linear scan (<2000ms), took ${colonSpamMs}ms", colonSpamMs < 2000L)

        // ApprovalReviewContent renders jobsUnavailable fact and preserves unknown boundary host.
        val jobsUnavailableReview =
            buildApprovalReviewModel(
                parsedClean.toPart().copy(
                    jobsUnavailable = true,
                    boundary =
                        ApprovalBoundary(
                            host = "custom_env",
                            availability = "unknown",
                            mounts = ApprovalBoundaryMounts("listed", "unknown", emptyList(), hostAccess = null),
                            network = ApprovalBoundaryNetwork("unknown", "unknown"),
                        ),
                ),
                resolvedDevice = null,
                resources = zhRes,
            )
        assertEquals(
            "不可用（请打开原会话核对）",
            jobsUnavailableReview.scopeFacts.first { it.label == "关联任务" }.value,
        )
        assertTrue(
            jobsUnavailableReview.scopeFacts
                .first { it.label == "执行边界" }
                .value
                .contains("custom_env"),
        )

        // Valid batched jobs cards also fail closed at parse time (allowPermanent=false, no session/always).
        val validJobsParsed =
            requireNotNull(
                nativeApproval(
                    JSONObject(cleanBasePayload.toString())
                        .put("jobs", JSONArray().put(JSONObject().put("index", 1).put("name", "j1").put("summary", "s1"))),
                ),
            )
        assertFalse(validJobsParsed.allowPermanent)
        assertFalse("session" in validJobsParsed.choices)
        assertFalse("always" in validJobsParsed.choices)
        assertTrue("once" in validJobsParsed.choices)
        assertTrue("deny" in validJobsParsed.choices)

        // R9 regressions: mailto prefix bypass, O(N) comma benchmarks, sanitizeAndRedactHost order,
        // oversized primary target / metadata, nested query URLs, unknown boundary scope, and review bare-address redaction.
        val mailtoPrefixBypasses =
            listOf(
                "user:pw@mailto:bob@example.com" to "pw",
                "user:pw@intranet,mailto:bob@example.com" to "pw",
                "user:pw:mailto:bob@example.com" to "pw",
                "user:pw(mailto:bob@example.com" to "pw",
            )
        for ((input, secret) in mailtoPrefixBypasses) {
            val out = sanitizeApprovalFreeText(input)
            assertFalse("leaked $secret in $out", out.contains(secret))
        }

        val commaBench1Start = System.nanoTime()
        sanitizeApprovalFreeText("a@b.c" + ",".repeat(25_000) + ":")
        val commaBench1Ms = (System.nanoTime() - commaBench1Start) / 1_000_000L
        assertTrue("Expected linear comma scan 1 (<1000ms), took ${commaBench1Ms}ms", commaBench1Ms < 1000L)

        val commaBench2Input = "a@" + ",".repeat(25_000) + ":x@y"
        val commaBench2Start = System.nanoTime()
        val commaBench2Out = sanitizeApprovalFreeText(commaBench2Input)
        val commaBench2Ms = (System.nanoTime() - commaBench2Start) / 1_000_000L
        assertTrue("Expected linear comma scan 2 (<1000ms), took ${commaBench2Ms}ms", commaBench2Ms < 1000L)
        assertFalse(commaBench2Out.contains(":x@y"))

        val bubbleHostInv =
            buildBubbleDirectApproval(
                parsedClean.toPart().copy(
                    host = "Bearer\u2061secretToken123",
                    effect =
                        ApprovalEffect(
                            action = "send",
                            recipients = listOf("--token\u2061flagSecret"),
                            account = "1\u2061https://user:pw@host/private/path",
                            reversible = true,
                            unreadable = emptyList(),
                        ),
                ),
                NativeChatContract.SessionAuthority,
                resources = zhRes,
            )
        assertFalse(bubbleHostInv.summary.contains("secretToken123"))
        assertFalse(bubbleHostInv.summary.contains("flagSecret"))
        assertFalse(bubbleHostInv.summary.contains("/private/path"))

        assertFalse("once" in oversizedPath.choices)
        assertFalse("once" in oversizedHost.choices)
        val oversizedWhyWithCmd =
            requireNotNull(nativeApproval(JSONObject(cleanBasePayload.toString()).put("why", over4096)))
        assertFalse(oversizedWhyWithCmd.allowPermanent)
        assertFalse("session" in oversizedWhyWithCmd.choices)
        assertTrue("once" in oversizedWhyWithCmd.choices)

        val nestedQueryOut = sanitizeApprovalFreeText("http://user:pw@host?redirect=https://u2:p2@h2/private/path")
        assertFalse(nestedQueryOut.contains("pw"))
        assertFalse(nestedQueryOut.contains("p2"))
        assertFalse(nestedQueryOut.contains("/private/path"))
        assertTrue(nestedQueryOut.contains("[路径已隐藏]"))

        val unknownScopeBubble =
            buildBubbleDirectApproval(
                parsedClean.toPart().copy(
                    boundary =
                        ApprovalBoundary(
                            host = "tool_host",
                            availability = "verified",
                            mounts = ApprovalBoundaryMounts("unknown", "verified", emptyList(), hostAccess = null),
                            network = ApprovalBoundaryNetwork("off", "verified"),
                        ),
                ),
                NativeChatContract.SessionAuthority,
                resources = zhRes,
            )
        assertFalse(unknownScopeBubble.canApproveInline)
        val unavailableBoundaryBubble =
            buildBubbleDirectApproval(
                parsedClean.toPart().copy(
                    boundary =
                        ApprovalBoundary(
                            host = "tool_host",
                            availability = "unavailable",
                            mounts = ApprovalBoundaryMounts("listed", "verified", listOf("notes"), hostAccess = false),
                            network = ApprovalBoundaryNetwork("off", "verified"),
                        ),
                ),
                NativeChatContract.SessionAuthority,
                resources = zhRes,
            )
        assertFalse(unavailableBoundaryBubble.canApproveInline)

        val bareAddressReview =
            buildApprovalReviewModel(
                Part.Approval(
                    requestId = "req-bare",
                    command = "mail user:cmdSecret@mail.test",
                    description = "desc user:descSecret@mail.test",
                    choices = listOf("once", "deny"),
                    risk = "high: user:riskSecret@mail.test",
                    path = "user:pathSecret@mail.test",
                ),
                resolvedDevice = null,
                resources = zhRes,
            )
        assertFalse(bareAddressReview.commandText.contains("cmdSecret"))
        assertFalse(bareAddressReview.summaryText.contains("descSecret"))
        assertFalse(bareAddressReview.summaryText.contains("riskSecret"))
        assertFalse(bareAddressReview.scopeFacts.any { it.value.contains("pathSecret") })

        // R10 regressions: SessionAuthority approval_kind, PlainDesktop empty-command oversized path,
        // ZWSP bearer/flag redaction, invisible-only recipients, oversized bubble fields, and 409 detail bounds.
        val authAccessOversized =
            requireNotNull(
                nativeApproval(
                    JSONObject(cleanBasePayload.toString())
                        .put("kind", "approval")
                        .put("approval_kind", "access")
                        .put("command", "")
                        .put("path", over4096),
                ),
            )
        assertEquals("access", authAccessOversized.kind)
        assertFalse("once" in authAccessOversized.choices)
        assertFalse(authAccessOversized.allowPermanent)

        val desktopOversizedPath =
            requireNotNull(
                nativeApproval(
                    JSONObject(cleanBasePayload.toString())
                        .put("kind", "command")
                        .put("command", "")
                        .put("path", over4096),
                ),
            )
        assertFalse("once" in desktopOversizedPath.choices)
        assertFalse(desktopOversizedPath.allowPermanent)

        val zwspCases =
            listOf(
                "Bearer\u200BsecretToken123" to "secretToken123",
                "Bearer\uFEFFsecretToken123" to "secretToken123",
                "--token\u200BflagSecret" to "flagSecret",
                "B\u200Bearer secretToken123" to "secretToken123",
            )
        for ((input, secret) in zwspCases) {
            val out = sanitizeApprovalFreeText(input)
            assertFalse("leaked $secret in $out", out.contains(secret))
        }

        val invisibleRecipPart =
            parsedClean.toPart().copy(
                effect = ApprovalEffect("send", listOf("\u200B"), "me@example.com", true, emptyList()),
            )
        assertTrue(
            buildApprovalReviewModel(invisibleRecipPart, resolvedDevice = null, resources = zhRes)
                .scopeFacts
                .first { it.label == "操作影响" }
                .value
                .contains("对象：未知"),
        )
        assertTrue(
            buildBubbleDirectApproval(invisibleRecipPart, NativeChatContract.SessionAuthority, resources = zhRes)
                .summary
                .contains("对象：未知"),
        )

        val bubbleOversizedWhy =
            buildBubbleDirectApproval(
                parsedClean.toPart().copy(why = APPROVAL_OVERSIZED_PLACEHOLDER),
                NativeChatContract.SessionAuthority,
                resources = zhRes,
            )
        assertFalse(bubbleOversizedWhy.canApproveInline)
        val bubbleOversizedMount =
            buildBubbleDirectApproval(
                parsedClean.toPart().copy(
                    boundary =
                        ApprovalBoundary(
                            host = "tool_host",
                            availability = "verified",
                            mounts = ApprovalBoundaryMounts("listed", "verified", listOf(APPROVAL_OVERSIZED_PLACEHOLDER), false),
                            network = ApprovalBoundaryNetwork("off", "verified"),
                        ),
                ),
                NativeChatContract.SessionAuthority,
                resources = zhRes,
            )
        assertFalse(bubbleOversizedMount.canApproveInline)

        val huge409Detail =
            extractServerErrorDetail(
                JSONObject().put("detail", "x".repeat(4200)).toString(),
            )
        assertEquals(APPROVAL_OVERSIZED_PLACEHOLDER, huge409Detail)
        val secret409 =
            runCatching {
                runBlocking {
                    withSkillConflictHandling<Unit> {
                        throw ApiException("user:skillSecret@mail.test", httpCode = 409)
                    }
                }
            }.exceptionOrNull() as? ApiException
        assertFalse(secret409?.message.orEmpty().contains("skillSecret"))

        // All negative fail-closed tests clone cleanBasePayload so each case isolates its own trigger.
        val badMounts =
            JSONObject(cleanBasePayload.toString())
                .put("boundary", JSONObject().put("host", "device").put("availability", "verified").put("mounts", "bad"))
        val badMountsParsed = requireNotNull(nativeApproval(badMounts))
        assertFalse(badMountsParsed.allowPermanent)
        assertFalse("session" in badMountsParsed.choices)

        val badRecipients =
            JSONObject(cleanBasePayload.toString())
                .put("effect", JSONObject().put("action", "send").put("recipients", "bad"))
        val badRecipParsed = requireNotNull(nativeApproval(badRecipients))
        assertFalse(badRecipParsed.allowPermanent)
        assertFalse("session" in badRecipParsed.choices)

        val dirtyBoundary =
            JSONObject(cleanBasePayload.toString())
                .put(
                    "boundary",
                    JSONObject()
                        .put("host", "invalid_host")
                        .put("mounts", JSONObject().put("host_access", "false")),
                )
        val dirtyBoundaryParsed = requireNotNull(nativeApproval(dirtyBoundary))
        assertFalse(dirtyBoundaryParsed.allowPermanent)
        assertFalse("session" in dirtyBoundaryParsed.choices)

        val dirtyEffect =
            JSONObject(cleanBasePayload.toString())
                .put("effect", JSONObject().put("action", "unknown_verb").put("reversible", "false"))
        val dirtyEffectParsed = requireNotNull(nativeApproval(dirtyEffect))
        assertFalse(dirtyEffectParsed.allowPermanent)
        assertFalse("session" in dirtyEffectParsed.choices)

        val over32 = JSONArray().apply { for (i in 0..32) put("item$i") }
        val fieldIssuePayloads =
            listOf(
                JSONObject(cleanBasePayload.toString()).put("boundary", JSONObject().put("host", "invalid_host")),
                JSONObject(cleanBasePayload.toString())
                    .put("boundary", JSONObject().put("mounts", JSONObject().put("host_access", true))),
                JSONObject(cleanBasePayload.toString())
                    .put(
                        "boundary",
                        JSONObject()
                            .put("host", "device")
                            .put("availability", "verified")
                            .put("mounts", JSONObject().put("scope", "listed").put("source", "verified"))
                            .put("network", JSONObject().put("policy", "on").put("source", "verified")),
                    ),
                JSONObject(cleanBasePayload.toString())
                    .put(
                        "boundary",
                        JSONObject()
                            .put("host", "device")
                            .put("availability", "verified")
                            .put(
                                "mounts",
                                JSONObject()
                                    .put("scope", "listed")
                                    .put("source", "verified")
                                    .put("paths", JSONObject.NULL),
                            ).put("network", JSONObject().put("policy", "on").put("source", "verified")),
                    ),
                JSONObject(cleanBasePayload.toString()).put("effect", JSONObject().put("action", "unknown_verb")),
                JSONObject(cleanBasePayload.toString())
                    .put("effect", JSONObject().put("action", JSONObject.NULL).put("recipients", JSONArray().put("a@b.test"))),
                JSONObject(cleanBasePayload.toString())
                    .put("effect", JSONObject().put("action", "send").put("recipients", JSONArray().put("a@b.test").put(123))),
                JSONObject(cleanBasePayload.toString())
                    .put("effect", JSONObject().put("action", "send").put("recipients", over32)),
                // Non-reusable effects (missing account / empty recipients / non-empty unreadable) block scope expansion.
                JSONObject(cleanBasePayload.toString())
                    .put("effect", JSONObject().put("action", "send").put("recipients", JSONArray().put("a@b.test"))),
                JSONObject(cleanBasePayload.toString())
                    .put("effect", JSONObject().put("action", "send").put("account", "me@b.test").put("recipients", JSONArray())),
                JSONObject(cleanBasePayload.toString())
                    .put(
                        "effect",
                        JSONObject()
                            .put("action", "send")
                            .put("account", "me@b.test")
                            .put("recipients", JSONArray().put("a@b.test"))
                            .put("unreadable", JSONArray().put("part.eml")),
                    ),
                JSONObject(cleanBasePayload.toString())
                    .put("rule_proposal", JSONObject().put("kind", "command_patterns").put("scope", "profile")),
                JSONObject(cleanBasePayload.toString())
                    .put(
                        "rule_proposal",
                        JSONObject()
                            .put("kind", "command_patterns")
                            .put("scope", "profile")
                            .put("pattern_keys", JSONArray()),
                    ),
                JSONObject(cleanBasePayload.toString())
                    .put(
                        "rule_proposal",
                        JSONObject()
                            .put("kind", "command_patterns")
                            .put("scope", "profile")
                            .put("pattern_keys", JSONArray().put("curl_net").put(123)),
                    ),
                JSONObject(cleanBasePayload.toString())
                    .put(
                        "rule_proposal",
                        JSONObject()
                            .put("kind", "command_patterns")
                            .put("scope", "profile")
                            .put("pattern_keys", over32),
                    ),
            )
        for (badFieldPayload in fieldIssuePayloads) {
            val badFieldParsed = requireNotNull(nativeApproval(badFieldPayload))
            assertFalse("Expected allowPermanent=false for $badFieldPayload", badFieldParsed.allowPermanent)
            assertFalse("Expected session blocked for $badFieldPayload", "session" in badFieldParsed.choices)
        }
    }

    @Test
    fun approvalIncludeContractsAndSaveRuleConnectionChecksAreEnforced() =
        runTest {
            val expectedStatuses =
                listOf(
                    "saved",
                    "already_covered",
                    "already_saved",
                    "pending",
                    "unknown",
                    "not_allowed",
                    "profile_gone",
                    "not_saved",
                )
            for (status in expectedStatuses) {
                assertEquals(status, ApprovalSaveRuleStatus.fromWire(status).wireValue)
            }
            assertEquals(ApprovalSaveRuleStatus.Unknown, ApprovalSaveRuleStatus.fromWire("unexpected_future"))

            assertEquals(RpcGateMode.WRITE, rpcGateMode("approval.save_rule"))
            assertTrue(
                chatCallAllowed(
                    NativeChatContract.PlainDesktop,
                    "approval.save_rule",
                    JSONObject().put("session_id", "s1").put("request_id", "ap-111"),
                ),
            )
            assertFalse(
                chatCallAllowed(
                    NativeChatContract.SessionAuthority,
                    "approval.save_rule",
                    JSONObject().put("session_id", "s1").put("request_id", "ap-111"),
                ),
            )

            // PlainDesktop allows include: []; SessionAuthority strictly rejects include: [].
            val desktopBase =
                JSONObject()
                    .put("session_id", "s1")
                    .put("request_id", "ap-111")
                    .put("choice", "once")
            assertTrue(
                chatCallAllowed(
                    NativeChatContract.PlainDesktop,
                    "approval.respond",
                    JSONObject(desktopBase.toString()).put("include", JSONArray()),
                ),
            )
            assertFalse(
                chatCallAllowed(
                    NativeChatContract.PlainDesktop,
                    "approval.respond",
                    JSONObject(desktopBase.toString()).put("include", JSONArray().put(1).put(1)),
                ),
            )
            assertFalse(
                chatCallAllowed(
                    NativeChatContract.PlainDesktop,
                    "approval.respond",
                    JSONObject(desktopBase.toString()).put("choice", "deny").put("include", JSONArray()),
                ),
            )

            val authBase =
                JSONObject()
                    .put("session_id", "s1")
                    .put("prompt_id", "ap-111")
                    .put("execution_generation", 1L)
                    .put("choice", "once")
            assertTrue(
                chatCallAllowed(
                    NativeChatContract.SessionAuthority,
                    "approval.respond",
                    JSONObject(authBase.toString()).put("include", JSONArray().put(1)),
                ),
            )
            assertFalse(
                chatCallAllowed(
                    NativeChatContract.SessionAuthority,
                    "approval.respond",
                    JSONObject(authBase.toString()).put("include", JSONArray()),
                ),
            )
            assertFalse(
                chatCallAllowed(
                    NativeChatContract.SessionAuthority,
                    "approval.respond",
                    JSONObject(authBase.toString()).put("choice", "deny").put("include", JSONArray().put(1)),
                ),
            )

            // Batched jobs cards forbid allow without explicit include on BOTH contracts; deny remains allowed.
            val jobCard =
                Part.Approval(
                    "request",
                    "batch",
                    "test",
                    listOf("once", "session", "always", "deny"),
                    allowPermanent = true,
                    jobs = listOf(ApprovalJobInfo(1, "j1", "s1")),
                )
            assertFalse(jobCard.canExpandScope())
            assertFalse(jobCard.canRespond("once", NativeChatContract.PlainDesktop, include = null))
            assertFalse(jobCard.canRespond("once", NativeChatContract.SessionAuthority, include = null))
            assertTrue(jobCard.canRespond("once", NativeChatContract.PlainDesktop, include = emptyList()))
            assertFalse(jobCard.canRespond("once", NativeChatContract.SessionAuthority, include = emptyList()))
            assertTrue(jobCard.canRespond("deny", NativeChatContract.PlainDesktop, include = null))
            assertTrue(jobCard.canRespond("deny", NativeChatContract.SessionAuthority, include = null))

            var sentDesktopParams: JSONObject? = null
            val desktopWire =
                AuthoritySocketFixture { method, params ->
                    assertEquals("approval.respond", method)
                    sentDesktopParams = params
                    JSONObject().put("resolved", 1)
                }
            val desktopConn = desktopWire.attach(sessionAuthority = false)
            try {
                assertTrue(runCatching { desktopConn.respondNativeApproval("a", null, jobCard, "once", include = null) }.isFailure)
                assertEquals(
                    NativePromptStatus.Resolved,
                    desktopConn.respondNativeApproval("a", null, jobCard, "once", include = emptyList()),
                )
                assertEquals(0, requireNotNull(sentDesktopParams).getJSONArray("include").length())
                assertTrue(runCatching { desktopConn.respondNativeApproval("a", null, jobCard, "deny", include = listOf(1)) }.isFailure)
                assertTrue(runCatching { desktopConn.respondNativeApproval("a", null, jobCard, "once", include = listOf(2)) }.isFailure)
                assertTrue(runCatching { desktopConn.respondNativeApproval("a", null, jobCard, "once", include = listOf(1, 1)) }.isFailure)
            } finally {
                desktopConn.close()
            }

            var sentAuthParams: JSONObject? = null
            val authWire =
                AuthoritySocketFixture { method, params ->
                    assertEquals("approval.respond", method)
                    sentAuthParams = params
                    JSONObject().put("prompt_id", "request").put("status", "resolved")
                }
            val authConn = authWire.attach(sessionAuthority = true)
            try {
                assertTrue(runCatching { authConn.respondNativeApproval("a", 4L, jobCard, "once", include = null) }.isFailure)
                assertTrue(runCatching { authConn.respondNativeApproval("a", 4L, jobCard, "once", include = emptyList()) }.isFailure)
                assertEquals(
                    NativePromptStatus.Resolved,
                    authConn.respondNativeApproval("a", 4L, jobCard, "once", include = listOf(1)),
                )
                assertEquals(1, requireNotNull(sentAuthParams).getJSONArray("include").getInt(0))
                assertTrue(runCatching { authConn.saveApprovalRule("a", "request") }.isFailure)
            } finally {
                authConn.close()
            }

            // saveApprovalRule checks PlainDesktop, owner echo, malformed/nested ref, missing status, and sanitizes pattern_keys.
            var saveReply = JSONObject()
            val saveWire =
                AuthoritySocketFixture { method, _ ->
                    assertEquals("approval.save_rule", method)
                    saveReply
                }
            val saveConn = saveWire.attach(sessionAuthority = false)
            try {
                saveReply =
                    JSONObject()
                        .put("status", "saved")
                        .put("request_id", "request")
                        .put("pattern_keys", JSONArray(listOf("curl_\u202Enet")))
                val ok = saveConn.saveApprovalRule("a", "request")
                assertEquals(ApprovalSaveRuleStatus.Saved, ok.status)
                assertEquals(listOf("curl_net"), ok.patternKeys)

                val over32Keys = JSONArray().apply { for (i in 0..32) put("k$i") }
                val badReplies =
                    listOf(
                        JSONObject().put("status", "saved").put("request_id", "wrong-id"),
                        JSONObject().put("status", "saved").put("ref", "malformed"),
                        JSONObject().put("status", "saved").put("ref", JSONObject()),
                        JSONObject().put("status", "saved").put("ref", JSONObject().put("session_id", "a").put("ref", JSONObject())),
                        JSONObject().put("status", "saved").put("ref", JSONObject().put("session_id", "a").put("status", "not_saved")),
                        JSONObject().put("status", "saved").put("pattern_keys", "bad"),
                        JSONObject().put("status", "saved").put("pattern_keys", JSONArray().put(123)),
                        JSONObject().put("status", "saved").put("pattern_keys", JSONArray().put("   ")),
                        JSONObject().put("status", "saved").put("pattern_keys", JSONArray().put("k".repeat(257))),
                        JSONObject().put("status", "saved").put("pattern_keys", over32Keys),
                        JSONObject(),
                    )
                for (bad in badReplies) {
                    saveReply = bad
                    val err = runCatching { saveConn.saveApprovalRule("a", "request") }.exceptionOrNull() as? ApiException
                    assertTrue("Expected ApiException(maybeAccepted=true) for $bad", err?.maybeAccepted == true)
                }
            } finally {
                saveConn.close()
            }
        }

    @Test
    fun liveVoiceStatusParsesAutoCandidatesAndSkillConflictPreservesCancellation() =
        runBlocking {
            assertEquals("gpt-live-1.2", NOUS_LIVE_MODEL)
            assertEquals(listOf("gpt-live-1.2", "gpt-live-1.1", "gpt-live-1"), GPT_LIVE_MODELS)
            val statusJson =
                JSONObject()
                    .put("ok", true)
                    .put("available", true)
                    .put("selected", "auto")
                    .put("engine", "gpt-live")
                    .put(
                        "auto_candidates",
                        JSONArray(
                            listOf("gpt-live", "chained", "grok-live", "elevenlabs-live", "bogus", "gemini-live", "gpt-live"),
                        ),
                    ).toString()
            val http = fakeClient { req -> jsonResponse(req, 200, statusJson) }
            val voiceClient = LiveVoiceClient("https://hermes.example.test/".toHttpUrl(), http)
            val status = voiceClient.getLiveStatus()
            assertEquals(
                listOf(LiveVoiceChatMode.GPT_LIVE, LiveVoiceChatMode.GROK_LIVE, LiveVoiceChatMode.GEMINI_LIVE),
                status.autoCandidates,
            )

            // Valid refresh X-Hermes-Login-Id overrides fallbackLoginId; duplicate header falls back to body login_id.
            val overrideClient =
                fakeClient { req ->
                    jsonResponse(
                        req,
                        200,
                        JSONObject()
                            .put("access_token", "acc_ov")
                            .put("refresh_token", "ref_ov")
                            .put("token_type", "Bearer")
                            .put("user_id", "u1")
                            .put("provider", "nous")
                            .put("expires_at", System.currentTimeMillis() / 1000 + 3600)
                            .toString(),
                        loginIdHeader = "native:override",
                    )
                }
            val overrideProtocol = HermesLoginProtocol("https://hermes.example.test/".toHttpUrl(), overrideClient)
            val dupBase = NativeCredentials("acc_0", "ref_0", System.currentTimeMillis() / 1000 + 60, "u1", provider = "nous")
            val overridden =
                requireNotNull(
                    overrideProtocol.refresh(
                        overrideProtocol.refreshCall(dupBase),
                        expectedProvider = "nous",
                        fallbackLoginId = "native:old",
                    ),
                )
            assertEquals("native:override", overridden.loginId)

            val dupHeaderClient =
                fakeClient { req ->
                    Response
                        .Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .addHeader("X-Hermes-Login-Id", "native:first")
                        .addHeader("X-Hermes-Login-Id", "native:second")
                        .body(
                            JSONObject()
                                .put("access_token", "acc_dup")
                                .put("refresh_token", "ref_dup")
                                .put("token_type", "Bearer")
                                .put("user_id", "u1")
                                .put("provider", "nous")
                                .put("login_id", "native:body")
                                .put("expires_at", System.currentTimeMillis() / 1000 + 3600)
                                .toString()
                                .toResponseBody("application/json".toMediaType()),
                        ).build()
                }
            val dupProtocol = HermesLoginProtocol("https://hermes.example.test/".toHttpUrl(), dupHeaderClient)
            val dupRefreshed =
                requireNotNull(
                    dupProtocol.refresh(dupProtocol.refreshCall(dupBase), expectedProvider = "nous", fallbackLoginId = "native:fb"),
                )
            assertEquals("native:body", dupRefreshed.loginId)

            val dupNoBodyClient =
                fakeClient { req ->
                    Response
                        .Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .addHeader("X-Hermes-Login-Id", "native:first")
                        .addHeader("X-Hermes-Login-Id", "native:second")
                        .body(
                            JSONObject()
                                .put("access_token", "acc_dup2")
                                .put("refresh_token", "ref_dup2")
                                .put("token_type", "Bearer")
                                .put("user_id", "u1")
                                .put("provider", "nous")
                                .put("expires_at", System.currentTimeMillis() / 1000 + 3600)
                                .toString()
                                .toResponseBody("application/json".toMediaType()),
                        ).build()
                }
            val dupNoBodyProtocol = HermesLoginProtocol("https://hermes.example.test/".toHttpUrl(), dupNoBodyClient)
            val dupNoBodyRefreshed =
                requireNotNull(
                    dupNoBodyProtocol.refresh(
                        dupNoBodyProtocol.refreshCall(dupBase),
                        expectedProvider = "nous",
                        fallbackLoginId = "native:fb",
                    ),
                )
            assertEquals("native:fb", dupNoBodyRefreshed.loginId)

            try {
                withSkillConflictHandling {
                    throw ApiException("操作冲突或该设置由管理员锁定", httpCode = 409)
                }
                fail("Expected ApiException(409)")
            } catch (error: ApiException) {
                assertEquals(409, error.httpCode)
                assertFalse(error.retryable)
                assertEquals("该技能已被撤回或存在同名冲突，请刷新后核对", error.message)
            }

            try {
                withSkillConflictHandling {
                    throw CancellationException("cancelled")
                }
                fail("Expected CancellationException")
            } catch (_: CancellationException) {
                // Must propagate cancellation cleanly.
            }
        }

    @Test
    fun r11UnicodeSpaceZeroWidthAndOversizedReviewGuardsHold() {
        val base =
            JSONObject()
                .put("prompt_id", "ap-r11")
                .put("command", "echo ok")
                .put("description", "desc")
                .put("allow_permanent", true)
                .put("choices", JSONArray(listOf("once", "session", "always", "deny")))

        // H1: NBSP / figure space / narrow NBSP never pass effect reuse, command concreteness, or required path/host checks.
        for (sp in listOf("\u00A0", "\u2007", "\u202F")) {
            val blankEffect =
                JSONObject(base.toString())
                    .put(
                        "effect",
                        JSONObject()
                            .put("action", "send")
                            .put("account", sp)
                            .put("recipients", JSONArray().put(sp)),
                    )
            val parsedEffect = requireNotNull(nativeApproval(blankEffect))
            assertFalse("Expected allowPermanent=false for space ${sp.first().code}", parsedEffect.allowPermanent)
            assertFalse("Expected session blocked for space ${sp.first().code}", "session" in parsedEffect.choices)

            val directBlankEffect =
                parsedEffect.toPart().copy(
                    effect = ApprovalEffect("send", listOf(sp), sp, true, emptyList()),
                )
            val effectFact =
                buildApprovalReviewModel(directBlankEffect, resolvedDevice = null, resources = zhRes)
                    .scopeFacts
                    .first { it.label == "操作影响" }
                    .value
            assertTrue("Expected 对象：未知 in $effectFact", effectFact.contains("对象：未知"))
            assertTrue("Expected 账号：未知 in $effectFact", effectFact.contains("账号：未知"))

            val blankCmd = requireNotNull(nativeApproval(JSONObject(base.toString()).put("command", sp)))
            assertFalse(blankCmd.allowPermanent)
            assertFalse("session" in blankCmd.choices)

            assertNull(nativeApproval(JSONObject(base.toString()).put("kind", "access").put("path", sp)))
            assertNull(nativeApproval(JSONObject(base.toString()).put("kind", "network").put("host", sp)))
        }

        // M2: Auth schemes (Token/Digest/short Bearer) and ZWSP inside secrets are redacted without altering non-secret stripping.
        val m2Cases =
            listOf(
                "Authorization: Token\u200BsecretToken123" to "secretToken123",
                "Authorization: Digest\u200BsecretToken123" to "secretToken123",
                "Authorization: Bearer\u200Babc123" to "abc123",
                "Bearer\u200Bfoo\u200Bbar123" to "foobar123",
                "B\u200Bearer\u200Bfoo\u200Bbar123" to "foobar123",
                "--token\u200Bfoo\u200Bbar123" to "foobar123",
                "cmd\u200B--token\u200Bsecret123" to "secret123",
            )
        for ((input, secret) in m2Cases) {
            val out = sanitizeApprovalFreeText(input)
            assertFalse("leaked $secret in $out", out.contains(secret))
            assertTrue(
                "missing redaction marker in $out",
                out.contains("[REDACTED]") || out.contains("[凭据已隐藏]"),
            )
        }
        assertEquals("okend", sanitizeApprovalFreeText("ok\u009B\u200B\uFEFFend"))

        // L1: Direct Part.Approval rejects ZWSP/NBSP/oversized placeholders as missingAction.
        val directCases =
            listOf(
                Part.Approval("d1", "", "", listOf("once", "deny"), path = "\u200B"),
                Part.Approval("d2", "", "", listOf("once", "deny"), path = "\u00A0"),
                Part.Approval("d3", "", "", listOf("once", "deny"), path = APPROVAL_OVERSIZED_PLACEHOLDER),
                Part.Approval("d4", "", "", listOf("once", "deny"), host = APPROVAL_OVERSIZED_PLACEHOLDER),
                Part.Approval("d5", "\u00A0", "", listOf("once", "deny")),
                Part.Approval("d6", APPROVAL_OVERSIZED_PLACEHOLDER, "", listOf("once", "deny")),
            )
        for (part in directCases) {
            val model = buildApprovalReviewModel(part, resolvedDevice = null, resources = zhRes)
            assertTrue("Expected missingAction=true for ${part.requestId}", model.missingAction)
        }
        val oversizedPathModel =
            buildApprovalReviewModel(
                Part.Approval("d3", "", "", listOf("once", "deny"), path = APPROVAL_OVERSIZED_PLACEHOLDER),
                resolvedDevice = null,
                resources = zhRes,
            )
        assertTrue(oversizedPathModel.scopeFacts.any { it.label == "路径" && it.value == APPROVAL_OVERSIZED_PLACEHOLDER })
        val oversizedHostModel =
            buildApprovalReviewModel(
                Part.Approval("d4", "", "", listOf("once", "deny"), host = APPROVAL_OVERSIZED_PLACEHOLDER),
                resolvedDevice = null,
                resources = zhRes,
            )
        assertTrue(oversizedHostModel.scopeFacts.any { it.label == "目标主机" && it.value == APPROVAL_OVERSIZED_PLACEHOLDER })
    }

    @Test
    fun r12SentinelRedactionDeepUrlsBubbleParityAndSaveRuleSpacesHold() =
        runTest {
            // H1: All isApprovalDroppedControl code points (VS, BEL, CSI, Arabic format, Plane-14 tag) split scheme/flag boundaries.
            val h1Cases =
                listOf(
                    "Bearer\uFE00secretToken123" to "secretToken123",
                    "Basic\u009BsecretToken123" to "secretToken123",
                    "--token\uFE00flagSecret" to "flagSecret",
                    "--password\u0007mySecret123" to "mySecret123",
                    "--token\uDB40\uDC20flagSecret" to "flagSecret",
                    "Bearer\u0600secretToken123" to "secretToken123",
                    "cmd\uFE00--token\u200Bsecret123" to "secret123",
                    "cmd\uFE00--token=secret123" to "secret123",
                    "cmd\uFE00--token secret123" to "secret123",
                    "foo\uFE00Bearer secretToken123" to "secretToken123",
                    "Authorization: T\u0007oken\uFE00abc\uDB40\uDC20123" to "abc123",
                )
            for ((input, secret) in h1Cases) {
                val out = sanitizeApprovalFreeText(input)
                assertFalse("leaked $secret in $out", out.contains(secret))
                assertTrue(
                    "missing redaction marker in $out",
                    out.contains("[REDACTED]") || out.contains("[凭据已隐藏]"),
                )
            }
            assertEquals("okend", sanitizeApprovalFreeText("ok\u009B\u200B\uFEFFend"))

            // L1: 6-level deeply nested query URLs redact all passwords, all paths, and the trailing fragment linearly.
            val deepUrl =
                "https://u0:p0@h0.test/s0" +
                    "?n1=https://u1:p1@h1.test/s1" +
                    "?n2=https://u2:p2@h2.test/s2" +
                    "?n3=https://u3:p3@h3.test/s3" +
                    "?n4=https://u4:p4@h4.test/s4" +
                    "?n5=https://u5:p5@h5.test/s5" +
                    "?n6=https://u6:p6@h6.test/s6#fragSecret"
            val maskedDeep = sanitizeApprovalFreeText(deepUrl)
            for (i in 0..6) {
                assertFalse("leaked p$i in $maskedDeep", maskedDeep.contains("p$i"))
                assertFalse("leaked /s$i in $maskedDeep", maskedDeep.contains("/s$i"))
            }
            assertFalse("leaked fragment in $maskedDeep", maskedDeep.contains("fragSecret"))

            // L2 + L3: Invisible runsOn/why/unreadable are omitted; device/unknown boundaries block inline bubble approve.
            val invisibleMeta =
                Part.Approval(
                    requestId = "r12-meta",
                    command = "echo hi",
                    description = "",
                    choices = listOf("once", "deny"),
                    runsOn = "\u200B",
                    why = "\u200B",
                    effect = ApprovalEffect("send", listOf("bob@example.com"), "me@example.com", true, listOf("\u200B")),
                )
            val metaModel = buildApprovalReviewModel(invisibleMeta, resolvedDevice = null, resources = zhRes)
            assertTrue(metaModel.scopeFacts.none { it.label == "运行位置" || it.label == "触发原因" })
            assertFalse(
                buildBubbleDirectApproval(invisibleMeta, NativeChatContract.SessionAuthority, resources = zhRes)
                    .summary
                    .contains("未读取："),
            )

            val baseApproval = Part.Approval("r12-b", "echo hi", "", listOf("once", "deny"))
            val fullReviewBoundaries =
                listOf(
                    ApprovalBoundary(
                        host = "tool_host",
                        availability = "verified",
                        mounts = ApprovalBoundaryMounts("device", "verified", emptyList(), false),
                        network = ApprovalBoundaryNetwork("off", "verified"),
                    ),
                    ApprovalBoundary(
                        host = "tool_host",
                        availability = "unknown",
                        mounts = ApprovalBoundaryMounts("listed", "verified", listOf("notes"), false),
                        network = ApprovalBoundaryNetwork("off", "verified"),
                    ),
                    ApprovalBoundary(
                        host = "tool_host",
                        availability = "verified",
                        mounts = ApprovalBoundaryMounts("listed", "verified", listOf("notes"), false),
                        network = ApprovalBoundaryNetwork("unknown", "verified"),
                    ),
                )
            for (boundary in fullReviewBoundaries) {
                val bubble =
                    buildBubbleDirectApproval(
                        baseApproval.copy(boundary = boundary),
                        NativeChatContract.SessionAuthority,
                        resources = zhRes,
                    )
                assertFalse("Expected inline approve blocked for $boundary", bubble.canApproveInline)
            }

            // L4: saveApprovalRule rejects pattern_keys containing only NBSP.
            val saveWire =
                AuthoritySocketFixture { method, _ ->
                    assertEquals("approval.save_rule", method)
                    JSONObject()
                        .put("status", "saved")
                        .put("request_id", "request")
                        .put("pattern_keys", JSONArray().put("\u00A0"))
                }
            val saveConn = saveWire.attach(sessionAuthority = false)
            try {
                val err = runCatching { saveConn.saveApprovalRule("a", "request") }.exceptionOrNull() as? ApiException
                assertTrue("Expected ApiException(maybeAccepted=true)", err?.maybeAccepted == true)
            } finally {
                saveConn.close()
            }
        }

    @Test
    fun r13SentinelBypassFixesEffectValidationFlatUrlAndMountPathParityHold() {
        // H1: Quoted flags, intra-flag splits, API-key headers, non-dashed assignments, and known-token prefixes.
        val h1R13Cases =
            listOf(
                "echo \"--token\u200Bsecret123\"" to "secret123",
                "echo \"--token secret123\"" to "secret123",
                "env \"password=secret123\"" to "secret123",
                "--to\u200Bken\u200Bsecret123" to "secret123",
                "--pass\u200Bword\u200Bsecret123" to "secret123",
                "foo\u200BX-API-Key:secret123" to "secret123",
                "foo\u200BX-\u200BAPI-Key:\u200Bsecret123" to "secret123",
                "cmd\u200Bpassword=secret123" to "secret123",
                "cmd\u200Btoken=secret123" to "secret123",
                "foo\u200Bsk-live-1234567890abcdef1234" to "1234567890abcdef1234",
            )
        for ((input, secret) in h1R13Cases) {
            val out = sanitizeApprovalFreeText(input)
            assertFalse("leaked $secret in $out", out.contains(secret))
            assertTrue(
                "missing redaction marker in $out",
                out.contains("[REDACTED]") || out.contains("[凭据已隐藏]"),
            )
        }
        assertEquals("okend", sanitizeApprovalFreeText("ok\u009B\u200B\uFEFFend"))

        // M2: Blank/invisible-only entries in effect.recipients or effect.unreadable block scope expansion.
        val base =
            JSONObject()
                .put("prompt_id", "ap-r13")
                .put("command", "echo ok")
                .put("description", "desc")
                .put("allow_permanent", true)
                .put("choices", JSONArray(listOf("once", "session", "always", "deny")))
        val m2Effects =
            listOf(
                JSONObject()
                    .put("action", "send")
                    .put("account", "me@b.test")
                    .put("recipients", JSONArray().put("a@b.test").put("\u200B")),
                JSONObject()
                    .put("action", "send")
                    .put("account", "me@b.test")
                    .put("recipients", JSONArray().put("a@b.test").put("\u00A0")),
                JSONObject()
                    .put("action", "send")
                    .put("account", "me@b.test")
                    .put("recipients", JSONArray().put("a@b.test"))
                    .put("unreadable", JSONArray().put("\u200B")),
                JSONObject()
                    .put("action", "send")
                    .put("account", "me@b.test")
                    .put("recipients", JSONArray().put("a@b.test"))
                    .put("unreadable", JSONArray().put("\u00A0")),
            )
        for (effect in m2Effects) {
            val parsed = requireNotNull(nativeApproval(JSONObject(base.toString()).put("effect", effect)))
            assertFalse("Expected allowPermanent=false for $effect", parsed.allowPermanent)
            assertFalse("Expected session blocked for $effect", "session" in parsed.choices)
        }

        // L5: Long >32-char scheme prefix and multi-URL pending fragment flushing stay strictly linear and mask cleanly.
        val longPrefix = "a".repeat(40) + "https://u:p@h.test/secretPath#frag"
        val maskedLong = sanitizeApprovalFreeText(longPrefix)
        assertFalse(maskedLong.contains("secretPath"))
        assertFalse(maskedLong.contains("frag"))
        assertFalse(maskedLong.contains("u:p@"))

        val multiUrl = "https://u0:p0@h0.test/s0?x=1#fragA https://u1:p1@h1.test/s1"
        val maskedMulti = sanitizeApprovalFreeText(multiUrl)
        assertFalse(maskedMulti.contains("p0"))
        assertFalse(maskedMulti.contains("/s0"))
        assertFalse(maskedMulti.contains("fragA"))
        assertFalse(maskedMulti.contains("p1"))
        assertFalse(maskedMulti.contains("/s1"))
        assertTrue(maskedMulti.contains("https://[REDACTED]@h1.test/[路径已隐藏]"))

        // L6: Visually blank boundary.mounts.paths entries are filtered cleanly without leading separator.
        val mountPart =
            Part.Approval(
                requestId = "r13-mount",
                command = "echo hi",
                description = "",
                choices = listOf("once", "deny"),
                boundary =
                    ApprovalBoundary(
                        host = "tool_host",
                        availability = "verified",
                        mounts = ApprovalBoundaryMounts("listed", "verified", listOf("\u200B", "notes"), false),
                        network = ApprovalBoundaryNetwork("off", "verified"),
                    ),
            )
        val reviewBoundary =
            buildApprovalReviewModel(mountPart, resolvedDevice = null, resources = zhRes)
                .scopeFacts
                .first { it.label == "执行边界" }
                .value
        assertTrue("Unexpected blank mount preview in $reviewBoundary", reviewBoundary.contains("仅列出路径：notes["))
        val bubbleSummary =
            buildBubbleDirectApproval(mountPart, NativeChatContract.SessionAuthority, resources = zhRes).summary
        assertTrue("Unexpected blank mount preview in $bubbleSummary", bubbleSummary.contains("仅列出路径：notes["))
    }

    @Test
    fun r14MultiSegmentSentinelsBubbleMountCapPunctFragAndParityHold() {
        // H1: Multi-segment and leading-delimiter prefixed keys are redacted even when a second secret is present.
        val h1R14Cases =
            listOf(
                Triple("cmd\u200Bmy_app_password=secret123 Bearer 12345678", listOf("secret123", "12345678"), 2),
                Triple("foo\u200B--my_app_token=pw2\u200B--token\u200Bsecret123", listOf("pw2", "secret123"), 2),
                Triple("foo\u200B--my_app_password=pw2\u200B--token\u200Bsecret123", listOf("pw2", "secret123"), 2),
                Triple("env\u200B_password=secret123 Bearer 12345678", listOf("secret123", "12345678"), 2),
            )
        for ((input, secrets, expectedMarkers) in h1R14Cases) {
            val out = sanitizeApprovalFreeText(input)
            for (secret in secrets) {
                assertFalse("leaked $secret in $out", out.contains(secret))
            }
            assertEquals("Expected $expectedMarkers markers in $out", expectedMarkers, out.split("[REDACTED]").size - 1)
        }
        assertEquals("Bearer [REDACTED] okend", sanitizeApprovalFreeText("Bearer 12345678 ok\u200Bend"))
        assertEquals("okend", sanitizeApprovalFreeText("ok\u009B\u200B\uFEFFend"))

        // M2: Listed mounts exceeding 2 visible paths or 60 chars route bubble to full review; <=2 short stays inline.
        val base = Part.Approval("r14-m", "echo hi", "", listOf("once", "deny"))
        val twoShort =
            base.copy(
                boundary =
                    ApprovalBoundary(
                        host = "tool_host",
                        availability = "verified",
                        mounts = ApprovalBoundaryMounts("listed", "verified", listOf("a", "b"), false),
                        network = ApprovalBoundaryNetwork("off", "verified"),
                    ),
            )
        assertTrue(buildBubbleDirectApproval(twoShort, NativeChatContract.SessionAuthority, resources = zhRes).canApproveInline)
        val baseBoundary = requireNotNull(twoShort.boundary)
        val threePaths =
            twoShort.copy(
                boundary =
                    baseBoundary.copy(
                        mounts = ApprovalBoundaryMounts("listed", "verified", listOf("a", "b", "c"), false),
                    ),
            )
        assertFalse(buildBubbleDirectApproval(threePaths, NativeChatContract.SessionAuthority, resources = zhRes).canApproveInline)
        val longPath =
            twoShort.copy(
                boundary =
                    baseBoundary.copy(
                        mounts = ApprovalBoundaryMounts("listed", "verified", listOf("p".repeat(61)), false),
                    ),
            )
        assertFalse(buildBubbleDirectApproval(longPath, NativeChatContract.SessionAuthority, resources = zhRes).canApproveInline)

        // L4: Punctuation right before ?/# still strips secret path and fragment while preserving punctuation.
        val punctFrag = sanitizeApprovalFreeText("http://u:p@h.test/secretPath)#fragSecret")
        assertFalse(punctFrag.contains("secretPath"))
        assertFalse(punctFrag.contains("fragSecret"))
        assertTrue(punctFrag.contains(")"))
        val punctQueryFrag = sanitizeApprovalFreeText("http://u:p@h.test/secretPath)?a=1#fragSecret")
        assertFalse(punctQueryFrag.contains("secretPath"))
        assertFalse(punctQueryFrag.contains("fragSecret"))
        assertTrue(punctQueryFrag.contains(")"))

        // L5: Shared runsOn wording, schedule titles, and honest ruleProposal copy.
        val sched =
            Part.Approval(
                requestId = "r14-s",
                command = "run job",
                description = "",
                choices = listOf("once", "deny"),
                kind = "schedule",
                runsOn = "device",
                ruleProposal = ApprovalRuleProposal("command_patterns", "profile", listOf("k1")),
            )
        val schedModel = buildApprovalReviewModel(sched, resolvedDevice = null, resources = zhRes)
        assertEquals("定时任务审批", schedModel.title)
        assertEquals("你的设备", schedModel.scopeFacts.first { it.label == "运行位置" }.value)
        assertTrue(
            schedModel.scopeFacts
                .first { it.label == "规则建议" }
                .value
                .contains("可在桌面端保存"),
        )
        val schedEditModel = buildApprovalReviewModel(sched.copy(kind = "schedule_edit"), resolvedDevice = null, resources = zhRes)
        assertEquals("定时任务修改审批", schedEditModel.title)
        val schedBubble = buildBubbleDirectApproval(sched, NativeChatContract.SessionAuthority, resources = zhRes).summary
        assertTrue(schedBubble.contains("你的设备"))
        assertTrue(schedBubble.contains("可在桌面端保存"))

        // L6: Redacted-only command is missingAction, while raw root path "/" stays concrete.
        assertTrue(
            buildApprovalReviewModel(
                Part.Approval("red", "[REDACTED]", "", listOf("once", "deny")),
                resolvedDevice = null,
                resources = zhRes,
            ).missingAction,
        )
        assertFalse(
            buildApprovalReviewModel(
                Part.Approval("root", "", "", listOf("once", "deny"), kind = "access", path = "/"),
                resolvedDevice = null,
                resources = zhRes,
            ).missingAction,
        )

        // L7: Blank/invisible entries in boundary.mounts.paths block scope expansion.
        for (badPath in listOf("\u200B", "\u00A0")) {
            val payload =
                JSONObject()
                    .put("prompt_id", "ap-r14-l7")
                    .put("command", "echo ok")
                    .put("description", "desc")
                    .put("allow_permanent", true)
                    .put("choices", JSONArray(listOf("once", "session", "always", "deny")))
                    .put(
                        "boundary",
                        JSONObject()
                            .put("host", "tool_host")
                            .put("availability", "verified")
                            .put(
                                "mounts",
                                JSONObject()
                                    .put("scope", "listed")
                                    .put("source", "verified")
                                    .put("paths", JSONArray().put(badPath).put("notes")),
                            ).put("network", JSONObject().put("policy", "off").put("source", "verified")),
                    )
            val parsed = requireNotNull(nativeApproval(payload))
            assertFalse(parsed.allowPermanent)
            assertFalse("session" in parsed.choices)
        }
    }

    @Test
    fun r15PrefixIntraSplitHostPunctSlashOversized409AndTokenParityHold() =
        runBlocking {
            // H1: Intra-prefix and pre-delimiter invisible splits are redacted without harming plain stripping.
            val h1R15Cases =
                listOf(
                    "cmd\u200B--m\u200By_token\u200Bsecret123",
                    "cmd\u200B--my\u200B_app_token\u200Bsecret123",
                    "cmd\u200B--my\u200B_app_to\u200Bken\u200Bsecret123",
                    "cmd\u200Bmy\u200B_app_password=secret123",
                )
            for (input in h1R15Cases) {
                val out = sanitizeApprovalFreeText(input)
                assertFalse("leaked secret123 in $out", out.contains("secret123"))
                assertTrue("missing [REDACTED] in $out", out.contains("[REDACTED]"))
            }
            assertEquals("okend", sanitizeApprovalFreeText("ok\u009B\u200B\uFEFFend"))

            // L1: Oversized 409 detail falls back to generic conflict message without placeholder noise.
            val err409 =
                runCatching {
                    withSkillConflictHandling<Unit> {
                        throw ApiException("x".repeat(4200), httpCode = 409)
                    }
                }.exceptionOrNull() as? ApiException
            assertEquals("该技能已被撤回或存在同名冲突，请刷新后核对", err409?.message)

            // L2: Trailing punctuation before / still redacts /secretPath and #frag while preserving ).
            val punctSlash = sanitizeApprovalFreeText("http://u:p@h.test)/secretPath#frag")
            assertFalse(punctSlash.contains("secretPath"))
            assertFalse(punctSlash.contains("frag"))
            assertTrue(punctSlash.contains(")"))
            assertTrue(punctSlash.contains("/[路径已隐藏]"))

            // L3: Truncated mount/recipient lists display "+" so UI never understates item count.
            val over64 = JSONArray().apply { for (i in 0..64) put("p$i") }
            val over32 = JSONArray().apply { for (i in 0..32) put("u$i@example.test") }
            val truncPayload =
                JSONObject()
                    .put("prompt_id", "ap-r15-l3")
                    .put("command", "echo ok")
                    .put("description", "desc")
                    .put("choices", JSONArray(listOf("once", "deny")))
                    .put(
                        "boundary",
                        JSONObject()
                            .put("host", "tool_host")
                            .put("availability", "verified")
                            .put(
                                "mounts",
                                JSONObject()
                                    .put("scope", "listed")
                                    .put("source", "verified")
                                    .put("paths", over64),
                            ).put("network", JSONObject().put("policy", "off").put("source", "verified")),
                    ).put(
                        "effect",
                        JSONObject()
                            .put("action", "send")
                            .put("account", "me@example.test")
                            .put("recipients", over32),
                    )
            val parsedTrunc = requireNotNull(nativeApproval(truncPayload))
            assertTrue(parsedTrunc.boundary?.mounts?.pathsTruncated == true)
            assertTrue(parsedTrunc.effect?.recipientsTruncated == true)
            val truncReview = buildApprovalReviewModel(parsedTrunc.toPart(), resolvedDevice = null, resources = zhRes)
            assertTrue(
                truncReview.scopeFacts
                    .first { it.label == "执行边界" }
                    .value
                    .contains("64+ 项"),
            )
            assertTrue(
                truncReview.scopeFacts
                    .first { it.label == "操作影响" }
                    .value
                    .contains("32+ 项"),
            )
            val truncBubble =
                buildBubbleDirectApproval(parsedTrunc.toPart(), NativeChatContract.SessionAuthority, resources = zhRes).summary
            assertTrue(truncBubble.contains("64+ 项"))
            assertTrue(truncBubble.contains("32+ 项"))

            // L4: Shared stripRedactedTokensLinear rejects key=[REDACTED] as missingAction.
            assertTrue(
                buildApprovalReviewModel(
                    Part.Approval("kv-red", "token=[REDACTED]", "", listOf("once", "deny")),
                    resolvedDevice = null,
                    resources = zhRes,
                ).missingAction,
            )
        }

    @Test
    fun r16PostEqualsSentinelLinearQueryCanRespondIncludeAndEmptyTruncatedHold() {
        // H1: Dropped control chars immediately after '=' still redact full split secrets.
        val h1R16Cases =
            listOf(
                Triple("foo\u200Bpassword=\u200Bsec\u200Bret123", listOf("sec", "ret123"), 1),
                Triple("foo\u200B--token=\u200Bsec\u200Bret123", listOf("sec", "ret123"), 1),
                Triple("foo\u200Bpassword=\u200Bbar --token\u200Bsec\u200Bret123", listOf("bar", "sec", "ret123"), 2),
            )
        for ((input, secrets, expectedMarkers) in h1R16Cases) {
            val redacted = redactApprovalCredentials(input)
            val out = sanitizeApprovalFreeText(input)
            for (secret in secrets) {
                assertFalse("leaked $secret in $redacted", redacted.contains(secret))
                assertFalse("leaked $secret in $out", out.contains(secret))
            }
            assertEquals("Expected $expectedMarkers markers in $redacted", expectedMarkers, redacted.split("[REDACTED]").size - 1)
            assertTrue(
                "missing redaction marker in $out",
                out.contains("[REDACTED]") || out.contains("[凭据已隐藏]"),
            )
        }

        // M1: Repeated '?' userinfo URLs without '#' remain strictly O(N).
        val repeated = "a://u:p@h?".repeat(10_000)
        val startMs = System.currentTimeMillis()
        val maskedRepeated = redactApprovalCredentials(repeated)
        val elapsedMs = System.currentTimeMillis() - startMs
        assertTrue("Expected linear scan (<2000ms), got ${elapsedMs}ms", elapsedMs < 2_000L)
        assertFalse(maskedRepeated.contains("u:p@"))

        // L1: Non-null include is rejected on deny and empty-jobs cards.
        val emptyJobs = Part.Approval("no-jobs", "echo hi", "", listOf("once", "deny"))
        assertFalse(emptyJobs.canRespond("deny", NativeChatContract.PlainDesktop, include = emptyList()))
        assertFalse(emptyJobs.canRespond("once", NativeChatContract.PlainDesktop, include = emptyList()))

        // L2: Bubble rejects '[凭据已隐藏]' target and empty truncated prefixes still disclose truncation.
        assertFalse(isConcreteApprovalTarget("[凭据已隐藏]"))
        val emptyTruncPart =
            Part.Approval(
                requestId = "empty-trunc",
                command = "echo hi",
                description = "",
                choices = listOf("once", "deny"),
                boundary =
                    ApprovalBoundary(
                        host = "tool_host",
                        availability = "verified",
                        mounts = ApprovalBoundaryMounts("listed", "verified", emptyList(), false, pathsTruncated = true),
                        network = ApprovalBoundaryNetwork("off", "verified"),
                    ),
                effect =
                    ApprovalEffect(
                        action = "send",
                        recipients = emptyList(),
                        account = "me@a.test",
                        reversible = true,
                        unreadable = emptyList(),
                        recipientsTruncated = true,
                        unreadableTruncated = true,
                    ),
            )
        val emptyTruncReview = buildApprovalReviewModel(emptyTruncPart, resolvedDevice = null, resources = zhRes)
        assertTrue(
            emptyTruncReview.scopeFacts
                .first { it.label == "执行边界" }
                .value
                .contains("含更多未显示项"),
        )
        assertTrue(
            emptyTruncReview.scopeFacts
                .first { it.label == "操作影响" }
                .value
                .contains("对象：未知（含更多未显示项）"),
        )
        assertTrue(
            emptyTruncReview.scopeFacts
                .first { it.label == "操作影响" }
                .value
                .contains("未读取：含更多未显示项"),
        )
        val emptyTruncBubble = buildBubbleDirectApproval(emptyTruncPart, NativeChatContract.SessionAuthority, resources = zhRes).summary
        assertTrue(emptyTruncBubble.contains("仅列出路径（含更多未显示项）"))
        assertTrue(emptyTruncBubble.contains("对象：未知（含更多未显示项）"))
        assertTrue(emptyTruncBubble.contains("未读取：含更多未显示项"))
    }
}
