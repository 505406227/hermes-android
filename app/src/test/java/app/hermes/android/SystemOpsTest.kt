package app.hermes.android

import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Proxy

class SystemOpsTest {
    private suspend fun withOpsServer(
        localLogs: LocalAndroidLogBuffer = LocalAndroidLogBuffer(),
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
                val fakeZip = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4, 0, 0)
                server.enqueue(MockResponse().setBody(Buffer().write(fakeZip)))
                server.enqueue(
                    MockResponse().setBody("""{"ok":true,"pid":104,"name":"import","action_id":"aid123","uploaded_bytes":6}"""),
                )

                assertEquals("doctor", client.runDoctor("default").name)
                assertEquals("/api/ops/doctor?profile=default", server.takeRequest().path)

                assertEquals("security-audit", client.runSecurityAudit("default").name)
                assertEquals("/api/ops/security-audit?profile=default", server.takeRequest().path)

                val docStatus = client.pollActionStatus("doctor", lines = 100, profile = "default")
                assertFalse(docStatus.running)
                assertEquals(0, docStatus.exitCode)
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
                assertEquals(6L, downloaded)
                assertEquals('P'.code.toByte(), out.toByteArray()[0])
                server.takeRequest()

                val imported =
                    client.importBackupUpload(
                        "b1.zip",
                        fakeZip,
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
}
