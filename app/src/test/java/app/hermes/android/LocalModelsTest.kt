package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LocalModelsTest {
    private lateinit var server: MockWebServer
    private lateinit var client: LocalModelsClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = LocalModelsClient(server.url("/"), OkHttpClient(), profile = "work")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun statusHardwareAndCatalogParseFitAndPlacementDetails() =
        runBlocking {
            server.enqueue(
                MockResponse().setBody(
                    """
                    {
                      "enabled": true,
                      "tag": "b5500",
                      "configured_tag": "b5600",
                      "update_available": true,
                      "runtime_installed": true,
                      "runtime_backend": "vulkan",
                      "server_running": true,
                      "server_base_url": "http://127.0.0.1:41234/v1",
                      "active_model_id": "qwen3-14b-q4_k_m",
                      "loaded_models": {"qwen3-14b-q4_k_m": "loaded"},
                      "loading": {"qwen3-14b-q4_k_m": {"stage": "weights", "value": 0.75, "percent": 75}},
                      "placement": {
                        "qwen3-14b-q4_k_m": {
                          "window": 65536,
                          "window_label": "64K",
                          "spilled": false,
                          "granted_window": 65536,
                          "granted_window_label": "64K"
                        }
                      },
                      "models": [{"id": "qwen3-14b-q4_k_m", "size_bytes": 9663676416, "size_label": "9.0 GB"}],
                      "models_dir": "/home/user/.hermes/models"
                    }
                    """.trimIndent(),
                ),
            )
            server.enqueue(
                MockResponse().setBody(
                    """
                    {
                      "uma": false,
                      "vram_total_bytes": 17179869184,
                      "vram_usable_bytes": 15032385536,
                      "ram_total_bytes": 34359738368,
                      "ram_available_bytes": 21474836480,
                      "vram_label": "16.0 GB",
                      "gpu_name": "RTX 4080",
                      "gpu_util_percent": 32,
                      "vram_used_bytes": 10737418240
                    }
                    """.trimIndent(),
                ),
            )
            server.enqueue(
                MockResponse().setBody(
                    """
                    {
                      "models": [
                        {
                          "id": "qwen3-14b",
                          "display_name": "Qwen 3 14B",
                          "description": "Fast local coding model",
                          "native_context": 131072,
                          "native_context_label": "128K",
                          "recommended": true,
                          "recommended_reason": "best-gpu-fit",
                          "downloaded": true,
                          "downloaded_model_id": "qwen3-14b-q4_k_m",
                          "downloaded_quant": "Q4_K_M",
                          "mtp": true,
                          "vision": true,
                          "needs_engine": false,
                          "fits": true,
                          "model_id": "qwen3-14b-q4_k_m",
                          "quant": "Q4_K_M",
                          "quant_validated": true,
                          "size_bytes": 9663676416,
                          "size_label": "9.0 GB",
                          "variant_count": 3,
                          "start_window": 65536,
                          "start_window_label": "64K",
                          "spilled": false,
                          "fit_summary": "starts at 64K and grows toward 128K as you use it"
                        },
                        {
                          "id": "giant-235b",
                          "display_name": "Giant 235B",
                          "description": "Too big",
                          "native_context": 131072,
                          "native_context_label": "128K",
                          "recommended": false,
                          "downloaded": false,
                          "needs_engine": true,
                          "min_engine": "b5700",
                          "fits": false,
                          "size_bytes": 128849018880,
                          "size_label": "120.0 GB",
                          "fit_summary": "Needs more memory than this machine has",
                          "fit_detail": "exceeds GPU + system memory"
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
            )

            val status = client.readStatusAndAdoptLegacyModels()
            assertTrue(status.supported)
            assertTrue(status.updateAvailable)
            assertEquals("vulkan", status.runtimeBackend)
            assertEquals("loaded", status.loadedModels["qwen3-14b-q4_k_m"])
            assertEquals(75, status.loading["qwen3-14b-q4_k_m"]?.percent)
            assertEquals("64K", status.placement["qwen3-14b-q4_k_m"]?.grantedWindowLabel)
            assertEquals(1, status.models.size)

            val hw = client.fetchHardware()
            assertEquals("RTX 4080", hw.gpuName)
            assertEquals(32, hw.gpuUtilPercent)
            assertEquals("16.0 GB", hw.vramLabel)

            val catalog = client.fetchCatalog()
            assertEquals(2, catalog.size)
            assertTrue(catalog[0].recommended)
            assertTrue(catalog[0].vision && catalog[0].mtp)
            assertFalse(catalog[1].fits)
            assertTrue(catalog[1].needsEngine)
            assertEquals("b5700", catalog[1].minEngine)
        }

    @Test
    fun unsupportedServerDegradesCleanlyOnStatus404() =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}"""))
            val status = client.readStatusAndAdoptLegacyModels()
            assertFalse(status.supported)
            assertFalse(status.serverRunning)
        }

    @Test
    fun lifecycleDownloadJobsAndHuggingFaceRoutesMatchUpstreamContracts() =
        runBlocking {
            server.enqueue(MockResponse().setBody("""{"job_id":"job01","backend":"cuda","tag":"b5600"}"""))
            server.enqueue(
                MockResponse().setBody(
                    """{"job_id":"job02","model_id":"qwen3-14b","display_name":"Qwen 3 14B","needs_runtime":false,"needs_download":true,"download_bytes":9663676416}""",
                ),
            )
            server.enqueue(MockResponse().setBody("""{"job_id":"job03","model_id":"qwen3-14b-q4_k_m"}"""))
            server.enqueue(MockResponse().setBody("""{"ok":true,"paused":true}"""))
            server.enqueue(MockResponse().setBody("""{"ok":true,"resumed":true}"""))
            server.enqueue(
                MockResponse().setBody(
                    """
                    {
                      "jobs": [
                        {
                          "job_id": "job03",
                          "kind": "model-download",
                          "target": "Qwen 3 14B (Q4_K_M)",
                          "model_id": "qwen3-14b",
                          "status": "running",
                          "phase": "downloading",
                          "detail": "Downloading Qwen 3 14B",
                          "total_bytes": 1000,
                          "done_bytes": 500,
                          "percent": 50,
                          "can_pause": true,
                          "can_resume": false,
                          "bytes_per_sec": 5242880.0,
                          "eta_seconds": 65
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
            )
            server.enqueue(MockResponse().setBody("""{"ok":true,"action":"stop"}"""))
            server.enqueue(MockResponse().setBody("""{"ok":true}"""))
            server.enqueue(MockResponse().setBody("""{"job_id":"job04"}"""))
            server.enqueue(MockResponse().setBody("""{"ok":true}"""))
            server.enqueue(
                MockResponse().setBody(
                    """{"hits":[{"repo":"unsloth/Qwen3-14B-GGUF","downloads":50000,"likes":420,"updated":"2026-12-20","gated":false}]}""",
                ),
            )
            server.enqueue(
                MockResponse().setBody(
                    """{"files":[{"label":"Q4_K_M","paths":["Qwen3-14B-Q4_K_M.gguf"],"total_bytes":9100000000,"fit":"fits-gpu"}]}""",
                ),
            )
            server.enqueue(MockResponse().setBody("""{"job_id":"job05","model_id":"Qwen3-14B-Q4_K_M"}"""))
            server.enqueue(MockResponse().setBody("""{"ok":true,"model_id":"custom-local","companions":["mmproj"]}"""))

            val install = client.installRuntime("cuda")
            assertEquals("job01", install.jobId)
            val installReq = server.takeRequest()
            assertEquals("/api/local-models/runtime/install?profile=work", installReq.path)
            assertEquals("cuda", JSONObject(installReq.body.readUtf8()).getString("backend"))

            val quick = client.startQuickstart("qwen3-14b")
            assertEquals("job02", quick.jobId)
            assertEquals("/api/local-models/quickstart?profile=work", server.takeRequest().path)

            val dl = client.startDownload("qwen3-14b")
            assertEquals("job03", dl.jobId)
            assertEquals("/api/local-models/download", server.takeRequest().path)

            assertTrue(client.pauseDownload("job03"))
            assertEquals("/api/local-models/download/pause", server.takeRequest().path)
            assertTrue(client.resumeDownload("job03"))
            assertEquals("/api/local-models/download/resume", server.takeRequest().path)

            val jobs = client.fetchJobs()
            assertEquals(1, jobs.size)
            assertEquals(50, jobs.single().percent)
            assertEquals("5.0 MB/s", formatTransferRate(jobs.single().bytesPerSec))
            assertEquals("1m 5s", formatEtaDuration(jobs.single().etaSeconds))
            assertEquals("/api/local-models/jobs", server.takeRequest().path)

            assertTrue(client.controlServer(LocalServerAction.STOP))
            val stopReq = server.takeRequest()
            assertEquals("stop", JSONObject(stopReq.body.readUtf8()).getString("action"))

            assertTrue(client.ejectModel("qwen3-14b-q4_k_m"))
            assertEquals("/api/local-models/eject", server.takeRequest().path)

            assertEquals("job04", client.activateModel("qwen3-14b-q4_k_m"))
            assertEquals("/api/local-models/activate?profile=work", server.takeRequest().path)

            assertTrue(client.deleteModel("qwen3-14b-q4_k_m"))
            val delReq = server.takeRequest()
            assertEquals("DELETE", delReq.method)
            assertEquals("/api/local-models/models/qwen3-14b-q4_k_m", delReq.path)

            val hits = client.searchHuggingFace("qwen3", limit = 10)
            assertEquals("unsloth/Qwen3-14B-GGUF", hits.single().repo)
            assertEquals("/api/local-models/search?q=qwen3&limit=10", server.takeRequest().path)

            val files = client.fetchHuggingFaceRepoFiles("unsloth/Qwen3-14B-GGUF")
            assertEquals(HfFitVerdict.FITS_GPU, files.single().fit)
            assertEquals("/api/local-models/search/files?repo=unsloth%2FQwen3-14B-GGUF", server.takeRequest().path)

            val browsed = client.downloadBrowsedModel("unsloth/Qwen3-14B-GGUF", listOf("Qwen3-14B-Q4_K_M.gguf"))
            assertEquals("job05", browsed.jobId)
            assertEquals("/api/local-models/download-browsed", server.takeRequest().path)

            val sideload = client.sideloadModel("/data/models/custom-local.gguf")
            assertEquals("custom-local", sideload.modelId)
            assertEquals(listOf("mmproj"), sideload.companions)
            assertEquals("/api/local-models/sideload", server.takeRequest().path)
        }

    @Test
    fun rejectsTraversalAndInvalidInputsAndRespectsRevocationGuard() {
        assertFalse(isValidLocalModelId("../secret"))
        assertFalse(isValidLocalModelId("a/b"))
        assertFalse(isValidHfRepoId("no-slash"))
        assertFalse(isValidHfRepoId("a/../b"))

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { client.deleteModel("../escape") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { client.downloadBrowsedModel("org/repo", listOf("README.md")) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { client.sideloadModel("/tmp/not-a-model.bin") }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                client.controlServer(LocalServerAction.STOP) {
                    throw CancellationException("revoked")
                }
            }
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun incompleteAndMismatchedReceiptsCannotBecomeSuccessfulDownloadsOrDeletions() =
        runBlocking {
            for (response in listOf(
                "{}",
                """{"ok":true}""",
                """{"job_id":"../x","model_id":"m"}""",
                """{"job_id":"job123","model_id":"m","already_downloaded":true}""",
            )) {
                server.enqueue(MockResponse().setBody(response))
                val error = runCatching { client.startDownload("m") }.exceptionOrNull() as ApiException
                assertTrue(error.maybeAccepted)
            }
            server.enqueue(MockResponse().setBody("{}"))
            assertTrue(runCatching { client.deleteModel("m") }.isFailure)
            server.enqueue(MockResponse().setBody("""{"ok":true,"action":"start"}"""))
            assertTrue(runCatching { client.controlServer(LocalServerAction.STOP) }.isFailure)
            server.enqueue(MockResponse().setBody("""{"ok":true}"""))
            assertTrue(runCatching { client.sideloadModel("/data/files/m.gguf") }.isFailure)
            server.enqueue(MockResponse().setBody("""{"jobs":[{"job_id":"abc"}]}"""))
            assertTrue(runCatching { client.fetchJobs() }.isFailure)
            server.enqueue(MockResponse().setBody("""{"job_id":"other","status":"done"}"""))
            assertTrue(runCatching { client.fetchJob("expected") }.isFailure)
            assertEquals(9, server.requestCount)
        }

    @Test
    fun splitFilesAreIndivisibleAndDownloadsNeverUseAHostOrGrantFromAnotherBot() =
        runBlocking {
            assertTrue(validModelParts(listOf("Q4/part-1.gguf", "Q4/part-2.GGUF")))
            listOf("no.txt", "../part-2.gguf", "r\\p.gguf", "part-1.gguf", "/root.gguf", "q//model.gguf").forEach { other ->
                assertTrue(runCatching { client.downloadBrowsedModel("owner/repo", listOf("Q4/part-1.gguf", other)) }.isFailure)
            }
            val owner = ModelWorkspaceAccess(ServiceAvailability(local = true), "work", "synthetic", { false }, {})
            assertTrue(runCatching { LocalModelsClient(server.url("/"), OkHttpClient(), "other", owner) }.isFailure)
            val revoked = LocalModelsClient(server.url("/"), OkHttpClient(), "work", owner)
            assertTrue(runCatching { revoked.activateModel("m") }.isFailure)
            assertEquals(0, server.requestCount)
        }

    @Test
    fun statusAndDeleteDoNotFollowAnImmediate503Replay() =
        runBlocking {
            repeat(2) { server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0")) }
            server.enqueue(MockResponse().setBody("""{"ok":true}"""))
            val read = runCatching { client.readStatusAndAdoptLegacyModels() }.exceptionOrNull()
            assertTrue(read is ApiException && read.maybeAccepted && !read.retryable)
            assertEquals(1, server.requestCount)
            val deletion = runCatching { client.deleteModel("demo") }.exceptionOrNull()
            assertTrue(deletion is ApiException && deletion.maybeAccepted && !deletion.retryable)
            assertEquals(2, server.requestCount)
            assertEquals("/api/local-models/status", server.takeRequest().path)
            assertEquals("/api/local-models/models/demo", server.takeRequest().path)
        }

    @Test
    fun aTargetMustStillMatchAndASecondConsentNeverSurvivesDisconnect() =
        runBlocking {
            val host = ModelHost(client, this, guard = {})

            suspend fun finish() =
                kotlinx.coroutines.withTimeout(5_000L) {
                    while (!host.idle) kotlinx.coroutines.delay(5)
                }

            fun enqueueStatus(size: Int) {
                server.enqueue(
                    MockResponse().setBody(
                        """{"runtime_installed":true,"server_running":true,"models":[{"id":"demo","size_bytes":$size}]}""",
                    ),
                )
                server.enqueue(MockResponse().setBody("""{"jobs":[]}"""))
                server.enqueue(MockResponse().setBody("""{"ram_total_bytes":134217728}"""))
            }
            enqueueStatus(32)
            host.requestRead()
            host.consentToReadModels()
            finish()
            val first = checkNotNull(host.status).models.single()
            host.requestDeletionCheck(first)
            host.cancelRead()
            host.consentToReadModels()
            finish()
            assertEquals(3, server.requestCount)
            enqueueStatus(64)
            host.requestDeletionCheck(first)
            host.consentToReadModels()
            finish()
            assertEquals("模型文件已变化。请重新选择。", host.problem)
            assertEquals(null, host.action)
            val next = checkNotNull(host.status).models.single()
            host.requestDeletionCheck(first)
            assertFalse(host.readingConsent)
            enqueueStatus(64)
            host.requestDeletionCheck(next)
            host.consentToReadModels()
            finish()
            val decision = checkNotNull(host.action)
            assertTrue(decision.destructive && "demo" in decision.description)
            host.networkChanged(true)
            host.networkChanged(false)
            host.run(decision)
            finish()
            assertEquals(9, server.requestCount)
            repeat(9) { assertEquals("GET", server.takeRequest().method) }
        }

    @Test
    fun movingLegacyFilesAlwaysNeedsFreshConsentAndNeverFollowsAJobOrReconnection() =
        runBlocking {
            val moved = mutableListOf<String>()
            val legacy = mutableListOf("before.gguf")
            val transport =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        if (chain.request().url.encodedPath == "/api/local-models/status") {
                            moved.addAll(legacy)
                            legacy.clear()
                        }
                        chain.proceed(chain.request())
                    }.build()
            val api = LocalModelsClient(server.url("/"), transport, "work")
            val host = ModelHost(api, this, guard = {})

            suspend fun finish() =
                kotlinx.coroutines.withTimeout(5_000L) {
                    while (!host.idle) kotlinx.coroutines.delay(5)
                }
            host.refresh()
            host.cancelRead()
            host.consentToReadModels()
            host.requestRead()
            host.networkChanged(true)
            host.networkChanged(false)
            host.consentToReadModels()
            host.visit(LocalModelsTab.INSTALLED)
            host.visit(LocalModelsTab.STATUS)
            finish()
            assertTrue(moved.isEmpty())
            assertEquals(0, server.requestCount)
            server.enqueue(MockResponse().setBody("""{"runtime_installed":true,"server_running":true,"models":[]}"""))
            server.enqueue(MockResponse().setBody("""{"jobs":[]}"""))
            server.enqueue(MockResponse().setBody("""{"ram_total_bytes":134217728}"""))
            host.requestRead()
            host.consentToReadModels()
            host.consentToReadModels()
            finish()
            assertEquals(listOf("before.gguf"), moved)
            assertEquals(3, server.requestCount)
            assertEquals("/api/local-models/status", server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)?.path)
            assertEquals("/api/local-models/jobs", server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)?.path)
            assertEquals("/api/local-models/hardware", server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)?.path)
            legacy.add("later.gguf")
            server.enqueue(MockResponse().setBody("""{"jobs":[]}"""))
            host.ask("操作", "受控回执", "提交") { "已提交" }
            host.run(checkNotNull(host.action))
            finish()
            assertEquals("/api/local-models/jobs", server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)?.path)
            host.networkChanged(true)
            host.networkChanged(false)
            host.consentToReadModels()
            val reopened = ModelHost(api, this, guard = {})
            reopened.consentToReadModels()
            finish()
            assertEquals(4, server.requestCount)
            assertEquals(listOf("later.gguf"), legacy)
            assertEquals(listOf("before.gguf"), moved)
        }

    @Test
    fun missingMixedOrReorderedNumberedPartsAreVisibleButNeverSubmitted() =
        runBlocking {
            val one = "quant/sample-00001-of-00002.gguf"
            val two = "quant/sample-00002-of-00002.gguf"
            val complete = listOf(one, two)
            assertTrue(validModelParts(complete))
            listOf(
                listOf(one),
                listOf(two),
                listOf(one, "ordinary.gguf"),
                complete.reversed(),
                listOf(one, two.replace("sample", "different")),
                listOf(one, two.replace("00002.gguf", "00003.gguf")),
            ).forEach { paths ->
                assertFalse(validModelParts(paths))
                assertTrue(runCatching { client.downloadBrowsedModel("owner/repo", paths) }.isFailure)
            }
            assertEquals(0, server.requestCount)
            server.enqueue(
                MockResponse().setBody("""{"files":[{"label":"partial","paths":["$one"]},{"label":"full","paths":["ok.gguf"]}]}"""),
            )
            val rows = client.fetchHuggingFaceRepoFiles("owner/repo")
            assertFalse(validModelParts(rows.first().paths))
            assertTrue(validModelParts(rows.last().paths))
            server.enqueue(MockResponse().setBody("""{"job_id":"job01","model_id":"sample"}"""))
            assertEquals("sample", client.downloadBrowsedModel("owner/repo", complete).modelId)
            assertEquals(2, server.requestCount)
        }

    @Test
    fun mismatchedHostReceiptsAndDuplicateRepositoryRowsDoNotConfirmTheChosenModel() =
        runBlocking {
            val reply = """{"job_id":"job01","model_id":"other"}"""
            server.enqueue(MockResponse().setBody(reply))
            assertTrue(runCatching { client.startQuickstart("chosen") }.isFailure)
            server.enqueue(MockResponse().setBody(reply))
            assertTrue(runCatching { client.downloadBrowsedModel("owner/repo", listOf("chosen.gguf")) }.isFailure)
            server.enqueue(MockResponse().setBody("""{"model_id":"other","ok":true}"""))
            assertTrue(runCatching { client.sideloadModel("/data/chosen.gguf") }.isFailure)
            server.enqueue(MockResponse().setBody("""{"job_id":"job01","model_id":"chosen","ok":false}"""))
            assertTrue(runCatching { client.startDownload("chosen") }.isFailure)
            server.enqueue(MockResponse().setBody("""{"hits":[{"repo":"owner/model"},{"repo":"owner/model"}]}"""))
            assertTrue(runCatching { client.searchHuggingFace("model") }.isFailure)
            assertEquals(5, server.requestCount)
        }

    @Test
    fun acquisitionRequiresOneAcceptedJobCompletedBytesAndAnIndependentStagedFile() {
        var valid = true
        val services = ServiceAvailability(local = false, elapsed = { 0L })
        val workspace = ModelWorkspaceAccess(services, "work", "synthetic", { valid }, {})
        val receipt = LocalModelDownloadReceipt("job", "exact")
        val job = LocalModelJob("job", "model-download", "target", "family", "done", "done", totalBytes = 4096, doneBytes = 4096)
        val staged = LocalModelsStatus(models = listOf(StagedLocalModel("exact", 4096, "4 KiB")))

        fun sample() = ModelDownloadEvidence(workspace, "family", null, emptyList())
        assertFalse(sample().confirm(receipt, job.copy(jobId = "old"), staged))
        assertFalse(sample().confirm(receipt, job.copy(status = "running"), staged))
        assertFalse(sample().confirm(receipt, job.copy(doneBytes = 1), staged))
        assertFalse(sample().confirm(receipt, job.copy(modelId = "other"), staged))
        assertFalse(sample().confirm(receipt, job, staged.copy(models = emptyList())))
        assertFalse(sample().confirm(receipt.copy(alreadyDownloaded = true), job, staged))
        val blocked = sample()
        valid = false
        assertFalse(blocked.confirm(receipt, job, staged))
        valid = true
        assertEquals(ServiceStatus.UNKNOWN, services.state(blocked.target).status)
        val proof = sample()
        assertTrue(proof.confirm(receipt, job, staged))
        assertEquals(ServiceStatus.AVAILABLE, services.state(proof.target).status)
        assertEquals(ServicePath.REMOTE_HERMES, proof.target.path)
        assertFalse(proof.confirm(receipt, job, staged))
        val other = ModelDownloadEvidence(workspace, null, "org/repo", listOf("exact.gguf"))
        assertEquals(ServiceStatus.UNKNOWN, services.state(other.target).status)
    }

    @Test
    fun statusReadsAndCachedHubHitsNeitherProveProviderConnectivityNorBypassJobRetryAfter() =
        runBlocking {
            var now = 0L
            val services = ServiceAvailability(local = true, elapsed = { now })
            val owner = ModelWorkspaceAccess(services, "work", "synthetic", { true }, {})
            val origin = server.url("/")
            val transport = OkHttpClient.Builder().addInterceptor { services.observeHermes(it, origin) }.build()
            val bound = LocalModelsClient(origin, transport, "work", owner)
            val jobs = services.rest("/api/local-models/jobs")
            val query = services.rest("/api/local-models/search")
            val downstream =
                services.downstream(
                    ServiceId.MODEL_DISCOVERY,
                    ServiceAction.DISCOVER,
                    ServiceScope.of("huggingface", "search"),
                    "work",
                )
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "90").setBody("{}"))
            assertTrue(runCatching { bound.fetchJobs() }.isFailure)
            assertEquals(ServiceIssue.RATE_LIMITED, services.state(jobs).issue)
            assertTrue(runCatching { bound.fetchJobs() }.exceptionOrNull() is ServiceReadDeferred)
            assertTrue(services.mayRead(query))
            server.enqueue(MockResponse().setBody("""{"hits":[{"repo":"org/example"}]}"""))
            assertEquals("org/example", bound.searchHuggingFace("model").single().repo)
            assertEquals(ServiceStatus.UNKNOWN, services.state(downstream).status)
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "45").setBody("{}"))
            assertTrue(runCatching { bound.searchHuggingFace("new") }.isFailure)
            assertTrue(runCatching { bound.searchHuggingFace("new") }.exceptionOrNull() is ServiceReadDeferred)
            now = 45_001
            assertTrue(services.mayRead(query))
            assertFalse(services.mayRead(jobs))
            now = 90_001
            server.enqueue(MockResponse().setBody("""{"jobs":[]}"""))
            assertTrue(bound.fetchJobs().isEmpty())
            assertEquals(4, server.requestCount)
        }

    @Test
    fun surfacesConflictDetailFromServer409() =
        runBlocking {
            server.enqueue(
                MockResponse()
                    .setResponseCode(409)
                    .setBody("""{"detail":"Setup is already running"}"""),
            )
            var thrown: ApiException? = null
            try {
                client.startQuickstart()
            } catch (e: ApiException) {
                thrown = e
            }
            assertEquals(409, thrown?.httpCode)
            assertEquals("Setup is already running", thrown?.message)
            assertNull(formatTransferRate(-1.0))

            val sanitized = sanitizeLocalModelsErrorText("failed at /home/alice/secret.gguf with Bearer sk-secret-token")
            assertFalse(sanitized.contains("/home/alice"))
            assertFalse(sanitized.contains("sk-secret-token"))
            assertTrue(sanitized.contains("<path>"))
            assertTrue(sanitized.contains("[REDACTED]"))
        }
}
