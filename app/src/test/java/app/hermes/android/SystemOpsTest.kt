package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SystemOpsTest {
    private suspend fun withOpsServer(
        localLogs: LocalAndroidLogBuffer = LocalAndroidLogBuffer(),
        protocols: List<Protocol>? = null,
        block: suspend (MockWebServer, SystemOpsClient) -> Unit,
    ) {
        val loopback = InetAddress.getLoopbackAddress()
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverKeys =
            HandshakeCertificates
                .Builder()
                .heldCertificate(cert)
                .build()
        val clientTrust =
            HandshakeCertificates
                .Builder()
                .addTrustedCertificate(cert.certificate)
                .build()
        val http =
            OkHttpClient
                .Builder()
                .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                .proxy(Proxy.NO_PROXY)
                .apply { if (protocols != null) protocols(protocols) }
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
            val opsClient = SystemOpsClient(origin, http, localLogs)
            try {
                block(server, opsClient)
            } finally {
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }
    }

    @Test
    fun statusHealthStatsIdentityAndRestartRecoveryWorkEndToEnd() =
        runTest {
            withOpsServer { server, client ->
                server.enqueue(
                    MockResponse().setBody(
                        """{"version":"1.0.8","release_date":"2026-12-19","overall":"ok","gateway_running":true,
                        "gateway_state":"running","gateway_busy":false,"gateway_drainable":true,"gateway_mode":"multiplex",
                        "active_agents":2,"active_sessions":5,"config_file_tooling":true,"can_update_hermes":true,
                        "auth_required":true,"nous_session_valid":true,"profiles":["default","work"],"parked_profiles":[],
                        "gateway_platforms":{"telegram":"connected","slack":"disabled"},
                        "components":{"gateway":{"status":"ok","detail":"healthy"}}}""",
                    ),
                )
                server.enqueue(
                    MockResponse().setBody(
                        """{"ok":true,"version":"1.0.8","displayVersion":"v1.0.8","commit":"a6a70598","auth_required":true}""",
                    ),
                )
                server.enqueue(
                    MockResponse().setBody(
                        """{"system":"Linux","release":"6.8","arch":"aarch64","hostname":"hermes-box","python_version":"3.12.7",
                        "hermes_version":"1.0.8","cpu_count":8,"cpu_percent":24.5,"load_avg":[0.4,0.3,0.2],"uptime_seconds":86400,
                        "memory":{"total":16000000000,"used":8000000000,"available":8000000000,"percent":50.0},
                        "disk":{"total":100000000000,"used":40000000000,"free":60000000000,"percent":40.0},
                        "process":{"pid":1234,"rss":120000000,"create_time":1700000000,"num_threads":12},"psutil":true}""",
                    ),
                )
                server.enqueue(
                    MockResponse().setBody("""{"ok":true,"protocolVersion":1,"pid":1234,"role":"serve","servesSpa":true}"""),
                )
                server.enqueue(MockResponse().setBody("""{"ok":true,"pid":4567,"name":"gateway-restart"}"""))
                // Recovery poll 1: 503 during restart
                server.enqueue(MockResponse().setResponseCode(503).setBody("""{"detail":"restarting"}"""))
                // Recovery poll 2: healthy + status running
                server.enqueue(
                    MockResponse().setBody(
                        """{"ok":true,"version":"1.0.8","displayVersion":"v1.0.8","commit":"a6a70598","auth_required":true}""",
                    ),
                )
                server.enqueue(
                    MockResponse().setBody(
                        """{"version":"1.0.8","release_date":"2026-12-19","overall":"ok","gateway_running":true,"gateway_state":"running"}""",
                    ),
                )

                val status = client.getStatus("default")
                assertEquals("1.0.8", status.version)
                assertTrue(status.gatewayRunning)
                assertEquals("connected", status.gatewayPlatforms["telegram"])
                assertEquals("/api/status?profile=default", server.takeRequest().path)

                val health = client.getHealth()
                assertTrue(health.ok)
                assertEquals("a6a70598", health.commit)
                server.takeRequest()

                val stats = client.getSystemStats()
                assertEquals("hermes-box", stats.hostname)
                assertEquals(24.5, stats.cpuPercent ?: 0.0, 0.01)
                assertEquals(60_000_000_000L, stats.disk?.freeBytes)
                server.takeRequest()

                val identity = client.getHostIdentity()
                assertEquals(1234, identity.pid)
                assertTrue(identity.servesSpa)
                server.takeRequest()

                val restart = client.restartGateway("default")
                assertEquals("gateway-restart", restart.name)
                assertEquals("/api/gateway/restart?profile=default", server.takeRequest().path)

                val observed = mutableListOf<GatewayRecoveryState>()
                val recovered = client.awaitGatewayRecovery(profile = "default", maxAttempts = 3, pollIntervalMs = 0L) { observed += it }
                assertTrue(recovered is GatewayRecoveryState.Recovered)
                assertTrue(observed.any { it is GatewayRecoveryState.WaitingForHealth })
            }
        }

    @Test
    fun doctorSecurityAuditBackupDownloadAndImportUploadWork() =
        runTest {
            withOpsServer { server, client ->
                server.enqueue(MockResponse().setBody("""{"ok":true,"pid":101,"name":"doctor"}"""))
                server.enqueue(MockResponse().setBody("""{"ok":true,"pid":102,"name":"security-audit"}"""))
                server.enqueue(
                    MockResponse().setBody(
                        """{"name":"doctor","running":false,"exit_code":0,"pid":101,"lines":["✓ Python 3.12 OK","⚠ gateway not running","✗ permission mismatch"]}""",
                    ),
                )
                server.enqueue(
                    MockResponse().setBody("""{"ok":true,"pid":103,"name":"backup","archive":"/home/u/.hermes/backups/b1.zip"}"""),
                )
                val realZip = createMinimalZip("config.yaml", "model: gpt-5\n")
                server.enqueue(MockResponse().setBody(Buffer().write(realZip)))
                server.enqueue(
                    MockResponse().setBody(
                        """{"ok":true,"pid":104,"name":"import","action_id":"aid123","uploaded_bytes":${realZip.size}}""",
                    ),
                )

                assertEquals("doctor", client.runDoctor("default").name)
                assertEquals("/api/ops/doctor?profile=default", server.takeRequest().path)

                assertEquals("security-audit", client.runSecurityAudit("default").name)
                assertEquals("/api/ops/security-audit?profile=default", server.takeRequest().path)

                val docStatus = client.pollActionStatus("doctor", lines = 100, profile = "default")
                assertFalse(docStatus.running)
                assertEquals(0, docStatus.exitCode)
                assertTrue(docStatus.isTerminalSuccess)
                val findings = parseDiagnosticFindings(docStatus.lines)
                assertEquals(DiagnosticSeverity.PASS, findings[0].severity)
                assertEquals(DiagnosticSeverity.WARNING, findings[1].severity)
                assertNotNull(findings[1].fixHint)
                assertEquals(DiagnosticSeverity.ERROR, findings[2].severity)
                server.takeRequest()

                val backup = client.createBackup(profile = "default", routinesPaused = true)
                assertEquals("/home/u/.hermes/backups/b1.zip", backup.archive)
                val backupBody = JSONObject(server.takeRequest().body.readUtf8())
                assertTrue(backupBody.getBoolean("routines_paused"))

                val out = ByteArrayOutputStream()
                val downloaded = client.downloadBackup("/home/u/.hermes/backups/b1.zip", out, profile = "default")
                assertEquals(realZip.size.toLong(), downloaded)
                assertArrayEquals(realZip, out.toByteArray())
                server.takeRequest()

                val imported =
                    client.importBackupUpload(
                        "b1.zip",
                        realZip,
                        profile = "default",
                        force = true,
                        keepHost = true,
                        requestKey = "req-1",
                    )
                assertEquals("aid123", imported.actionId)
                val importReq = server.takeRequest()
                assertEquals("/api/ops/import-upload?profile=default", importReq.path)
                assertTrue(importReq.getHeader("Content-Type")!!.startsWith("multipart/form-data"))
                val importRawBody = importReq.body.readUtf8()
                assertTrue(importRawBody.contains("name=\"keep_host\""))
                assertTrue(importRawBody.contains("true"))
            }
        }

    @Test
    fun debugShareEnforcesFailClosedInformedConsentAndRedactsSecrets() =
        runTest {
            withOpsServer { server, client ->
                // Missing consent flags MUST fail closed locally without making ANY HTTP request!
                val partialConsent =
                    DebugShareConsent(
                        acknowledgedRedactionFailClosed = true,
                        acknowledgedFileSizeLimit512Kb = true,
                        acknowledgedRecipient = true,
                        acknowledgedRetentionPolicy = false, // missing!
                        confirmed = true,
                    )
                try {
                    client.shareDebugReport(partialConsent)
                    fail("Expected DebugShareConsentRequiredException")
                } catch (_: DebugShareConsentRequiredException) {
                    assertEquals(0, server.requestCount)
                }

                // Full consent sends nous_consent: true
                server.enqueue(
                    MockResponse().setBody(
                        """{"ok":true,"destination":"nous","view_url":"https://support.nousresearch.com/v/abc","upload_id":"up_1","expires_at":"2027-01-05T00:00:00Z","redacted":true}""",
                    ),
                )
                val fullConsent =
                    DebugShareConsent(
                        acknowledgedRedactionFailClosed = true,
                        acknowledgedFileSizeLimit512Kb = true,
                        acknowledgedRecipient = true,
                        acknowledgedRetentionPolicy = true,
                        confirmed = true,
                    )
                val outcome = client.shareDebugReport(fullConsent, lines = 300, profile = "default")
                assertTrue(outcome.ok)
                assertTrue(outcome.redacted)
                assertEquals("up_1", outcome.uploadId)
                val req = server.takeRequest()
                assertEquals("/api/ops/debug-share?profile=default", req.path)
                val body = JSONObject(req.body.readUtf8())
                assertTrue(body.getBoolean("nous_consent"))
                assertEquals(300, body.getInt("lines"))

                // RPC diagnostics.share_nous builder also enforces consent and redacts extra files
                val rpc =
                    buildDiagnosticsShareNousRpc(
                        consent = fullConsent,
                        errorContext = "Authorization: Bearer super_secret_token_987654321",
                        extraFiles = mapOf("android.log" to "api_key=sk-test1234567890abcdef1234"),
                    )
                assertEquals("diagnostics.share_nous", rpc.getString("method"))
                val rpcJson = rpc.toString()
                assertFalse(rpcJson.contains("super_secret_token"))
                assertFalse(rpcJson.contains("sk-test1234567890"))
                assertTrue(rpcJson.contains("[REDACTED"))
            }
        }

    @Test
    fun unreadableDenialsStillClearLiveLogsAndStopPolling() =
        runTest {
            withOpsServer { server, client ->
                val query =
                    LogsViewerUiState(
                        selectedFile = ServerLogFile.AGENT,
                        liveFollow = true,
                        entries = listOf(ParsedLogEntry(0, null, LogLevelFilter.INFO, "agent", null, "private", "private")),
                        availableComponents = listOf("agent"),
                    )
                for (code in listOf(401, 403, 200)) {
                    for (oversized in listOf(false, true)) {
                        val body = if (oversized) Buffer().write(ByteArray(4 * 1024 * 1024 + 1)) else Buffer().writeByte(0xff)
                        server.enqueue(MockResponse().setResponseCode(code).setBody(body))
                        val result = runCatching { client.fetchLogs() }
                        val failure = result.exceptionOrNull() as ApiException
                        val next = query.acceptLogResult(query, result, silent = true)
                        if (code == 200) {
                            assertEquals(if (oversized) 503 else 502, failure.httpCode)
                            assertFalse(result.deniedLogAccess())
                            assertEquals(query.entries, next.entries)
                        } else {
                            assertEquals(code, failure.httpCode)
                            assertFalse(failure.retryable)
                            assertFalse(failure.maybeAccepted)
                            assertTrue(next.entries.isEmpty())
                            assertTrue(next.availableComponents.isEmpty())
                            assertFalse(next.liveFollow)
                        }
                    }
                }
                server.enqueue(MockResponse().setResponseCode(403).setBody("""{"detail":"restricted logs"}"""))
                val denied = runCatching { client.fetchLogs() }.exceptionOrNull() as ApiException
                assertEquals(403, denied.httpCode)
                assertEquals("restricted logs", denied.message)
                assertEquals(7, server.requestCount)
            }
        }

    @Test
    fun logsViewerSupportsAll8ServerLogFilesFiltersAndLocalAndroidLogs() =
        runTest {
            val localBuffer = LocalAndroidLogBuffer()
            localBuffer.record(
                level = LogLevelFilter.ERROR,
                component = "android.sync",
                message = "Failed with api_key=sk-fake000000000000000000",
                taskRef = "sess_fail_99",
            )
            localBuffer.record(
                level = LogLevelFilter.DEBUG,
                component = "android.ui",
                message = "Rendered frame",
            )

            withOpsServer(localLogs = localBuffer) { server, client ->
                // Verify all 8 server log files are mapped
                val serverFiles = ServerLogFile.entries.filter { !it.isLocal }
                assertEquals(
                    listOf("agent", "errors", "gateway", "gui", "desktop", "update", "handoff", "mcp"),
                    serverFiles.map { it.wireKey },
                )

                server.enqueue(
                    MockResponse().setBody(
                        """{"file":"errors","lines":[
                        "2026-12-22 10:00:01 ERROR [sess_42] gateway.run: Upstream 502 on task",
                        "Traceback: timeout"
                    ]}""",
                    ),
                )
                val remote =
                    client.fetchLogs(
                        file = ServerLogFile.ERRORS,
                        lines = 999, // must clamp to 500
                        level = LogLevelFilter.WARNING,
                        component = "gateway",
                        search = "502",
                        profile = "default",
                    )
                val req = server.takeRequest()
                assertTrue(req.path!!.contains("file=errors"))
                assertTrue(req.path!!.contains("lines=500"))
                assertTrue(req.path!!.contains("level=WARNING"))
                assertTrue(req.path!!.contains("component=gateway"))
                assertTrue(req.path!!.contains("search=502"))

                assertEquals(2, remote.entries.size)
                assertEquals(LogLevelFilter.ERROR, remote.entries[0].level)
                assertEquals("gateway.run", remote.entries[0].component)
                assertEquals("sess_42", remote.entries[0].relatedTaskRef)
                // Continuation line inherits level & task ref
                assertEquals(LogLevelFilter.ERROR, remote.entries[1].level)
                assertEquals("sess_42", remote.entries[1].relatedTaskRef)

                // Local Android logs filter + redaction + task link
                val local = client.fetchLogs(file = ServerLogFile.LOCAL_ANDROID, level = LogLevelFilter.ERROR)
                assertEquals(1, local.entries.size)
                val localEntry = local.entries.single()
                assertEquals("sess_fail_99", localEntry.relatedTaskRef)
                assertFalse(localEntry.rawLine.contains("sk-fake"))
                assertTrue(localEntry.rawLine.contains("[REDACTED"))
            }
        }

    @Test
    fun writeGuardAbortsOpsWriteBeforeNetworkAndErrorsAreSanitized() =
        runTest {
            val loopback = InetAddress.getLoopbackAddress()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverKeys =
                HandshakeCertificates
                    .Builder()
                    .heldCertificate(cert)
                    .build()
            val clientTrust =
                HandshakeCertificates
                    .Builder()
                    .addTrustedCertificate(cert.certificate)
                    .build()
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
                val blocked = SystemOpsClient(origin, http, writeGuard = NativeWriteGuard { throw ApiException("revoked", 401) })
                val open = SystemOpsClient(origin, http)
                try {
                    var aborted = false
                    try {
                        blocked.restartGateway("default")
                    } catch (e: ApiException) {
                        aborted = e.httpCode == 401
                    }
                    assertTrue(aborted)
                    assertEquals(0, server.requestCount)

                    server.enqueue(
                        MockResponse()
                            .setResponseCode(500)
                            .setBody("""{"detail":"crash in /root/.hermes/config.yaml with api_key=sk-secret9999999999999999"}"""),
                    )
                    var errMsg = ""
                    try {
                        open.runDoctor("default")
                    } catch (e: ApiException) {
                        errMsg = e.message.orEmpty()
                    }
                    assertFalse(errMsg.contains("/root/.hermes"))
                    assertFalse(errMsg.contains("sk-secret9999999999999999"))
                } finally {
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    private fun createMinimalZip(
        entryName: String,
        content: String,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(entryName))
            zip.write(content.encodeToByteArray())
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    @Test(timeout = 15_000L)
    fun downloadBackupHandlesOneByteChunksRejectsTruncatedZipsAndClosesOnOwner() =
        runBlocking {
            val realZip = createMinimalZip("config.yaml", "model: gpt-5\nprovider: openai\n")
            // HTTP/1.1 is required so MockWebServer's Transfer-Encoding: chunked framing is decoded instead of sent as raw h2 DATA.
            withOpsServer(protocols = listOf(Protocol.HTTP_1_1)) { server, client ->
                // 1. 1-byte chunks ('P', 'K', 3, 4, ...) succeed with exact bytes.
                server.enqueue(MockResponse().setChunkedBody(Buffer().write(realZip), 1))
                val chunkedOut = ByteArrayOutputStream()
                val downloaded = client.downloadBackup("/backups/b1.zip", chunkedOut)
                assertEquals(realZip.size.toLong(), downloaded)
                assertArrayEquals(realZip, chunkedOut.toByteArray())

                // 2a. 6-byte fake PK header rejected with 502 and zero bytes written.
                val fakeShort = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4, 0, 0)
                server.enqueue(MockResponse().setBody(Buffer().write(fakeShort)))
                val shortOut = ByteArrayOutputStream()
                val shortErr = runCatching { client.downloadBackup("/backups/short.zip", shortOut) }.exceptionOrNull() as? ApiException
                assertEquals(502, shortErr?.httpCode)
                assertEquals(0, shortOut.size())

                // 2b. Valid ZIP truncated mid-EOCD (chunked clean EOF) rejected with 502.
                val truncatedEocd = realZip.copyOf(realZip.size - 4)
                server.enqueue(MockResponse().setChunkedBody(Buffer().write(truncatedEocd), 32))
                val truncErr =
                    runCatching { client.downloadBackup("/backups/trunc.zip", ByteArrayOutputStream()) }.exceptionOrNull() as? ApiException
                assertEquals(502, truncErr?.httpCode)

                // 2c. Short declared Content-Length (<= 21) rejected before writing.
                server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(20))).setHeader("Content-Length", "20"))
                val clOut = ByteArrayOutputStream()
                val clErr = runCatching { client.downloadBackup("/backups/cl.zip", clOut) }.exceptionOrNull() as? ApiException
                assertEquals(502, clErr?.httpCode)
                assertEquals(0, clOut.size())

                // 2d. Valid PK header + EOCD offsets with corrupted central directory (no PK\x01\x02) rejected with 502.
                val badCd = realZip.copyOf()
                val cdSigPos =
                    (0..badCd.size - 4).first { idx ->
                        badCd[idx] == 0x50.toByte() &&
                            badCd[idx + 1] == 0x4B.toByte() &&
                            badCd[idx + 2] == 0x01.toByte() &&
                            badCd[idx + 3] == 0x02.toByte()
                    }
                badCd[cdSigPos] = 0x00
                badCd[cdSigPos + 1] = 0x00
                server.enqueue(MockResponse().setBody(Buffer().write(badCd)))
                val badCdErr =
                    runCatching { client.downloadBackup("/backups/bad-cd.zip", ByteArrayOutputStream()) }.exceptionOrNull() as? ApiException
                assertEquals(502, badCdErr?.httpCode)

                // 3a. Blocked write cancel: exits under 2s BEFORE releasing 30s latch, never calls close(), zero writes after close.
                server.enqueue(MockResponse().setBody(Buffer().write(realZip)))
                val enteredWrite = CountDownLatch(1)
                val releaseWrite = CountDownLatch(1)
                val closed = AtomicBoolean(false)
                val closedByDownload = AtomicBoolean(false)
                val writesAfterClose = AtomicInteger(0)
                val stream =
                    object : OutputStream() {
                        override fun write(b: Int) {
                            if (closed.get()) writesAfterClose.incrementAndGet()
                            enteredWrite.countDown()
                            releaseWrite.await(30, TimeUnit.SECONDS)
                        }

                        override fun write(
                            b: ByteArray,
                            off: Int,
                            len: Int,
                        ) {
                            if (closed.get()) writesAfterClose.incrementAndGet()
                            enteredWrite.countDown()
                            releaseWrite.await(30, TimeUnit.SECONDS)
                        }

                        override fun close() {
                            closedByDownload.set(true)
                            closed.set(true)
                        }
                    }
                val writeJob =
                    launch(Dispatchers.IO) {
                        try {
                            client.downloadBackup("/backups/slow-write.zip", stream)
                        } finally {
                            assertFalse("downloadBackup must never close caller stream", closedByDownload.get())
                            closed.set(true)
                        }
                    }
                assertTrue(withTimeout(5_000L) { enteredWrite.await(5, TimeUnit.SECONDS) })
                writeJob.cancel(CancellationException("user cancelled"))
                withTimeout(2_000L) { writeJob.join() }
                assertTrue(closed.get())
                assertEquals(0, writesAfterClose.get())
                releaseWrite.countDown()

                // 3b. Blocked headers cancel: exits under 2s BEFORE releasing 30s server header latch.
                val enteredHeaders = CountDownLatch(1)
                val releaseHeaders = CountDownLatch(1)
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            enteredHeaders.countDown()
                            releaseHeaders.await(30, TimeUnit.SECONDS)
                            return MockResponse().setBody(Buffer().write(realZip))
                        }
                    }
                val headerJob =
                    launch(Dispatchers.IO) {
                        client.downloadBackup("/backups/slow-headers.zip", ByteArrayOutputStream())
                    }
                assertTrue(withTimeout(5_000L) { enteredHeaders.await(5, TimeUnit.SECONDS) })
                headerJob.cancel(CancellationException("cancel headers"))
                withTimeout(2_000L) { headerJob.join() }
                releaseHeaders.countDown()

                // 3c. Blocked fixed-length body cancel: all 4 header bytes arrive immediately, then body stalls 30s.
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            MockResponse()
                                .setBody(Buffer().write(realZip))
                                .throttleBody(4, 30, TimeUnit.SECONDS)
                    }
                val enteredBody = CountDownLatch(1)
                val bodyOut =
                    object : OutputStream() {
                        override fun write(b: Int) {
                            enteredBody.countDown()
                        }

                        override fun write(
                            b: ByteArray,
                            off: Int,
                            len: Int,
                        ) {
                            enteredBody.countDown()
                        }
                    }
                val bodyJob =
                    launch(Dispatchers.IO) {
                        client.downloadBackup("/backups/slow-body.zip", bodyOut)
                    }
                assertTrue(withTimeout(5_000L) { enteredBody.await(5, TimeUnit.SECONDS) })
                bodyJob.cancel(CancellationException("cancel body"))
                withTimeout(2_000L) { bodyJob.join() }

                // 3d. Chunked slow-body streaming: rate cap accommodates chunk header + 4-byte ZIP magic, then stalls.
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            MockResponse()
                                .setChunkedBody(Buffer().write(realZip), 16)
                                .throttleBody(32, 30, TimeUnit.SECONDS)
                    }
                val enteredChunkedBody = CountDownLatch(1)
                val chunkedBodyOut =
                    object : OutputStream() {
                        override fun write(b: Int) {
                            enteredChunkedBody.countDown()
                        }

                        override fun write(
                            b: ByteArray,
                            off: Int,
                            len: Int,
                        ) {
                            enteredChunkedBody.countDown()
                        }
                    }
                val chunkedBodyJob =
                    launch(Dispatchers.IO) {
                        client.downloadBackup("/backups/slow-chunked.zip", chunkedBodyOut)
                    }
                assertTrue(withTimeout(5_000L) { enteredChunkedBody.await(5, TimeUnit.SECONDS) })
                chunkedBodyJob.cancel(CancellationException("cancel chunked body"))
                withTimeout(2_000L) { chunkedBodyJob.join() }

                // Large central directory (> 512 KiB): valid ZIP passes, corrupted first CD record fails 502.
                val largeCdOut = ByteArrayOutputStream()
                ZipOutputStream(largeCdOut).use { zip ->
                    val namePad = "d".repeat(160)
                    repeat(2_800) { idx ->
                        zip.putNextEntry(ZipEntry("dir/$idx-$namePad.txt"))
                        zip.closeEntry()
                    }
                }
                val largeCdZip = largeCdOut.toByteArray()
                assertTrue("Expected ZIP > 512 KiB CD, got ${largeCdZip.size} bytes", largeCdZip.size > 512 * 1024)
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.requestUrl?.queryParameter("archive")) {
                                "/backups/large-ok.zip" -> MockResponse().setBody(Buffer().write(largeCdZip))
                                else -> {
                                    val badLarge = largeCdZip.copyOf()
                                    val firstCd =
                                        (0..badLarge.size - 4).first { idx ->
                                            badLarge[idx] == 0x50.toByte() &&
                                                badLarge[idx + 1] == 0x4B.toByte() &&
                                                badLarge[idx + 2] == 0x01.toByte() &&
                                                badLarge[idx + 3] == 0x02.toByte()
                                        }
                                    badLarge[firstCd] = 0x00
                                    MockResponse().setBody(Buffer().write(badLarge))
                                }
                            }
                    }
                val largeOkDest = ByteArrayOutputStream()
                val largeBytes = client.downloadBackup("/backups/large-ok.zip", largeOkDest)
                assertEquals(largeCdZip.size.toLong(), largeBytes)
                assertArrayEquals(largeCdZip, largeOkDest.toByteArray())

                val largeBadErr =
                    runCatching {
                        client.downloadBackup("/backups/large-bad.zip", ByteArrayOutputStream())
                    }.exceptionOrNull() as? ApiException
                assertEquals(502, largeBadErr?.httpCode)
            }
        }

    @Test
    fun backgroundActionStatusParsesInterruptedAndComputesTerminalSuccessStrictly() =
        runTest {
            withOpsServer { server, client ->
                server.enqueue(
                    MockResponse().setBody(
                        """{"name":"import","running":false,"exit_code":0,"action_id":"a1","status":"interrupted","lines":[]}""",
                    ),
                )
                val interrupted = client.pollActionStatus("import", actionId = "a1")
                assertTrue(interrupted.interrupted)
                assertEquals("interrupted", interrupted.status)
                assertFalse(interrupted.isTerminalSuccess)

                server.enqueue(
                    MockResponse().setBody(
                        """{"name":"import","running":false,"exit_code":null,"action_id":"a2","status":"completed","lines":[]}""",
                    ),
                )
                val missingExit = client.pollActionStatus("import", actionId = "a2")
                assertFalse(missingExit.isTerminalSuccess)

                server.enqueue(
                    MockResponse().setBody(
                        """{"name":"import","running":false,"exit_code":0,"action_id":"a3","status":"completed","lines":[]}""",
                    ),
                )
                val ok = client.pollActionStatus("import", actionId = "a3")
                assertTrue(ok.isTerminalSuccess)

                // L1: timeout / timed_out / killed must NEVER report isTerminalSuccess even with exit_code=0.
                for (terminalBad in listOf("timeout", "timed_out", "killed")) {
                    server.enqueue(
                        MockResponse().setBody(
                            """{"name":"import","running":false,"exit_code":0,"action_id":"b","status":"$terminalBad","lines":[]}""",
                        ),
                    )
                    val bad = client.pollActionStatus("import", actionId = "b")
                    assertFalse("Expected $terminalBad not to be terminal success", bad.isTerminalSuccess)
                }

                // H3: verify worker thread interrupt flag is always cleared after cancel-near-exit.
                val realZip = createMinimalZip("config.yaml", "model: gpt-5\n")
                repeat(5) {
                    server.enqueue(MockResponse().setBody(Buffer().write(realZip)))
                    val dlJob =
                        launch(Dispatchers.IO) {
                            try {
                                client.downloadBackup("/backups/race.zip", ByteArrayOutputStream())
                            } catch (_: Exception) {
                                // Expected under immediate cancellation.
                            }
                        }
                    dlJob.cancel(CancellationException("race cancel"))
                    withContext(Dispatchers.Default.limitedParallelism(1)) {
                        withTimeout(5_000L) { dlJob.join() }
                    }
                }
                assertFalse(Thread.currentThread().isInterrupted)
            }
        }

    @Test
    fun backupPollUsesExactIdentifiersAndRejectsMismatchedPid() =
        runTest {
            withOpsServer { server, client ->
                server.enqueue(
                    MockResponse().setBody(
                        """{"name":"backup","running":true,"exit_code":null,"pid":1001,"action_id":"b-9","status":"running","lines":[]}""",
                    ),
                )
                val receipt = SpawnedActionReceipt(ok = true, pid = 1001, name = "backup", actionId = "b-9")
                val running = client.pollActionStatus("backup", actionId = "b-9", profile = "work")
                val runningReq = server.takeRequest()
                assertTrue(runningReq.path?.contains("action_id=b-9") == true)
                assertTrue(runningReq.path?.contains("profile=work") == true)
                assertTrue(running.matchesReceipt(receipt))
                assertFalse(running.isTerminalSuccess)

                server.enqueue(
                    MockResponse().setBody(
                        """{"name":"backup","running":false,"exit_code":0,"pid":1001,"action_id":"b-9","status":"ok","lines":[]}""",
                    ),
                )
                val done = client.pollActionStatus("backup", actionId = "b-9", profile = "work")
                assertTrue(done.matchesReceipt(receipt))
                assertTrue(done.isTerminalSuccess)

                server.enqueue(
                    MockResponse().setBody(
                        """{"name":"backup","running":false,"exit_code":0,"pid":2002,"action_id":"b-9","status":"completed","lines":[]}""",
                    ),
                )
                val wrongPid = client.pollActionStatus("backup", actionId = "b-9", profile = "work")
                assertFalse(wrongPid.matchesReceipt(receipt))

                val pidOnlyReceipt = SpawnedActionReceipt(ok = true, pid = 1001, name = "backup", actionId = null)
                server.enqueue(
                    MockResponse().setBody(
                        """{"name":"backup","running":false,"exit_code":0,"status":"completed","lines":[]}""",
                    ),
                )
                val missingPid = client.pollActionStatus("backup", profile = "work")
                assertFalse(missingPid.matchesReceipt(pidOnlyReceipt))
            }
        }

    @Test
    fun awaitGatewayRecoveryRespectsRetryAfterCooldownOnHealthAndStatusWithSingleRestartPost() =
        runTest {
            val loopback = InetAddress.getLoopbackAddress()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            val nowMs = AtomicLong(1_000L)
            val services = ServiceAvailability(loopback = true, elapsed = nowMs::get)
            val restartPosts = AtomicInteger(0)
            val healthGets = AtomicInteger(0)
            val statusGets = AtomicInteger(0)
            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when {
                                request.method == "POST" && request.path == "/api/gateway/restart?profile=default" -> {
                                    restartPosts.incrementAndGet()
                                    MockResponse().setBody("""{"ok":true,"pid":101,"name":"gateway-restart"}""")
                                }
                                request.method == "GET" && request.path == "/api/health" ->
                                    if (healthGets.incrementAndGet() == 1) {
                                        MockResponse().setResponseCode(503).setHeader("Retry-After", "60")
                                    } else {
                                        MockResponse().setBody(
                                            """{"ok":true,"version":"1.0.8","displayVersion":"v1.0.8",""" +
                                                """"commit":"abc","auth_required":true}""",
                                        )
                                    }
                                request.method == "GET" && request.path == "/api/status?profile=default" ->
                                    if (statusGets.incrementAndGet() == 1) {
                                        MockResponse().setResponseCode(429).setHeader("Retry-After", "60")
                                    } else {
                                        MockResponse().setBody(
                                            """{"version":"1.0.8","release_date":"2026-12-19",""" +
                                                """"overall":"ok","gateway_running":true,"gateway_state":"running"}""",
                                        )
                                    }
                                else -> MockResponse().setResponseCode(404)
                            }
                    }
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                val http =
                    OkHttpClient
                        .Builder()
                        .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                        .proxy(Proxy.NO_PROXY)
                        .dns(
                            object : Dns {
                                override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                            },
                        ).addInterceptor { chain -> services.observeHermes(chain, origin) }
                        .build()
                val client = SystemOpsClient(origin, http, services = services)
                try {
                    assertEquals("gateway-restart", client.restartGateway("default").name)
                    assertEquals(1, restartPosts.get())

                    // Health 503 + Retry-After: 60 pauses polling after 1 GET (0 status GETs, 1 restart POST).
                    val first = client.awaitGatewayRecovery(profile = "default", maxAttempts = 3, pollIntervalMs = 0L)
                    assertTrue(first is GatewayRecoveryState.TimedOut)
                    assertEquals(1, healthGets.get())
                    assertEquals(0, statusGets.get())
                    assertEquals(1, restartPosts.get())

                    // After cooldown expires, health=200 then status=429 + Retry-After: 60 pauses further GETs until next expiry.
                    nowMs.addAndGet(60_000L)
                    val second = client.awaitGatewayRecovery(profile = "default", maxAttempts = 3, pollIntervalMs = 0L)
                    assertTrue(second is GatewayRecoveryState.TimedOut)
                    assertEquals(2, healthGets.get())
                    assertEquals(1, statusGets.get())
                    assertEquals(1, restartPosts.get())

                    // After status cooldown expires, recovery completes cleanly with zero extra restart POSTs.
                    nowMs.addAndGet(60_000L)
                    val third = client.awaitGatewayRecovery(profile = "default", maxAttempts = 3, pollIntervalMs = 0L)
                    assertTrue(third is GatewayRecoveryState.Recovered)
                    assertEquals(3, healthGets.get())
                    assertEquals(2, statusGets.get())
                    assertEquals(1, restartPosts.get())
                } finally {
                    services.retire()
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun writeErrorsAndBackoffAndDownloadBackupPreserveUncertaintyAndRetryAfter() =
        runTest {
            val origin = "https://ops.invalid/".toHttpUrl()
            val queue = java.util.concurrent.ConcurrentLinkedQueue<() -> Response>()
            val http =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        queue
                            .remove()()
                            .newBuilder()
                            .request(chain.request())
                            .build()
                    }.build()
            val client = SystemOpsClient(origin, http)

            fun resp(
                code: Int,
                bytes: ByteArray,
                headers: Map<String, String> = emptyMap(),
            ): Response =
                Response
                    .Builder()
                    .request(Request.Builder().url(origin).build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("")
                    .apply { headers.forEach { (k, v) -> header(k, v) } }
                    .body(bytes.toResponseBody())
                    .build()

            // Malformed JSON on 200 write -> maybeAccepted=true, retryable=false.
            queue.add { resp(200, "{bad".encodeToByteArray()) }
            val badJson = runCatching { client.restartGateway("default") }.exceptionOrNull() as ApiException
            assertTrue(badJson.maybeAccepted)
            assertFalse(badJson.retryable)

            // Oversized 200 write -> maybeAccepted=true, retryable=false.
            queue.add { resp(200, ByteArray(4 * 1024 * 1024 + 8) { 'a'.code.toByte() }) }
            val largeWrite = runCatching { client.restartGateway("default") }.exceptionOrNull() as ApiException
            assertTrue(largeWrite.maybeAccepted)
            assertFalse(largeWrite.retryable)

            // Invalid UTF-8 on 200 write -> maybeAccepted=true, retryable=false.
            queue.add { resp(200, byteArrayOf(0xC3.toByte(), 0x28.toByte())) }
            val badUtf8 = runCatching { client.restartGateway("default") }.exceptionOrNull() as ApiException
            assertTrue(badUtf8.maybeAccepted)
            assertFalse(badUtf8.retryable)

            // 503 with Date-adjusted Retry-After on write -> maybeAccepted=true, retryable=false.
            queue.add {
                resp(
                    503,
                    """{"detail":"restarting"}""".encodeToByteArray(),
                    mapOf(
                        "Date" to "Wed, 21 Oct 2015 07:28:00 GMT",
                        "Retry-After" to "Wed, 21 Oct 2015 07:28:25 GMT",
                    ),
                )
            }
            val err503 = runCatching { client.restartGateway("default") }.exceptionOrNull() as ApiException
            assertTrue(err503.maybeAccepted)
            assertFalse(err503.retryable)
            assertEquals("25", err503.retryAfterHeader)

            // AuthRefreshBackoffIOException unwraps to raw AuthRefreshBackoffException in executeString.
            queue.add { throw AuthRefreshBackoffIOException(AuthRefreshBackoffException(429, 30_000L)) }
            val backoffStr = runCatching { client.getHealth() }.exceptionOrNull()
            assertTrue(backoffStr is AuthRefreshBackoffException)

            // downloadBackup unwraps AuthRefreshBackoffIOException -> raw AuthRefreshBackoffException.
            queue.add { throw AuthRefreshBackoffIOException(AuthRefreshBackoffException(503, 15_000L)) }
            val backoffDl =
                runCatching { client.downloadBackup("/backups/a.zip", ByteArrayOutputStream()) }.exceptionOrNull()
            assertTrue(backoffDl is AuthRefreshBackoffException)

            // downloadBackup preserves Date-adjusted Retry-After on 429/503.
            queue.add {
                resp(
                    429,
                    ByteArray(0),
                    mapOf(
                        "Date" to "Wed, 21 Oct 2015 07:28:00 GMT",
                        "Retry-After" to "Wed, 21 Oct 2015 07:28:50 GMT",
                    ),
                )
            }
            val dl429 =
                runCatching { client.downloadBackup("/backups/a.zip", ByteArrayOutputStream()) }.exceptionOrNull() as ApiException
            assertEquals(429, dl429.httpCode)
            assertEquals("50", dl429.retryAfterHeader)

            // awaitGatewayRecovery aborts cleanly on AuthRefreshBackoffApiException.
            queue.add { throw AuthRefreshBackoffIOException(AuthRefreshBackoffException(429, 10_000L)) }
            val recovery = client.awaitGatewayRecovery(profile = "default", maxAttempts = 5, pollIntervalMs = 0L)
            assertTrue(recovery is GatewayRecoveryState.Failed)
            assertTrue(queue.isEmpty())

            // Excessive Retry-After (300s) fails fast without suspending.
            val nowMs = AtomicLong(1_000L)
            val delayServices = ServiceAvailability(loopback = true, elapsed = nowMs::get)
            val delayQueue = java.util.concurrent.ConcurrentLinkedQueue<Response>()
            val delayHttp =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain -> delayServices.observeHermes(chain, origin) }
                    .addInterceptor { chain ->
                        val raw = delayQueue.remove()
                        val net =
                            Response
                                .Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(raw.code)
                                .message(raw.message)
                                .build()
                        raw
                            .newBuilder()
                            .request(chain.request())
                            .networkResponse(net)
                            .build()
                    }.build()
            val delayClient = SystemOpsClient(origin, delayHttp, services = delayServices)
            delayQueue.add(resp(503, ByteArray(0), mapOf("Retry-After" to "300")))
            val startVirtual = testScheduler.currentTime
            val fastFail = delayClient.awaitGatewayRecovery(profile = "default", maxAttempts = 5, pollIntervalMs = 0L)
            assertTrue(fastFail is GatewayRecoveryState.Failed)
            assertTrue((fastFail as GatewayRecoveryState.Failed).message.contains("300"))
            assertEquals(startVirtual, testScheduler.currentTime)
            assertTrue(delayQueue.isEmpty())
            delayServices.retire()
        }
}
