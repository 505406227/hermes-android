package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy

class KanbanWriteSafetyTest {
    private suspend fun withKanbanServer(block: suspend (MockWebServer, KanbanClient) -> Unit) {
        val loopback = InetAddress.getLoopbackAddress()
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val http =
            OkHttpClient
                .Builder()
                .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                .proxy(Proxy.NO_PROXY)
                .dns(
                    object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                    },
                ).build()
        MockWebServer().use { server ->
            server.useHttps(serverKeys.sslSocketFactory(), false)
            server.start(loopback, 0)
            val origin =
                server
                    .url("/")
                    .newBuilder()
                    .host("localhost")
                    .build()
            val client = KanbanClient(origin, http, accountKey = "acct-1", capabilityCache = GatewayCapabilityCache())
            try {
                block(server, client)
            } finally {
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }
    }

    @Test
    fun projectKanbanBoardSnapshotParsesInlineColumnTasksAndTotals() {
        val payload =
            JSONObject(
                """
                {
                  "columns": [
                    {
                      "id": "todo",
                      "name": "待处理",
                      "total": 12,
                      "tasks": [
                        {"id": "t-1", "title": "First task", "priority": 7, "assignee": "alpha"},
                        {"id": "t-2", "title": "Second task", "status": "todo", "priority": 2}
                      ]
                    },
                    {
                      "id": "in_progress",
                      "total": 4,
                      "tasks": [
                        {"id": "t-3", "title": "Working", "priority": 1}
                      ]
                    }
                  ]
                }
                """.trimIndent(),
            )
        val snap = projectKanbanBoardSnapshot(payload, activeSlug = "eng")
        assertTrue(snap.available)
        assertEquals("eng", snap.activeBoardSlug)
        assertEquals(listOf("todo", "in_progress"), snap.columns)
        assertEquals(mapOf("todo" to 12, "in_progress" to 4), snap.columnTotals)
        assertEquals(
            listOf("t-1", "t-2"),
            snap.tasksByColumn["todo"]?.map { it.id },
        )
        assertEquals(7, snap.tasksByColumn["todo"]?.first()?.priority)
        assertEquals(
            listOf("t-3"),
            snap.tasksByColumn["in_progress"]?.map { it.id },
        )

        val detail =
            projectKanbanTaskDetail(
                JSONObject("""{"task":{"id":"t-1","title":"First task","body":"Full details","status":"todo","priority":7}}"""),
            )
        assertTrue(detail.detailLoaded)
        assertEquals("Full details", detail.body)
    }

    @Test
    fun createTaskSendsIdempotencyKeyAndMapsUncertainFailuresToUnknownOutcome() =
        runTest {
            withKanbanServer { server, client ->
                server.enqueue(
                    MockResponse().setBody("""{"task":{"id":"t-9","title":"Ship","status":"todo","priority":1}}"""),
                )
                val outcome =
                    client.createTask(
                        boardSlug = "eng",
                        draft =
                            KanbanTaskWriteDraft(
                                title = "Ship",
                                body = "Release notes",
                                priority = 1,
                                idempotencyKey = "idem-create-001",
                            ),
                    )
                assertTrue(outcome is KanbanWriteOutcome.Applied)
                val req = server.takeRequest()
                assertEquals("POST", req.method)
                assertEquals("/api/plugins/kanban/tasks?board=eng", req.path)
                val body = JSONObject(req.body.readUtf8())
                assertEquals("idem-create-001", body.getString("idempotency_key"))

                // Invalid idempotency_key is rejected locally with zero extra HTTP requests.
                val bad =
                    client.createTask(
                        boardSlug = "eng",
                        draft = KanbanTaskWriteDraft(title = "Bad", idempotencyKey = "bad key with spaces!"),
                    )
                assertTrue(bad is KanbanWriteOutcome.Rejected)
                assertEquals(1, server.requestCount)

                // HTTP 503 and HTTP 408 and dropped connection MUST map to UnknownOutcome, never Rejected.
                server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":"unavailable"}"""))
                val r503 = client.createTask("eng", KanbanTaskWriteDraft(title = "Retry503", idempotencyKey = "k-503"))
                assertTrue(r503 is KanbanWriteOutcome.UnknownOutcome)

                server.enqueue(MockResponse().setResponseCode(408).setBody("""{"error":"timeout"}"""))
                val r408 = client.createTask("eng", KanbanTaskWriteDraft(title = "Retry408", idempotencyKey = "k-408"))
                assertTrue(r408 is KanbanWriteOutcome.UnknownOutcome)

                server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
                val rNet = client.createTask("eng", KanbanTaskWriteDraft(title = "RetryNet", idempotencyKey = "k-net"))
                assertTrue(rNet is KanbanWriteOutcome.UnknownOutcome)
            }
        }

    @Test
    fun buildKanbanTaskPatchFieldsProtectsUnloadedBodyRedactedTextAndHighPriority() {
        val card =
            KanbanTaskCard(
                id = "t-10",
                title = "Inspect /home/alice/project",
                status = "todo",
                priority = 7,
                assignee = "alpha",
                modelOverride = "claude-sonnet",
                providerOverride = "anthropic",
                reasoningEffort = "high",
            )
        val unloadedDetail = KanbanTaskDetail(card = card, body = "", detailLoaded = false)

        // When detailLoaded is false, body MUST NEVER be emitted even if draft.body differs.
        val unloadedPatch =
            buildKanbanTaskPatchFields(
                draft =
                    KanbanTaskWriteDraft(
                        title = sanitizeKanbanText(card.title),
                        body = "",
                        status = "todo",
                        assignee = "alpha",
                        priority = 7,
                        modelOverride = "claude-sonnet",
                        providerOverride = "anthropic",
                        reasoningEffort = "high",
                    ),
                existingDetail = unloadedDetail,
            )
        assertFalse(unloadedPatch.has("body"))
        assertFalse(unloadedPatch.has("title"))
        assertFalse(unloadedPatch.has("priority"))
        assertFalse(unloadedPatch.has("assignee"))
        assertFalse(unloadedPatch.has("status"))
        assertEquals(0, unloadedPatch.length())

        // Card-only fallback (no detail) also NEVER emits body.
        val cardOnlyPatch =
            buildKanbanTaskPatchFields(
                draft = KanbanTaskWriteDraft(title = card.title, body = "attempted wipe", priority = 7),
                existing = card,
            )
        assertFalse(cardOnlyPatch.has("body"))
        assertFalse(cardOnlyPatch.has("priority"))

        // Untouched redacted body and priority=7 are NOT re-sent; clearing overrides emits explicit flags.
        val loadedDetail =
            KanbanTaskDetail(
                card = card,
                body = "Original /Users/alice/secret.txt note",
                detailLoaded = true,
            )
        val clearOverridePatch =
            buildKanbanTaskPatchFields(
                draft =
                    KanbanTaskWriteDraft(
                        title = card.title,
                        body = sanitizeKanbanText(loadedDetail.body),
                        status = "todo",
                        assignee = "alpha",
                        priority = 7,
                        modelOverride = null,
                        providerOverride = null,
                        reasoningEffort = null,
                    ),
                existingDetail = loadedDetail,
            )
        assertFalse(clearOverridePatch.has("body"))
        assertFalse(clearOverridePatch.has("priority"))
        assertTrue(clearOverridePatch.getBoolean("clear_model_override"))
        assertTrue(clearOverridePatch.getBoolean("clear_reasoning_effort"))

        // Editing body & lowering priority explicitly emits only the changed keys.
        val realEditPatch =
            buildKanbanTaskPatchFields(
                draft =
                    KanbanTaskWriteDraft(
                        title = card.title,
                        body = "Updated body",
                        status = "todo",
                        assignee = "alpha",
                        priority = 2,
                        modelOverride = "claude-sonnet",
                        providerOverride = "anthropic",
                        reasoningEffort = "high",
                    ),
                existingDetail = loadedDetail,
            )
        assertEquals("Updated body", realEditPatch.getString("body"))
        assertEquals(2, realEditPatch.getInt("priority"))
        assertFalse(realEditPatch.has("title"))
        assertFalse(realEditPatch.has("status"))
        assertFalse(realEditPatch.has("assignee"))
        assertFalse(realEditPatch.has("clear_model_override"))
    }

    @Test
    fun validateKanbanTaskDraftAllowsPriorityRangeZeroThroughTen() {
        assertEquals(null, validateKanbanTaskDraft(KanbanTaskWriteDraft(title = "Low", priority = 0)))
        assertEquals(null, validateKanbanTaskDraft(KanbanTaskWriteDraft(title = "High", priority = 7)))
        assertEquals(null, validateKanbanTaskDraft(KanbanTaskWriteDraft(title = "Max", priority = 10)))
        assertTrue(validateKanbanTaskDraft(KanbanTaskWriteDraft(title = "Neg", priority = -1)) != null)
        assertTrue(validateKanbanTaskDraft(KanbanTaskWriteDraft(title = "Over", priority = 11)) != null)
    }

    @Test
    fun pendingCreatePreservesOriginalDraftAndUsesDistinctKeyWhenDraftEditedToB() {
        val draftA = KanbanTaskWriteDraft(title = "Task A", body = "Body A", priority = 1, idempotencyKey = "key-a")
        val pendingA =
            KanbanPendingCreate(
                boardSlug = "eng",
                draft = draftA,
                idempotencyKey = "key-a",
                unknownMessage = "请求结果未知",
            )
        // Retrying unchanged draft A keeps its original key and clears pending A on confirmed success.
        assertEquals("key-a", resolveKanbanCreateSubmissionKey(pendingA, draftA, "key-fallback"))
        assertTrue(shouldClearPendingCreateOnSaveSuccess(pendingA, draftA))
        assertTrue(kanbanPendingCreateBannerText(pendingA).contains("核对创建结果"))
        assertFalse(kanbanPendingCreateBannerText(pendingA).contains("幂等键"))

        // Editing draft to B MUST use a distinct key and MUST NOT clear pending A when B succeeds.
        val draftB = KanbanTaskWriteDraft(title = "Task B", body = "Body B", priority = 2, idempotencyKey = "key-b")
        assertEquals("key-b", resolveKanbanCreateSubmissionKey(pendingA, draftB, "key-b"))
        assertFalse(shouldClearPendingCreateOnSaveSuccess(pendingA, draftB))
    }

    @Test
    fun post2xxEmptyTruncatedUnparseableOrIncompleteWriteResponsesAreUnknownOutcome() =
        runTest {
            withKanbanServer { server, client ->
                val payloads = listOf("", "   ", """{"task":{"id":"t-1"""", """{"ok":true}""")
                for ((index, raw) in payloads.withIndex()) {
                    server.enqueue(MockResponse().setResponseCode(200).setBody(raw))
                    val createOut =
                        client.createTask(
                            boardSlug = "eng",
                            draft = KanbanTaskWriteDraft(title = "A", idempotencyKey = "k-2xx-$index"),
                        )
                    assertTrue(
                        "Expected UnknownOutcome for create body='$raw', got $createOut",
                        createOut is KanbanWriteOutcome.UnknownOutcome,
                    )
                }
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"task":{"id":"t-1","""))
                val patchOut = client.patchTaskRaw("eng", "t-1", JSONObject().put("title", "Updated"))
                assertTrue(patchOut is KanbanWriteOutcome.UnknownOutcome)

                server.enqueue(MockResponse().setResponseCode(200).setBody(""))
                val commentOut = client.addComment("eng", "t-1", "hello")
                assertTrue(commentOut is KanbanWriteOutcome.UnknownOutcome)

                // Upstream 1.1.2 plugin_api.py:886-893 returns {"ok": true} without a comment row -> accepted with null (re-read detail).
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
                val commentOkOnly = client.addComment("eng", "t-1", "hello")
                assertTrue(commentOkOnly is KanbanWriteOutcome.Applied)
                assertEquals(null, (commentOkOnly as KanbanWriteOutcome.Applied<*>).value)

                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":false}"""))
                val commentFalseOut = client.addComment("eng", "t-1", "hello")
                assertTrue(commentFalseOut is KanbanWriteOutcome.UnknownOutcome)

                server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
                val commentEmptyObj = client.addComment("eng", "t-1", "hello")
                assertTrue(commentEmptyObj is KanbanWriteOutcome.UnknownOutcome)

                // Upstream 1.1.2 plugin_api.py:1124-1135 returns {"ok": true, "task_id": ..., "assignee": ...}.
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"task_id":"t-1","assignee":"alpha"}"""))
                val reassignOk = client.reassignTask("eng", "t-1", "alpha", setOf("alpha"))
                assertTrue(reassignOk is KanbanWriteOutcome.Applied)
                val receipt = (reassignOk as KanbanWriteOutcome.Applied<KanbanReassignReceipt>).value
                assertEquals("t-1", receipt.taskId)
                assertEquals("alpha", receipt.assignee)
                assertEquals(null, receipt.card)

                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"task_id":"t-1","assignee":""}"""))
                val reassignEmpty = client.reassignTask("eng", "t-1", "alpha", setOf("alpha"))
                assertTrue(reassignEmpty is KanbanWriteOutcome.Applied)
                assertEquals(null, (reassignEmpty as KanbanWriteOutcome.Applied<KanbanReassignReceipt>).value.assignee)

                val badReassignPayloads =
                    listOf(
                        """{"ok":true,"task_id":"other","assignee":"alpha"}""",
                        """{"ok":false,"task_id":"t-1","assignee":"alpha"}""",
                        """{"ok":true,"task_id":"t-1","assignee":123}""",
                        "{broken",
                    )
                for (badReassign in badReassignPayloads) {
                    server.enqueue(MockResponse().setResponseCode(200).setBody(badReassign))
                    val reassignBad = client.reassignTask("eng", "t-1", "alpha", setOf("alpha"))
                    assertTrue(
                        "Expected UnknownOutcome for reassign body='$badReassign'",
                        reassignBad is KanbanWriteOutcome.UnknownOutcome,
                    )
                }

                server.enqueue(MockResponse().setResponseCode(200).setBody(""))
                val terminateOut = client.terminateRun("run-1", confirmed = true, boardSlug = "eng", taskId = "t-1")
                assertTrue(terminateOut is KanbanWriteOutcome.UnknownOutcome)
            }
        }

    @Test
    fun reassignDefaultsReclaimFirstFalseParsesNumericRunIdsAndStrictlyBindsTerminate() =
        runTest {
            val numericCard =
                projectKanbanTaskCard(
                    JSONObject("""{"id":"t-42","title":"Run","status":"in_progress","current_run_id":42}"""),
                )!!
            assertEquals("42", numericCard.activeRunId)
            val invalidCard =
                projectKanbanTaskCard(
                    JSONObject("""{"id":"t-0","title":"Bad","status":"todo","current_run_id":0}"""),
                )!!
            assertEquals(null, invalidCard.activeRunId)
            val boolCard =
                projectKanbanTaskCard(
                    JSONObject("""{"id":"t-b","title":"Bad","status":"todo","current_run_id":false}"""),
                )!!
            assertEquals(null, boolCard.activeRunId)

            assertFalse(canTerminateKanbanRun("", "t-42", "42"))
            assertFalse(canTerminateKanbanRun("eng", "", "42"))
            assertFalse(canTerminateKanbanRun("eng", "t-42", null))
            assertTrue(canTerminateKanbanRun("eng", "t-42", "42"))

            // Active-run reassign never offers silent non-reclaim; only idle allows direct reassign without reclaim.
            assertEquals(
                KanbanReassignAction.DIRECT_NO_RECLAIM,
                resolveKanbanReassignAction(hasActiveRun = false, supportsReclaimReassign = false),
            )
            assertEquals(
                KanbanReassignAction.DIRECT_NO_RECLAIM,
                resolveKanbanReassignAction(hasActiveRun = false, supportsReclaimReassign = true),
            )
            assertEquals(
                KanbanReassignAction.CONFIRM_STOP_AND_RECLAIM,
                resolveKanbanReassignAction(hasActiveRun = true, supportsReclaimReassign = true),
            )
            assertEquals(
                KanbanReassignAction.BLOCKED_RUNNING_NO_RECLAIM,
                resolveKanbanReassignAction(hasActiveRun = true, supportsReclaimReassign = false),
            )

            val otherCard = KanbanTaskCard(id = "t-99", title = "Dup", status = "in_progress", activeRunId = "42")
            val uniqueSnap =
                KanbanBoardSnapshot(
                    available = true,
                    activeBoardSlug = "eng",
                    tasksByColumn = mapOf("in_progress" to listOf(numericCard)),
                )
            val ambiguousSnap = uniqueSnap.copy(tasksByColumn = mapOf("in_progress" to listOf(numericCard, otherCard)))
            assertEquals("t-42", resolveKanbanTerminateTaskId(uniqueSnap, emptyMap(), "eng", "42"))
            assertEquals(null, resolveKanbanTerminateTaskId(ambiguousSnap, emptyMap(), "eng", "42"))
            assertEquals(null, resolveKanbanTerminateTaskId(ambiguousSnap, emptyMap(), "eng", "42", expectedTaskId = "t-42"))
            assertEquals(null, resolveKanbanTerminateTaskId(uniqueSnap, emptyMap(), "ops", "42"))
            assertEquals("t-42", resolveKanbanTerminateTaskId(uniqueSnap, emptyMap(), "eng", "42", expectedTaskId = "t-42"))
            assertEquals(null, resolveKanbanTerminateTaskId(uniqueSnap, emptyMap(), "eng", "42", expectedTaskId = "t-other"))
            assertEquals(null, resolveKanbanTerminateTaskId(uniqueSnap, emptyMap(), "eng", "999", expectedTaskId = "t-42"))

            withKanbanServer { server, client ->
                // Normal reassign defaults reclaim_first to false.
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"task_id":"t-42","assignee":"beta"}"""))
                val normal = client.reassignTask("eng", "t-42", "beta", setOf("beta"))
                assertTrue(normal is KanbanWriteOutcome.Applied)
                val normalReq = server.takeRequest()
                assertFalse(JSONObject(normalReq.body.readUtf8()).getBoolean("reclaim_first"))

                // Explicit reclaimFirst=true sends reclaim_first: true.
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"task_id":"t-42","assignee":"beta"}"""))
                val reclaim = client.reassignTask("eng", "t-42", "beta", setOf("beta"), reclaimFirst = true)
                assertTrue(reclaim is KanbanWriteOutcome.Applied)
                val reclaimReq = server.takeRequest()
                assertTrue(JSONObject(reclaimReq.body.readUtf8()).getBoolean("reclaim_first"))

                // Numeric active worker run_id and current_run_id parse cleanly.
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"workers":[{"run_id":42,"task_id":"t-42","board":"eng","status":"running"}]}"""),
                )
                val workers = client.activeWorkers()
                assertTrue(workers is CachedProbeResult.Available)
                assertEquals("42", (workers as CachedProbeResult.Available<List<KanbanActiveWorker>>).value.single().runId)
                server.takeRequest()

                // Missing board, missing taskId, or unconfirmed flag reject locally with ZERO outbound requests.
                val beforeRejects = server.requestCount
                assertTrue(client.terminateRun("42", confirmed = true, boardSlug = "", taskId = "t-42") is KanbanWriteOutcome.Rejected)
                assertTrue(client.terminateRun("42", confirmed = true, boardSlug = "eng", taskId = "") is KanbanWriteOutcome.Rejected)
                assertTrue(client.terminateRun("42", confirmed = false, boardSlug = "eng", taskId = "t-42") is KanbanWriteOutcome.Rejected)
                assertEquals(beforeRejects, server.requestCount)

                // Wire sends board + run_id (+ optional reason), never request-body task_id; strict ok=true & matching IDs required.
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"task_id":"t-42","run_id":42}"""))
                val okTerm = client.terminateRun("42", confirmed = true, boardSlug = "eng", taskId = "t-42", reason = "user stop")
                assertTrue(okTerm is KanbanWriteOutcome.Applied)
                val termReq = server.takeRequest()
                assertEquals("/api/plugins/kanban/runs/42/terminate?board=eng", termReq.path)
                val termBody = JSONObject(termReq.body.readUtf8())
                assertFalse(termBody.has("task_id"))
                assertEquals("user stop", termBody.getString("reason"))

                val badTermBodies =
                    listOf(
                        "{}",
                        """{"ok":true}""",
                        """{"ok":true,"task_id":"t-42"}""",
                        """{"ok":null}""",
                        """{"ok":"true"}""",
                        """{"ok":false}""",
                        """{"ok":true,"task_id":"t-other","run_id":42}""",
                        """{"ok":true,"task_id":"t-42","run_id":99}""",
                    )
                for (raw in badTermBodies) {
                    server.enqueue(MockResponse().setResponseCode(200).setBody(raw))
                    val out = client.terminateRun("42", confirmed = true, boardSlug = "eng", taskId = "t-42")
                    assertTrue("Expected UnknownOutcome for terminate body='$raw'", out is KanbanWriteOutcome.UnknownOutcome)
                }
            }
        }

    @Test
    fun patchFieldsEmitModelProviderPairAndDistinguishExplicitUnassign() =
        runTest {
            val card =
                KanbanTaskCard(
                    id = "t-20",
                    title = "Model pair",
                    status = "todo",
                    priority = 2,
                    assignee = "alpha",
                    modelOverride = "claude-sonnet",
                    providerOverride = "anthropic",
                    reasoningEffort = "medium",
                )
            val detail = KanbanTaskDetail(card = card, body = "Keep me", detailLoaded = true)

            // Changing ONLY provider emits BOTH model_override and provider_override.
            val providerOnly =
                buildKanbanTaskPatchFields(
                    draft =
                        KanbanTaskWriteDraft(
                            title = card.title,
                            body = detail.body,
                            status = card.status,
                            assignee = null,
                            priority = card.priority,
                            modelOverride = "claude-sonnet",
                            providerOverride = "bedrock",
                            reasoningEffort = "medium",
                        ),
                    existingDetail = detail,
                )
            assertEquals("claude-sonnet", providerOnly.getString("model_override"))
            assertEquals("bedrock", providerOnly.getString("provider_override"))
            assertFalse(providerOnly.has("assignee"))

            // Changing ONLY model with providerOverride=null preserves existing provider_override.
            val modelOnly =
                buildKanbanTaskPatchFields(
                    draft =
                        KanbanTaskWriteDraft(
                            title = card.title,
                            body = detail.body,
                            status = card.status,
                            assignee = "alpha",
                            priority = card.priority,
                            modelOverride = "claude-opus",
                            providerOverride = null,
                            reasoningEffort = "medium",
                        ),
                    existingDetail = detail,
                )
            assertEquals("claude-opus", modelOnly.getString("model_override"))
            assertEquals("anthropic", modelOnly.getString("provider_override"))

            // Clearing ONLY provider emits model_override + provider_override: null.
            val clearProvider =
                buildKanbanTaskPatchFields(
                    draft =
                        KanbanTaskWriteDraft(
                            title = card.title,
                            body = detail.body,
                            status = card.status,
                            assignee = "alpha",
                            priority = card.priority,
                            modelOverride = "claude-sonnet",
                            providerOverride = "",
                            reasoningEffort = "medium",
                        ),
                    existingDetail = detail,
                )
            assertEquals("claude-sonnet", clearProvider.getString("model_override"))
            assertTrue(clearProvider.has("provider_override") && clearProvider.isNull("provider_override"))

            // Explicit unassign emits "assignee": "" (accepted by patch validator, rejected by create validator).
            val unassign =
                buildKanbanTaskPatchFields(
                    draft =
                        KanbanTaskWriteDraft(
                            title = card.title,
                            body = detail.body,
                            status = card.status,
                            assignee = "",
                            priority = card.priority,
                            modelOverride = "claude-sonnet",
                            providerOverride = "anthropic",
                            reasoningEffort = "medium",
                        ),
                    existingDetail = detail,
                )
            assertEquals("", unassign.getString("assignee"))

            withKanbanServer { _, client ->
                val validatedPatch = client.validatePatchTaskFields(unassign, setOf("alpha"))
                assertEquals("", validatedPatch.getString("assignee"))
                val rejectedCreate =
                    runCatching {
                        client.validateCreateTaskFields(
                            JSONObject().put("title", "New").put("assignee", ""),
                            setOf("alpha"),
                        )
                    }.exceptionOrNull() as? ApiException
                assertEquals(400, rejectedCreate?.httpCode)
            }
        }

    @Test
    fun pendingCreateStateHandlesAToBToDismissAAndMultiPendingAcrossBoardsWithoutReusingRetiredKeys() {
        val draftA = KanbanTaskWriteDraft(title = "Task A", body = "Body A", priority = 1, idempotencyKey = "key-a")
        val draftB = KanbanTaskWriteDraft(title = "Task B", body = "Body B", priority = 2)

        // 1. A hits unknown outcome -> locked until a read STARTED AFTER recordUnknown succeeds.
        var state = KanbanPendingCreateState().recordUnknown("eng", draftA, "key-a", "unknown")
        assertFalse(state.pendingFor("eng").single().verifiedAfterUnknown)

        // Starting refresh or failing refresh MUST NOT unlock retry/dismiss.
        val (startedAfterUnknown, readSeq1) = state.startRead("eng")
        state = startedAfterUnknown
        assertFalse(state.pendingFor("eng").single().verifiedAfterUnknown)
        state = state.markRefreshFailed("eng", startedAtSeq = readSeq1)
        assertFalse(state.pendingFor("eng").single().verifiedAfterUnknown)

        // Refreshing another board ("ops") MUST NOT unlock "eng".
        val (opsStarted, opsSeq) = state.startRead("ops")
        state = opsStarted.markRefreshSucceeded("ops", startedAtSeq = opsSeq)
        assertFalse(state.pendingFor("eng").single().verifiedAfterUnknown)

        // 2. Edit A -> B: B receives its own fresh key ("key-b").
        val keyB =
            resolveNextKanbanDraftKey(
                currentKey = "key-a",
                currentDraft = draftB,
                pendingCreates = state.pendingFor("eng"),
                retiredKeys = state.retiredKeysFor("eng"),
                mintKey = { "key-b" },
            )
        assertEquals("key-b", keyB)
        state = state.updateDraft("eng", draftB.copy(idempotencyKey = keyB))

        // 3. Actual refresh read-back started AFTER unknown outcome on "eng" succeeds -> unlocks A.
        val (refresh2Started, readSeq2) = state.startRead("eng")
        state = refresh2Started.markRefreshSucceeded("eng", startedAtSeq = readSeq2)
        assertTrue(state.pendingFor("eng").single().verifiedAfterUnknown)

        // 4. Dismiss A: B's key MUST remain "key-b" and NEVER revert to retired "key-a".
        state = state.dismissPending("eng", "key-a")
        assertTrue(state.pendingFor("eng").isEmpty())
        assertEquals(
            "key-b",
            resolveNextKanbanDraftKey(
                currentKey = keyB,
                currentDraft = draftB,
                pendingCreates = state.pendingFor("eng"),
                retiredKeys = state.retiredKeysFor("eng"),
                mintKey = { "key-c" },
            ),
        )
        assertEquals(
            "key-c",
            resolveNextKanbanDraftKey(
                currentKey = "key-a",
                currentDraft = draftB,
                pendingCreates = state.pendingFor("eng"),
                retiredKeys = state.retiredKeysFor("eng"),
                mintKey = { "key-c" },
            ),
        )

        // 5. Multi-pending: A and B both hit unknown outcome on "eng" -> BOTH preserved across board switch.
        state =
            KanbanPendingCreateState()
                .recordUnknown("eng", draftA, "key-a", "unknown A")
                .recordUnknown("eng", draftB, "key-b", "unknown B")
        assertEquals(listOf("key-a", "key-b"), state.pendingFor("eng").map { it.idempotencyKey })
        assertTrue(state.pendingFor("ops").isEmpty())

        // Succeeding B removes ONLY B, leaving A intact.
        state = state.onSaveSuccess("eng", draftB, "key-b")
        assertEquals(listOf("key-a"), state.pendingFor("eng").map { it.idempotencyKey })

        // Authoritative snapshot entry takes precedence over stale local verified flag, and respects dismissedKeys.
        val unverifiedSnap = state.pendingFor("eng").single().copy(verifiedAfterUnknown = false)
        val verifiedLocal = unverifiedSnap.copy(verifiedAfterUnknown = true)
        assertFalse(mergeBoardPendingCreates(listOf(verifiedLocal), listOf(unverifiedSnap), emptySet()).single().verifiedAfterUnknown)
        assertTrue(mergeBoardPendingCreates(listOf(verifiedLocal), listOf(unverifiedSnap), setOf("key-a")).isEmpty())
    }

    @Test
    fun inFlightBoardReadStartedBeforeRecordUnknownCannotUnlockRetryOrDismiss() {
        val draftA = KanbanTaskWriteDraft(title = "Task A", body = "Body A", priority = 1, idempotencyKey = "key-a")

        // Read #1 starts BEFORE create A returns maybeAccepted = true.
        val (read1State, read1Seq) = KanbanPendingCreateState().startRead("eng")
        val afterUnknown = read1State.recordUnknown("eng", draftA, "key-a", "unknown")
        assertFalse(afterUnknown.pendingFor("eng").single().verifiedAfterUnknown)

        // Read #1 finishes cleanly AFTER recordUnknown -> MUST NOT mark A verified!
        val afterStaleRead = afterUnknown.markRefreshSucceeded("eng", startedAtSeq = read1Seq)
        assertFalse(afterStaleRead.pendingFor("eng").single().verifiedAfterUnknown)

        // Read #2 starts AFTER recordUnknown and finishes cleanly -> NOW unlocks A.
        val (read2State, read2Seq) = afterStaleRead.startRead("eng")
        assertFalse(read2State.pendingFor("eng").single().verifiedAfterUnknown)
        val afterFreshRead = read2State.markRefreshSucceeded("eng", startedAtSeq = read2Seq)
        assertTrue(afterFreshRead.pendingFor("eng").single().verifiedAfterUnknown)
    }

    @Test
    fun retryingPendingAHittingUnknownAgainNeverOverwritesUnsentDraftBOrItsKey() {
        val draftA = KanbanTaskWriteDraft(title = "Task A", body = "Body A", priority = 1, idempotencyKey = "key-a")
        val draftB = KanbanTaskWriteDraft(title = "Task B", body = "Body B", priority = 2, idempotencyKey = "key-b")

        var state =
            KanbanPendingCreateState()
                .recordUnknown("eng", draftA, "key-a", "unknown A")
                .updateDraft("eng", draftB)
        val (refreshStarted, readSeq) = state.startRead("eng")
        state = refreshStarted.markRefreshSucceeded("eng", startedAtSeq = readSeq)
        assertTrue(state.pendingFor("eng").single().verifiedAfterUnknown)

        // Manual retry of A drops into maybeAccepted again -> ONLY A's pending record updates; draft B and key-b survive!
        state = state.recordUnknown("eng", draftA, "key-a", "unknown A again")
        assertEquals("Task B", state.draftByBoard["eng"]?.title)
        assertEquals("key-b", state.draftByBoard["eng"]?.idempotencyKey)
        assertEquals(1, state.pendingFor("eng").size)
        assertEquals("key-a", state.pendingFor("eng").single().idempotencyKey)
        assertFalse(state.pendingFor("eng").single().verifiedAfterUnknown)
        assertEquals("unknown A again", state.pendingFor("eng").single().unknownMessage)

        // Succeeding pending A clears only pending A and leaves draft B untouched.
        state = state.onSaveSuccess("eng", draftA, "key-a")
        assertTrue(state.pendingFor("eng").isEmpty())
        assertEquals("Task B", state.draftByBoard["eng"]?.title)
        assertEquals("key-b", state.draftByBoard["eng"]?.idempotencyKey)
    }

    @Test
    fun final401DuringKanbanDetailLoadCallsOriginalAccountUnauthorizedOnceWithoutThrowingOrResending() =
        runTest {
            withKanbanServer { server, client ->
                server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"expired"}"""))
                val expiredAuthGens = mutableListOf<Int>()
                var activeAuthGen = 7
                val result =
                    fetchKanbanTaskDetailSafely(
                        authGen = 7,
                        isCurrent = { activeAuthGen == 7 },
                        onUnauthorized = { expiredAuthGens.add(it) },
                        fetch = { client.loadTaskDetail("eng", "t-42") },
                    )
                assertTrue(result.isFailure)
                assertEquals(401, (result.exceptionOrNull() as? ApiException)?.httpCode)
                assertEquals(listOf(7), expiredAuthGens)
                assertEquals(1, server.requestCount)

                // Late 401 after switching account must NOT expire the new account.
                val staleExpired = mutableListOf<Int>()
                val staleResult =
                    fetchKanbanTaskDetailSafely(
                        authGen = 7,
                        isCurrent = {
                            val current = activeAuthGen == 7
                            activeAuthGen = 8
                            current
                        },
                        onUnauthorized = { staleExpired.add(it) },
                        fetch = { throw ApiException("late 401", 401) },
                    )
                assertTrue(staleResult.isFailure)
                assertTrue(staleExpired.isEmpty())

                // CancellationException must propagate untouched.
                var cancelledPropagated = false
                try {
                    fetchKanbanTaskDetailSafely(
                        authGen = 8,
                        isCurrent = { true },
                        onUnauthorized = {},
                        fetch = { throw CancellationException("cancelled") },
                    )
                } catch (_: CancellationException) {
                    cancelledPropagated = true
                }
                assertTrue(cancelledPropagated)
            }
        }

    @Test
    fun unknownOutcomeCommentBlocksBlindDuplicateResendUntilRecheckedOnOriginalTask() =
        runTest {
            withKanbanServer { server, client ->
                server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
                val disconnectOut = client.addComment("eng", "t-1", "ship it")
                assertTrue(disconnectOut is KanbanWriteOutcome.UnknownOutcome)
                assertEquals(1, server.requestCount)
            }

            // Read started BEFORE disconnect MUST NOT unlock resend.
            val (beforeReadState, beforeSeq) = KanbanPendingCommentState().startDetailRead("eng", "t-1")
            var state = beforeReadState.recordUnknown("eng", "t-1", "ship it", "unknown")
            assertEquals("ship it", state.draftFor("eng", "t-1"))
            assertTrue(shouldBlockKanbanCommentResend(state.pendingFor("eng", "t-1"), "ship it"))
            assertTrue(shouldBlockKanbanCommentResend(state.pendingFor("eng", "t-1"), "  ship it  "))
            assertFalse(shouldBlockKanbanCommentResend(state.pendingFor("eng", "t-1"), "other note"))

            state = state.markDetailReadSucceeded("eng", "t-1", beforeSeq, emptyList())
            assertFalse(state.pendingFor("eng", "t-1")!!.verifiedAfterUnknown)
            assertTrue(shouldBlockKanbanCommentResend(state.pendingFor("eng", "t-1"), "ship it"))

            // Read started on ANOTHER task MUST NOT unlock ("eng", "t-1").
            val (otherTaskStarted, otherTaskSeq) = state.startDetailRead("eng", "t-2")
            state = otherTaskStarted.markDetailReadSucceeded("eng", "t-2", otherTaskSeq, emptyList())
            assertFalse(state.pendingFor("eng", "t-1")!!.verifiedAfterUnknown)

            // Fresh read started AFTER disconnect showing comment absent unlocks manual retry without auto-resending.
            val (freshAbsentStarted, freshAbsentSeq) = state.startDetailRead("eng", "t-1")
            state = freshAbsentStarted.markDetailReadSucceeded("eng", "t-1", freshAbsentSeq, emptyList())
            assertTrue(state.pendingFor("eng", "t-1")!!.verifiedAfterUnknown)
            assertFalse(state.pendingFor("eng", "t-1")!!.foundInDetail)
            assertFalse(shouldBlockKanbanCommentResend(state.pendingFor("eng", "t-1"), "ship it"))

            // Fresh read finding matching comment ALREADY persisted keeps same-text resend blocked until dismissed.
            state = state.recordUnknown("eng", "t-1", "review me", "unknown")
            val (freshFoundStarted, freshFoundSeq) = state.startDetailRead("eng", "t-1")
            val persisted = KanbanCommentItem(id = "c-1", author = "mobile", body = "review me", createdAt = 10L)
            state = freshFoundStarted.markDetailReadSucceeded("eng", "t-1", freshFoundSeq, listOf(persisted))
            assertTrue(state.pendingFor("eng", "t-1")!!.verifiedAfterUnknown)
            assertTrue(state.pendingFor("eng", "t-1")!!.foundInDetail)
            assertTrue(shouldBlockKanbanCommentResend(state.pendingFor("eng", "t-1"), "review me"))

            state = state.dismissPending("eng", "t-1")
            assertEquals(null, state.pendingFor("eng", "t-1"))
            assertEquals("review me", state.draftFor("eng", "t-1"))
            state = state.onCommentConfirmed("eng", "t-1", "review me")
            assertEquals("", state.draftFor("eng", "t-1"))
        }

    @Test
    fun pinnedReclaimReassignTerminatesSpecificRunThenReassignsWithoutReclaimAndReportsPartialSuccess() =
        runTest {
            assertTrue(shouldApplyKanbanBoardLoad(currentSelectionSeq = 5L, requestSelectionSeq = 5L, isCurrentBoundary = true))
            assertFalse(shouldApplyKanbanBoardLoad(currentSelectionSeq = 6L, requestSelectionSeq = 5L, isCurrentBoundary = true))
            assertFalse(shouldApplyKanbanBoardLoad(currentSelectionSeq = 5L, requestSelectionSeq = 5L, isCurrentBoundary = false))
            assertTrue(shouldReloadKanbanBoardAfterMutation(isCurrentBoundary = true, activeBoardSlug = "eng", targetBoardSlug = "eng"))
            assertFalse(shouldReloadKanbanBoardAfterMutation(isCurrentBoundary = true, activeBoardSlug = "ops", targetBoardSlug = "eng"))
            assertFalse(shouldReloadKanbanBoardAfterMutation(isCurrentBoundary = false, activeBoardSlug = "eng", targetBoardSlug = "eng"))
            assertFalse(shouldReloadKanbanBoardAfterMutation(isCurrentBoundary = true, activeBoardSlug = "", targetBoardSlug = ""))
            // Terminate on board A succeeding while board B selection is in flight (active still A, seq bumped) must NOT reload A.
            assertFalse(
                shouldReloadKanbanBoardAfterMutation(
                    isCurrentBoundary = true,
                    activeBoardSlug = "eng",
                    targetBoardSlug = "eng",
                    currentSelectionSeq = 4L,
                    capturedSelectionSeq = 3L,
                ),
            )
            // loadDetail reads passed original board even after switching active board, and fails closed when neither board is confirmed.
            assertEquals("eng", resolveKanbanDetailBoardSlug(expectedBoardSlug = "eng", activeBoardSlug = "ops"))
            assertEquals("ops", resolveKanbanDetailBoardSlug(expectedBoardSlug = null, activeBoardSlug = "ops"))
            assertEquals(null, resolveKanbanDetailBoardSlug(expectedBoardSlug = "", activeBoardSlug = ""))
            // Unconfirmed original board detail read leaves state UNCONFIRMED without overwriting another board.
            val lostOriginalDetail =
                executePinnedReclaimReassign(
                    target =
                        KanbanReassignConfirmTarget(
                            boardSlug = "eng",
                            taskId = "t-42",
                            expectedRunId = "42",
                            targetProfile = "beta",
                            expectedCurrentProfile = "alpha",
                        ),
                    terminate = { _, _, _ -> Result.failure(ApiException("drop", 503, maybeAccepted = true)) },
                    loadDetail = { board, _ ->
                        assertEquals("eng", board)
                        Result.failure(ApiException("original board unavailable", 404))
                    },
                    reassignWithoutReclaim = { _, _, _ -> error("must not reassign") },
                )
            assertTrue((lostOriginalDetail.exceptionOrNull() as ApiException).maybeAccepted)
            assertTrue(
                lostOriginalDetail
                    .exceptionOrNull()!!
                    .message
                    .orEmpty()
                    .contains("未确认"),
            )

            val detailJson =
                JSONObject(
                    """
                    {
                      "task": {"id": "t-42", "title": "Job", "status": "in_progress", "assignee": "alpha", "current_run_id": 42},
                      "runs": [{"id": 42, "profile": "alpha", "ended_at": 1735000100, "outcome": "reclaimed"}]
                    }
                    """.trimIndent(),
                )
            val detail = projectKanbanTaskDetail(detailJson)
            assertEquals(1, detail.runs.size)
            assertEquals(ReclaimReconcileStatus.TERMINATED_RECLAIMED, reconcileReclaimRunTermination(detail, "42", "alpha"))
            assertEquals(ReclaimReconcileStatus.UNCONFIRMED, reconcileReclaimRunTermination(detail, "42", "beta"))
            assertEquals(
                ReclaimReconcileStatus.UNCONFIRMED,
                reconcileReclaimRunTermination(detail.copy(runs = emptyList()), "42", "alpha"),
            )
            assertEquals(
                ReclaimReconcileStatus.STILL_ACTIVE,
                reconcileReclaimRunTermination(
                    detail.copy(runs = listOf(KanbanTaskRunSummary("42", "alpha", endedAt = null, outcome = "running"))),
                    "42",
                    "alpha",
                ),
            )

            val pinnedTarget =
                KanbanReassignConfirmTarget(
                    boardSlug = "eng",
                    taskId = "t-42",
                    expectedRunId = "42",
                    targetProfile = "beta",
                    expectedCurrentProfile = "alpha",
                )

            // Terminate 409 aborts without issuing reassign.
            val events409 = mutableListOf<String>()
            val fail409 =
                executePinnedReclaimReassign(
                    target = pinnedTarget,
                    terminate = { _, _, runId ->
                        events409.add("term:$runId")
                        Result.failure(ApiException("run ended", 409))
                    },
                    loadDetail = { _, _ -> Result.failure(ApiException("unused", 500)) },
                    reassignWithoutReclaim = { _, _, _ ->
                        events409.add("reassign")
                        Result.success(KanbanReassignReceipt("t-42", "beta"))
                    },
                )
            assertTrue(fail409.isFailure)
            assertEquals(listOf("term:42"), events409)

            // Terminate succeeds, reassign fails with disconnect -> explicit partial success with maybeAccepted=true.
            val partial =
                executePinnedReclaimReassign(
                    target = pinnedTarget,
                    terminate = { _, _, _ -> Result.success(Unit) },
                    loadDetail = { _, _ -> Result.success(detail) },
                    reassignWithoutReclaim = { _, _, _ -> Result.failure(ApiException("drop", 503, maybeAccepted = true)) },
                )
            val partialErr = partial.exceptionOrNull() as ApiException
            assertTrue(partialErr.maybeAccepted)
            assertTrue(partialErr.message.orEmpty().contains("已终止"))
            assertTrue(partialErr.message.orEmpty().contains("未完成"))

            // Terminate disconnect reconciles strictly via runs (outcome=reclaimed) without auto-issuing reassign.
            val disconnectEvents = mutableListOf<String>()
            val unknownTerm =
                executePinnedReclaimReassign(
                    target = pinnedTarget,
                    terminate = { _, _, _ ->
                        disconnectEvents.add("term")
                        Result.failure(ApiException("drop", 503, maybeAccepted = true))
                    },
                    loadDetail = { _, _ ->
                        disconnectEvents.add("detail")
                        Result.success(detail)
                    },
                    reassignWithoutReclaim = { _, _, _ ->
                        disconnectEvents.add("reassign")
                        Result.success(KanbanReassignReceipt("t-42", "beta"))
                    },
                )
            assertEquals(listOf("term", "detail"), disconnectEvents)
            assertTrue(
                unknownTerm
                    .exceptionOrNull()!!
                    .message
                    .orEmpty()
                    .contains("reclaimed"),
            )

            // Real HTTP wire test: terminate runs first (no task_id in body), then reassign with reclaim_first=false.
            withKanbanServer { server, client ->
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"run_id":42}"""))
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"task_id":"t-42","assignee":"beta"}"""))
                val composed =
                    executePinnedReclaimReassign(
                        target = pinnedTarget,
                        terminate = { board, task, runId ->
                            when (val out = client.terminateRun(runId, confirmed = true, boardSlug = board, taskId = task)) {
                                is KanbanWriteOutcome.Applied -> Result.success(Unit)
                                else -> Result.failure(ApiException("term failed"))
                            }
                        },
                        loadDetail = { _, _ -> Result.failure(ApiException("unused")) },
                        reassignWithoutReclaim = { board, task, profile ->
                            when (val out = client.reassignTask(board, task, profile, setOf("beta"), reclaimFirst = false)) {
                                is KanbanWriteOutcome.Applied -> Result.success(out.value)
                                else -> Result.failure(ApiException("reassign failed"))
                            }
                        },
                    )
                assertTrue(composed.isSuccess)
                val req1 = server.takeRequest()
                assertEquals("/api/plugins/kanban/runs/42/terminate?board=eng", req1.path)
                assertFalse(JSONObject(req1.body.readUtf8()).has("task_id"))
                val req2 = server.takeRequest()
                assertEquals("/api/plugins/kanban/tasks/t-42/reassign?board=eng", req2.path)
                assertFalse(JSONObject(req2.body.readUtf8()).getBoolean("reclaim_first"))
            }
        }

    @Test
    fun kanbanClientAwaitResponseCancelsCleanlyBeforeParsing() =
        runTest {
            withKanbanServer { server, client ->
                val release = CompletableDeferred<Unit>()
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"task":{"id":"t-1","title":"Slow"}}"""))
                val job =
                    launch {
                        release.await()
                        client.loadTaskDetail("eng", "t-1")
                    }
                job.cancel(CancellationException("left page"))
                release.complete(Unit)
                job.join()
                assertTrue(job.isCancelled)
                assertEquals(0, server.requestCount)
            }
        }

    @Test
    fun write405AndSubRead501DoNotPoisonBoardsNegativeCache() =
        runTest {
            withKanbanServer { server, client ->
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"boards":[{"slug":"eng","name":"Eng"}]}"""))
                assertTrue(client.probeBoards() is CachedProbeResult.Available)
                server.takeRequest()

                // 405 on POST comments must mark only that endpoint unsupported, never GET /boards.
                server.enqueue(MockResponse().setResponseCode(405))
                assertTrue(client.addComment("eng", "t-1", "hi") is KanbanWriteOutcome.Unavailable)
                server.takeRequest()

                // Repeated comment call short-circuits without hitting server.
                val beforeRepeat = server.requestCount
                assertTrue(client.addComment("eng", "t-2", "hi") is KanbanWriteOutcome.Unavailable)
                assertEquals(beforeRepeat, server.requestCount)

                // GET /boards and loadBoard remain available!
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"boards":[{"slug":"eng","name":"Eng"}]}"""))
                assertTrue(client.probeBoards() is CachedProbeResult.Available)
                server.takeRequest()
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"columns":["todo"],"tasks":[]}"""))
                assertTrue(client.loadBoard("eng") is CachedProbeResult.Available)
                server.takeRequest()

                // 501 on GET log marks only log unsupported, leaving task detail readable.
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"task":{"id":"t-1","title":"One","status":"todo"}}"""))
                server.enqueue(MockResponse().setResponseCode(501))
                val detail = client.loadTaskDetail("eng", "t-1")
                assertTrue(detail is CachedProbeResult.Available)
                assertEquals("t-1", (detail as CachedProbeResult.Available<KanbanTaskDetail>).value.card.id)
                server.takeRequest()
                server.takeRequest()

                // 405 on PATCH must not poison /boards either.
                server.enqueue(MockResponse().setResponseCode(405))
                assertTrue(client.patchTaskRaw("eng", "t-1", JSONObject().put("title", "X")) is KanbanWriteOutcome.Unavailable)
                server.takeRequest()
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"boards":[{"slug":"eng","name":"Eng"}]}"""))
                assertTrue(client.probeBoards() is CachedProbeResult.Available)
                server.takeRequest()
            }
        }

    @Test
    fun backoffDeferredAnd429RetryAfterArePreservedAndMismatchedTaskIdsFailClosed() =
        runTest {
            val backoff = AuthRefreshBackoffException(503, 12_000L)
            val deferred = ServiceReadDeferred(ServiceIssue.SERVER, 9_999L)
            val loopback = InetAddress.getLoopbackAddress()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            var preSendFailure: java.io.IOException? = null
            val http =
                OkHttpClient
                    .Builder()
                    .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                    .proxy(Proxy.NO_PROXY)
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                        },
                    ).addInterceptor { chain ->
                        preSendFailure?.let { throw it }
                        chain.proceed(chain.request())
                    }.build()
            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                val client = KanbanClient(origin, http, accountKey = "acct-1", capabilityCache = GatewayCapabilityCache())
                try {
                    preSendFailure = AuthRefreshBackoffIOException(backoff)
                    val backoffErr = runCatching { client.addComment("eng", "t-1", "note") }.exceptionOrNull()
                    assertTrue(backoffErr is AuthRefreshBackoffApiException)
                    assertFalse((backoffErr as ApiException).maybeAccepted)

                    preSendFailure = DeferredServiceReadIOException(deferred)
                    val deferredErr = runCatching { client.addComment("eng", "t-1", "note") }.exceptionOrNull()
                    assertTrue(deferredErr is ServiceReadDeferred)
                    assertFalse((deferredErr as ApiException).maybeAccepted)
                    assertEquals(0, server.requestCount)

                    preSendFailure = null
                    server.enqueue(
                        MockResponse()
                            .setResponseCode(429)
                            .setHeader("Retry-After", "45")
                            .setHeader("Date", "Tue, 29 Dec 2026 14:00:00 GMT"),
                    )
                    val err429 = runCatching { client.addComment("eng", "t-1", "note") }.exceptionOrNull() as? KanbanHttpException
                    assertEquals(429, err429?.httpCode)
                    assertTrue(err429?.retryable == true)
                    assertFalse(err429?.maybeAccepted == true)
                    assertEquals("45", err429?.retryAfterHeader)
                    assertEquals(45_000L, err429?.retryAfterMs)

                    // Mismatched task IDs in loadTaskDetail and patchTaskRaw fail closed.
                    val mismatchedBody = """{"task":{"id":"t-other","title":"Wrong","status":"todo"}}"""
                    server.enqueue(MockResponse().setResponseCode(200).setBody(mismatchedBody))
                    val mismatchedDetail = client.loadTaskDetail("eng", "t-1", includeLog = false)
                    assertTrue(mismatchedDetail is CachedProbeResult.TransientFailure)
                    assertEquals(502, ((mismatchedDetail as CachedProbeResult.TransientFailure).error as ApiException).httpCode)

                    server.enqueue(MockResponse().setResponseCode(200).setBody(mismatchedBody))
                    val mismatchedPatch = client.patchTaskRaw("eng", "t-1", JSONObject().put("title", "Updated"))
                    assertTrue(mismatchedPatch is KanbanWriteOutcome.UnknownOutcome)
                } finally {
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun refreshStateClearsWhenSwitchingBoardsMidRefreshAndDraftLimitsAnd409MessagesAlign() {
        val boards = listOf(KanbanBoardSummary("eng", "Eng"), KanbanBoardSummary("ops", "Ops"))
        val draft = KanbanTaskWriteDraft(title = "A", idempotencyKey = "k-a")
        val initial =
            KanbanPendingCreateState()
                .recordUnknown("eng", draft, "k-a", "unknown")
                .markRefreshStarted("eng")
        // Same frame before loading flips true must keep "eng" refreshing.
        val sameFrame =
            reconcileKanbanBoardRefreshState(
                state = initial,
                lastLoadingByBoard = mapOf("eng" to false),
                lastReadSeqByBoard = mapOf("eng" to 0),
                lastActiveBoardSlug = "eng",
                available = true,
                boards = boards,
                activeBoardSlug = "eng",
                loading = false,
                error = null,
                boardReadSeq = 0,
            )
        assertTrue("eng" in sameFrame.pendingState.refreshingBoards)

        // Switching to "ops" mid-refresh clears "eng" so returning never deadlocks.
        val afterSwitch =
            reconcileKanbanBoardRefreshState(
                state = sameFrame.pendingState,
                lastLoadingByBoard = sameFrame.lastLoadingByBoard + ("eng" to true),
                lastReadSeqByBoard = sameFrame.lastReadSeqByBoard,
                lastActiveBoardSlug = "eng",
                available = true,
                boards = boards,
                activeBoardSlug = "ops",
                loading = false,
                error = null,
                boardReadSeq = 0,
            )
        assertFalse("eng" in afterSwitch.pendingState.refreshingBoards)
        assertFalse(
            afterSwitch.pendingState
                .pendingFor("eng")
                .single()
                .verifiedAfterUnknown,
        )

        // Body limit matches KanbanClient (20_000 code points).
        assertEquals(null, validateKanbanTaskDraft(KanbanTaskWriteDraft(title = "OK", body = "x".repeat(20_000))))
        assertTrue(validateKanbanTaskDraft(KanbanTaskWriteDraft(title = "Too long", body = "x".repeat(20_001))) != null)

        // Non-dependency 409 conflicts must not be prefixed with "前置任务尚未完成：".
        val switchConflict = resolveKanbanMoveConflictMessage(409, blockReason = null, fallback = "看板已切换，已取消提交")
        assertEquals("看板已切换，已取消提交", switchConflict)
        assertFalse(switchConflict.contains("前置任务尚未完成"))
    }

    @Test
    fun rpcActionDeferred501DoesNotPoisonEndpointCacheAndReassignChecksReturnedCardId() =
        runTest {
            val topDeferred = ServiceReadDeferred(ServiceIssue.SERVER, 5_000L)
            val topRpcDeferred = RpcActionDeferred(ServiceIssue.UNSUPPORTED)
            assertTrue(mapKanbanTransportFailure(topDeferred, write = true) === topDeferred)
            assertTrue(mapKanbanTransportFailure(topRpcDeferred, write = true) === topRpcDeferred)

            val loopback = InetAddress.getLoopbackAddress()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            var throwDeferred = true
            val http =
                OkHttpClient
                    .Builder()
                    .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                    .proxy(Proxy.NO_PROXY)
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                        },
                    ).addInterceptor { chain ->
                        if (throwDeferred) {
                            throw java.io.IOException("deferred", RpcActionDeferred(ServiceIssue.UNSUPPORTED))
                        }
                        chain.proceed(chain.request())
                    }.build()
            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                val cache = GatewayCapabilityCache()
                val client = KanbanClient(origin, http, accountKey = "acct-1", capabilityCache = cache)
                try {
                    val deferredErr = runCatching { client.addComment("eng", "t-1", "hi") }.exceptionOrNull()
                    assertTrue(deferredErr is RpcActionDeferred)
                    assertEquals(501, (deferredErr as ApiException).httpCode)
                    assertFalse(deferredErr.maybeAccepted)
                    assertEquals(0, server.requestCount)

                    // Subsequent call must still reach the server because RpcActionDeferred(501) must never poison cache.
                    throwDeferred = false
                    server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
                    val applied = client.addComment("eng", "t-1", "hi")
                    assertTrue(applied is KanbanWriteOutcome.Applied)
                    assertEquals(1, server.requestCount)

                    // reassignTask taskObj branch must reject mismatched card.id as UnknownOutcome.
                    val mismatchedReassign = """{"task":{"id":"t-other","title":"Wrong","status":"todo","assignee":"alpha"}}"""
                    server.enqueue(MockResponse().setResponseCode(200).setBody(mismatchedReassign))
                    val out = client.reassignTask("eng", "t-1", "alpha", setOf("alpha"))
                    assertTrue(out is KanbanWriteOutcome.UnknownOutcome)
                } finally {
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }
}
