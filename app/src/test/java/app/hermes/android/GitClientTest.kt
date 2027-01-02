package app.hermes.android

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.net.ConnectException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException

class GitClientTest {
    private suspend fun withGitServer(block: suspend (MockWebServer, GitClient) -> Unit) {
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
            val gitClient = GitClient(origin, http)
            try {
                block(server, gitClient)
            } finally {
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }
    }

    @Test
    fun statusBranchesWorktreesAndDiscoveryCoverReadEndpoints() =
        runTest {
            withGitServer { server, client ->
                // 1. status
                server.enqueue(
                    MockResponse().setBody(
                        """{"branch":"feat/demo","defaultBranch":"main","detached":false,"ahead":2,"behind":1,
                        "staged":1,"unstaged":2,"untracked":1,"conflicted":0,"changed":3,"added":42,"removed":7,
                        "files":[{"path":"src/App.kt","staged":true,"unstaged":false,"untracked":false,"conflicted":false}]}""",
                    ),
                )
                // 2. status null for non-repo
                server.enqueue(MockResponse().setBody("null"))
                // 3. gh-auth
                server.enqueue(MockResponse().setBody("""{"available":true,"authenticated":true}"""))
                // 4. github-pr
                server.enqueue(
                    MockResponse().setBody(
                        """{"title":"Add diff view","state":"open","draft":false,"head_ref":"feat/demo","base_ref":"main",""" +
                            """"author":"alice","additions":10,"deletions":2,"changed_files":1}""",
                    ),
                )
                // 5. worktrees
                server.enqueue(
                    MockResponse().setBody(
                        """{"worktrees":[{"path":"/repo","branch":"main","isMain":true,"detached":false,"locked":false},
                        {"path":"/repo/.worktrees/wt1","branch":"feat/demo","isMain":false,"detached":false,"locked":true}]}""",
                    ),
                )
                // 6. branches
                server.enqueue(
                    MockResponse().setBody(
                        """{"branches":[{"name":"main","checkedOut":true,"isDefault":true,"isRemote":false,"worktreePath":"/repo"},
                        {"name":"origin/release","checkedOut":false,"isDefault":false,"isRemote":true,"worktreePath":null}]}""",
                    ),
                )
                // 7. base-branches
                server.enqueue(
                    MockResponse().setBody("""{"branches":[{"name":"origin/main","isRemote":true,"isDefault":true}]}"""),
                )
                // 8. git-root + default-cwd
                server.enqueue(MockResponse().setBody("""{"root":"/repo"}"""))
                server.enqueue(MockResponse().setBody("""{"cwd":"/repo","branch":"feat/demo"}"""))

                val status = client.getStatus("/repo")
                assertNotNull(status)
                assertEquals("feat/demo", status!!.branch)
                assertEquals(2, status.ahead)
                assertEquals(42, status.added)
                assertEquals("src/App.kt", status.files.single().path)
                assertEquals("/api/git/status?path=%2Frepo", server.takeRequest().path)

                assertNull(client.getStatus("/tmp/not-a-repo"))
                server.takeRequest()

                val ghAuth = client.getGhAuthStatus(refresh = true)
                assertTrue(ghAuth.available && ghAuth.authenticated)
                assertEquals("/api/git/gh-auth?refresh=true", server.takeRequest().path)

                val pr = client.getGitHubPrPreview("NousResearch", "hermes-agent", 42, profile = "default")
                assertEquals("Add diff view", pr?.title)
                val prReq = server.takeRequest()
                assertTrue(prReq.path!!.startsWith("/api/git/github-pr?"))
                assertTrue(prReq.path!!.contains("number=42"))

                val worktrees = client.listWorktrees("/repo")
                assertEquals(2, worktrees.size)
                assertTrue(worktrees[1].locked)
                assertEquals("/api/git/worktrees?path=%2Frepo", server.takeRequest().path)

                val branches = client.listBranches("/repo")
                assertEquals(2, branches.size)
                assertTrue(branches[1].isRemote)
                assertEquals("/api/git/branches?path=%2Frepo", server.takeRequest().path)

                val bases = client.listBaseBranches("/repo")
                assertEquals("origin/main", bases.single().name)
                assertEquals("/api/git/base-branches?path=%2Frepo", server.takeRequest().path)

                assertEquals("/repo", client.discoverGitRoot("/repo/src"))
                assertEquals("/api/fs/git-root?path=%2Frepo%2Fsrc", server.takeRequest().path)

                val def = client.getDefaultWorkspace("default")
                assertEquals("/repo", def.cwd)
                assertEquals("feat/demo", def.branch)
                assertEquals("/api/fs/default-cwd?profile=default", server.takeRequest().path)
            }
        }

    @Test
    fun reviewDiffsCommitShipAndMutationsCoverRemainingEndpoints() =
        runTest {
            withGitServer { server, client ->
                server.enqueue(
                    MockResponse().setBody(
                        """{"files":[{"path":"a.kt","added":5,"removed":1,"status":"M","staged":false}],"base":"abc123"}""",
                    ),
                )
                server.enqueue(MockResponse().setBody("""{"diff":"@@ -1,1 +1,2 @@\n-old\n+new\n"}"""))
                server.enqueue(MockResponse().setBody("""{"diff":"@@ -1,1 +1,1 @@\n-a\n+b\n"}"""))
                server.enqueue(MockResponse().setBody("""{"diff":"+line","recent":"feat: init\nfix: bug"}"""))
                server.enqueue(MockResponse().setBody("""{"sha":"deadbeef"}"""))
                server.enqueue(
                    MockResponse().setBody(
                        """{"ghReady":true,"pr":{"url":"https://github.com/o/r/pull/9","state":"OPEN","number":9}}""",
                    ),
                )
                server.enqueue(
                    MockResponse().setBody(
                        """{"ghReady":true,"prs":[{"branch":"feat/x","draft":true,"number":9,"state":"open",""" +
                            """"title":"T","url":"https://github.com/o/r/pull/9"}]}""",
                    ),
                )
                server.enqueue(MockResponse().setBody("""{"ok":true}""")) // stage
                server.enqueue(MockResponse().setBody("""{"ok":true}""")) // unstage
                server.enqueue(MockResponse().setBody("""{"ok":true}""")) // revert
                server.enqueue(MockResponse().setBody("""{"ok":true}""")) // commit
                server.enqueue(MockResponse().setBody("""{"ok":true}""")) // push
                server.enqueue(MockResponse().setBody("""{"url":"https://github.com/o/r/pull/10"}""")) // create-pr
                server.enqueue(
                    MockResponse()
                        .setResponseCode(507)
                        .setBody(
                            """{"detail":{"code":"worktree_low_disk","message":"low disk","path":"/repo/.worktrees",""" +
                                """"free_bytes":100,"need_bytes":2147483648,"checkout_bytes":512,"floor_bytes":2147482624}}""",
                        ),
                )
                server.enqueue(
                    MockResponse()
                        .setResponseCode(507)
                        .setBody(
                            """{"detail":{"code":"worktree_low_disk","message":"low disk legacy",""" +
                                """"free_bytes":100,"required_bytes":500}}""",
                        ),
                )
                server.enqueue(
                    MockResponse().setBody("""{"path":"/repo/.worktrees/wt2","branch":"hermes/wt2","repoRoot":"/repo"}"""),
                )
                server.enqueue(MockResponse().setBody("""{"removed":"/repo/.worktrees/wt2"}"""))
                server.enqueue(MockResponse().setBody("""{"branch":"main"}"""))

                val list = client.listReviewFiles("/repo", GitReviewScope.LAST_TURN, base = "abc123")
                assertEquals("abc123", list.base)
                assertEquals("a.kt", list.files.single().path)
                assertTrue(server.takeRequest().path!!.contains("scope=lastTurn"))

                val diff = client.getReviewDiff("/repo", "a.kt", GitReviewScope.UNCOMMITTED, staged = true)
                assertTrue(diff.contains("+new"))
                assertTrue(server.takeRequest().path!!.contains("staged=true"))

                val headDiff = client.getFileDiffVsHead("/repo", "a.kt")
                assertTrue(headDiff.contains("+b"))
                assertTrue(server.takeRequest().path!!.startsWith("/api/git/file-diff?"))

                val ctx = client.getCommitContext("/repo")
                assertTrue(ctx.recent.contains("feat: init"))
                server.takeRequest()

                assertEquals("deadbeef", client.revParse("/repo", "HEAD"))
                server.takeRequest()

                val ship = client.getShipInfo("/repo")
                assertTrue(ship.ghReady)
                assertEquals(9, ship.pr?.number)
                server.takeRequest()

                val prList = client.listPrs("/repo", branches = listOf("feat/x"), numbers = listOf(9))
                assertEquals(1, prList.prs.size)
                val prListBody = JSONObject(server.takeRequest().body.readUtf8())
                assertEquals("feat/x", prListBody.getJSONArray("branches").getString(0))
                assertEquals(9, prListBody.getJSONArray("numbers").getInt(0))

                assertTrue(client.stage("/repo", "a.kt"))
                assertEquals("/api/git/review/stage", server.takeRequest().path)

                assertTrue(client.unstage("/repo", "a.kt"))
                assertEquals("/api/git/review/unstage", server.takeRequest().path)

                assertTrue(client.revert("/repo", "a.kt"))
                assertEquals("/api/git/review/revert", server.takeRequest().path)

                assertTrue(client.commit("/repo", "feat: add tests", push = true))
                val commitBody = JSONObject(server.takeRequest().body.readUtf8())
                assertEquals("feat: add tests", commitBody.getString("message"))
                assertTrue(commitBody.getBoolean("push"))

                assertTrue(client.push("/repo"))
                assertEquals("/api/git/review/push", server.takeRequest().path)

                assertEquals("https://github.com/o/r/pull/10", client.createPr("/repo").url)
                assertEquals("/api/git/review/create-pr", server.takeRequest().path)

                val lowDisk = client.addWorktree("/repo", name = "wt2", branch = "hermes/wt2", base = "origin/main")
                assertTrue(lowDisk is GitWorktreeAddResult.LowDisk)
                assertEquals(100L, (lowDisk as GitWorktreeAddResult.LowDisk).freeBytes)
                assertEquals(2147483648L, lowDisk.requiredBytes)
                server.takeRequest()

                val lowDiskLegacy = client.addWorktree("/repo", name = "wt2", branch = "hermes/wt2", base = "origin/main")
                assertTrue(lowDiskLegacy is GitWorktreeAddResult.LowDisk)
                assertEquals(100L, (lowDiskLegacy as GitWorktreeAddResult.LowDisk).freeBytes)
                assertEquals(500L, lowDiskLegacy.requiredBytes)
                server.takeRequest()

                val created = client.addWorktree("/repo", name = "wt2", ignoreDiskSpace = true)
                assertTrue(created is GitWorktreeAddResult.Created)
                assertEquals("hermes/wt2", (created as GitWorktreeAddResult.Created).branch)
                val addBody = JSONObject(server.takeRequest().body.readUtf8())
                assertTrue(addBody.getBoolean("ignoreDiskSpace"))

                assertEquals("/repo/.worktrees/wt2", client.removeWorktree("/repo", "/repo/.worktrees/wt2", force = true))
                val rmBody = JSONObject(server.takeRequest().body.readUtf8())
                assertTrue(rmBody.getBoolean("force"))

                assertEquals("main", client.switchBranch("/repo", "main"))
                val swBody = JSONObject(server.takeRequest().body.readUtf8())
                assertEquals("main", swBody.getString("branch"))
            }
        }

    @Test
    fun lastTurnClassifierDistinguishesUserEditsFromAgentEdits() {
        val preTurn =
            GitTurnSnapshot(
                baseSha = "sha0",
                capturedAtMs = 1000L,
                preTurnFiles =
                    mapOf(
                        "user_only.kt" to GitTurnFileBaseline("user_only.kt", added = 4, removed = 1, status = "M", staged = false),
                        "shared.kt" to GitTurnFileBaseline("shared.kt", added = 2, removed = 0, status = "M", staged = false),
                    ),
            )
        val post =
            listOf(
                GitReviewFile("user_only.kt", added = 4, removed = 1, status = "M", staged = false),
                GitReviewFile("shared.kt", added = 9, removed = 2, status = "M", staged = false),
                GitReviewFile("agent_new.kt", added = 30, removed = 0, status = "?", staged = false),
            )
        val classified = classifyLastTurnChanges(preTurn, postUncommitted = post)
        val byPath = classified.associateBy { it.file.path }

        assertEquals(GitEditOrigin.AGENT_TURN, byPath["agent_new.kt"]?.origin)
        assertEquals(30, byPath["agent_new.kt"]?.turnAddedDelta)

        assertEquals(GitEditOrigin.MIXED_USER_AND_AGENT, byPath["shared.kt"]?.origin)
        assertEquals(7, byPath["shared.kt"]?.turnAddedDelta)
        assertEquals(2, byPath["shared.kt"]?.turnRemovedDelta)

        assertEquals(GitEditOrigin.USER_PREEXISTING, byPath["user_only.kt"]?.origin)
        assertEquals(0, byPath["user_only.kt"]?.turnAddedDelta)
        assertEquals(0, byPath["user_only.kt"]?.turnRemovedDelta)

        // Ordering puts AGENT_TURN first, then MIXED, then USER_PREEXISTING
        assertEquals(listOf("agent_new.kt", "shared.kt", "user_only.kt"), classified.map { it.file.path })
    }

    @Test
    fun unifiedDiffParserExtractsLineNumbersAndCommitDraftRespectsStyle() {
        val raw =
            """
            diff --git a/app/Demo.kt b/app/Demo.kt
            index 111..222 100644
            --- a/app/Demo.kt
            +++ b/app/Demo.kt
            @@ -10,3 +10,4 @@ fun demo()
             val keep = 1
            -val old = 2
            +val updated = 3
            +val added = 4
            """.trimIndent()
        val sections = parseGitUnifiedDiff(raw)
        assertEquals(1, sections.size)
        val section = sections.single()
        assertEquals("app/Demo.kt", section.displayPath)
        assertEquals(2, section.addedCount)
        assertEquals(1, section.removedCount)
        assertFalse(section.isBinary)
        val addedLines = section.lines.filter { it.type == GitUnifiedLineType.ADDED }
        assertEquals(listOf(11, 12), addedLines.map { it.newLineNumber })
        val removedLines = section.lines.filter { it.type == GitUnifiedLineType.REMOVED }
        assertEquals(listOf(11), removedLines.map { it.oldLineNumber })

        val draft =
            generateDraftCommitMessage(
                GitCommitContext(diff = raw, recent = "feat: previous change\nfix: another"),
                listOf(GitReviewFile("app/Demo.kt", 2, 1, "M", false)),
            )
        assertEquals("chore: update Demo.kt", draft)
    }

    @Test
    fun partiallyStagedFilesHaveUniqueKeysAndWriteGuardAbortsBeforeNetwork() =
        runTest {
            val stagedRow = GitReviewFile("src/App.kt", added = 2, removed = 0, status = "M", staged = true)
            val unstagedRow = GitReviewFile("src/App.kt", added = 3, removed = 1, status = "M", staged = false)
            assertTrue(gitReviewRowKey(GitReviewScope.UNCOMMITTED, stagedRow) != gitReviewRowKey(GitReviewScope.UNCOMMITTED, unstagedRow))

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
                val blockedGuard = NativeWriteGuard { throw ApiException("auth changed", 401) }
                val guardedClient = GitClient(origin, http, writeGuard = blockedGuard)
                try {
                    var aborted = false
                    try {
                        guardedClient.commit("/repo", "feat: guarded")
                    } catch (e: ApiException) {
                        aborted = e.httpCode == 401
                    }
                    assertTrue(aborted)
                    assertEquals(0, server.requestCount)

                    // Error messages redact host paths and secrets
                    server.enqueue(
                        MockResponse()
                            .setResponseCode(400)
                            .setBody("""{"detail":"failed at /home/alice/secret/repo with Bearer secret_token_1234567890"}"""),
                    )
                    val openClient = GitClient(origin, http)
                    var sanitizedMsg = ""
                    try {
                        openClient.push("/repo")
                    } catch (e: GitOperationException) {
                        sanitizedMsg = e.message.orEmpty()
                    }
                    assertFalse(sanitizedMsg.contains("/home/alice"))
                    assertFalse(sanitizedMsg.contains("secret_token_1234567890"))
                } finally {
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun writeMutationRequiresExplicitOkTrueAndReadGuardAbortsBeforeNetwork() =
        runTest {
            withGitServer { server, client ->
                server.enqueue(MockResponse().setBody("""{"ok":false}"""))
                server.enqueue(MockResponse().setBody("""{}"""))
                assertFalse(client.stage("/repo", "a.kt"))
                assertFalse(client.revert("/repo", "a.kt"))
                assertEquals(2, server.requestCount)
            }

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
                val blockedReadGuard = NativeWriteGuard { throw ApiException("revoked", 401) }
                val guardedClient = GitClient(origin, http, readGuard = blockedReadGuard)
                try {
                    var blocked = false
                    try {
                        guardedClient.getStatus("/repo")
                    } catch (e: ApiException) {
                        blocked = e.httpCode == 401
                    }
                    assertTrue(blocked)
                    assertEquals(0, server.requestCount)
                } finally {
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun turnSnapshotAndClassifierPreservePartiallyStagedFilesAndAvoidFalseAttribution() =
        runTest {
            withGitServer { server, client ->
                server.enqueue(MockResponse().setBody("""{"sha":"base111"}"""))
                server.enqueue(
                    MockResponse().setBody(
                        """{"files":[
                        {"path":"src/App.kt","added":2,"removed":0,"status":"M","staged":true},
                        {"path":"src/App.kt","added":3,"removed":1,"status":"M","staged":false}
                    ],"base":null}""",
                    ),
                )
                val snapshot =
                    client.captureTurnSnapshot(
                        path = "C:\\repos\\demo\\",
                        nowMs = 2000L,
                        ownerKey = "owner-a",
                        sessionKey = "sess-1",
                        turnStartedAt = 1500L,
                    )
                assertEquals("base111", snapshot.baseSha)
                assertEquals("C:/repos/demo", snapshot.repoPath)
                assertEquals("owner-a", snapshot.ownerKey)
                assertEquals(2, snapshot.preTurnEntries.size)

                val post =
                    listOf(
                        GitReviewFile("src/App.kt", added = 2, removed = 0, status = "M", staged = true),
                        GitReviewFile("src/App.kt", added = 8, removed = 1, status = "M", staged = false),
                    )
                val classified = classifyLastTurnChanges(snapshot, postUncommitted = post)
                assertEquals(2, classified.size)
                val staged = classified.single { it.file.staged }
                val unstaged = classified.single { !it.file.staged }
                assertEquals(GitEditOrigin.USER_PREEXISTING, staged.origin)
                assertEquals(GitEditOrigin.MIXED_USER_AND_AGENT, unstaged.origin)
                assertEquals(5, unstaged.turnAddedDelta)

                val withoutBaseline = classifyLastTurnChanges(preTurn = null, postUncommitted = post)
                assertEquals(2, withoutBaseline.size)
                assertTrue(withoutBaseline.all { it.origin == GitEditOrigin.USER_PREEXISTING })
                assertTrue(withoutBaseline.all { it.turnAddedDelta == 0 && it.turnRemovedDelta == 0 })

                val keyA = gitReviewRowKey(GitReviewScope.UNCOMMITTED, post[0], repoPath = "/repos/a", revision = "r1")
                val keyB = gitReviewRowKey(GitReviewScope.UNCOMMITTED, post[0], repoPath = "/repos/b", revision = "r1")
                assertTrue(keyA != keyB)
                assertEquals("demo", gitRepoDisplayLabel("C:\\repos\\demo\\"))
            }
        }

    @Test
    fun serviceScopeIsolatesPerRepo403AndTransportClassifiesPreConnectWriteFailures() =
        runTest {
            val loopback = InetAddress.getLoopbackAddress()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            val services = ServiceAvailability(loopback = true)
            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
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
                val client = GitClient(origin, http)
                try {
                    server.enqueue(MockResponse().setResponseCode(403).setBody("""{"detail":"forbidden"}"""))
                    server.enqueue(
                        MockResponse().setBody(
                            """{"branch":"main","defaultBranch":"main","detached":false,"ahead":0,"behind":0,
                            "staged":0,"unstaged":0,"untracked":0,"conflicted":0,"changed":0,"added":0,"removed":0,"files":[]}""",
                        ),
                    )
                    var got403 = false
                    try {
                        client.getStatus("/repos/forbidden")
                    } catch (e: GitOperationException) {
                        got403 = e.httpCode == 403
                    }
                    assertTrue(got403)
                    assertFalse(
                        services.mayRead(services.rest("/api/git/status", "GET", null, ServiceScope.of("/repos/forbidden")), manual = true),
                    )
                    assertTrue(
                        services.mayRead(services.rest("/api/git/status", "GET", null, ServiceScope.of("/repos/allowed")), manual = true),
                    )
                    assertEquals("main", client.getStatus("/repos/allowed")?.branch)
                } finally {
                    services.retire()
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }

            val connectErr = classifyGitTransportFailure(ConnectException("refused"), isWrite = true)
            assertFalse(connectErr.maybeAccepted)
            val sslErr = classifyGitTransportFailure(SSLException("handshake"), isWrite = true)
            assertFalse(sslErr.maybeAccepted)
            val midFlightErr = classifyGitTransportFailure(EOFException("broken pipe"), isWrite = true)
            assertTrue(midFlightErr.maybeAccepted)
            val authChanged = classifyGitTransportFailure(java.io.IOException("登录状态已更改"), isWrite = true)
            assertEquals(401, authChanged.httpCode)
            assertFalse(authChanged.maybeAccepted)
        }

    @Test
    fun unifiedDiffParserPreservesPureRenamesAndMarksTruncationExplicitly() {
        val pureRename =
            """
            diff --git a/old/Name.kt b/new/Name.kt
            similarity index 100%
            rename from old/Name.kt
            rename to new/Name.kt
            """.trimIndent()
        val renameSections = parseGitUnifiedDiff(pureRename)
        assertEquals(1, renameSections.size)
        val renameLines = renameSections.single().lines.map { it.text }
        assertTrue(renameLines.any { it == "rename from old/Name.kt" })
        assertTrue(renameLines.any { it == "rename to new/Name.kt" })
        assertFalse(renameSections.single().truncated)

        val longDiff =
            buildString {
                appendLine("diff --git a/Big.kt b/Big.kt")
                appendLine("@@ -1,1 +1,20 @@")
                repeat(20) { i -> appendLine("+line $i") }
            }
        val truncatedSections = parseGitUnifiedDiff(longDiff, maxLines = 5)
        assertEquals(1, truncatedSections.size)
        assertTrue(truncatedSections.single().truncated)
        assertTrue(
            truncatedSections
                .single()
                .lines
                .last()
                .text
                .contains("截断"),
        )
    }

    @Test
    fun write2xxMalformedInvalidUtf8AndOversizedBodiesMarkMaybeAcceptedTrue() =
        runTest {
            withGitServer { server, client ->
                // 1. Write 200 with malformed JSON -> maybeAccepted=true, single POST.
                server.enqueue(MockResponse().setResponseCode(200).setBody("{not-json"))
                val malformedErr = runCatching { client.commit("/repo", "feat: demo") }.exceptionOrNull() as? ApiException
                assertNotNull(malformedErr)
                assertEquals(502, malformedErr!!.httpCode)
                assertTrue(malformedErr.maybeAccepted)
                val req1 = server.takeRequest(5, TimeUnit.SECONDS)
                assertEquals("POST", req1?.method)
                assertEquals("/api/git/review/commit", req1?.path)

                // 2. Write 200 with invalid UTF-8 -> maybeAccepted=true, single POST.
                server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))))
                val utf8Err = runCatching { client.commit("/repo", "feat: demo") }.exceptionOrNull() as? ApiException
                assertNotNull(utf8Err)
                assertEquals(502, utf8Err!!.httpCode)
                assertTrue(utf8Err.maybeAccepted)
                val req2 = server.takeRequest(5, TimeUnit.SECONDS)
                assertEquals("POST", req2?.method)
                assertEquals("/api/git/review/commit", req2?.path)

                // 3. Write 200 with oversized body (> 4 MiB) -> retryable=false, maybeAccepted=true, single POST.
                val oversized = Buffer().write(ByteArray(4 * 1024 * 1024 + 1) { 'x'.code.toByte() })
                server.enqueue(MockResponse().setResponseCode(200).setBody(oversized))
                val oversizedErr = runCatching { client.commit("/repo", "feat: demo") }.exceptionOrNull() as? ApiException
                assertNotNull(oversizedErr)
                assertEquals(503, oversizedErr!!.httpCode)
                assertFalse(oversizedErr.retryable)
                assertTrue(oversizedErr.maybeAccepted)
                val req3 = server.takeRequest(5, TimeUnit.SECONDS)
                assertEquals("POST", req3?.method)
                assertEquals("/api/git/review/commit", req3?.path)

                // 4. Read 200 with malformed JSON keeps maybeAccepted=false.
                server.enqueue(MockResponse().setResponseCode(200).setBody("{not-json"))
                val readErr = runCatching { client.getStatus("/repo") }.exceptionOrNull() as? ApiException
                assertNotNull(readErr)
                assertFalse(readErr!!.maybeAccepted)
                val req4 = server.takeRequest(5, TimeUnit.SECONDS)
                assertEquals("GET", req4?.method)
                assertTrue(req4?.path?.startsWith("/api/git/status?") == true)
                assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
            }
        }

    @Test
    fun commitAndStatusReadsRespectRetryAfterCooldownWithScopedTarget() =
        runTest {
            val loopback = InetAddress.getLoopbackAddress()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            val nowMs = AtomicLong(1_000L)
            val services = ServiceAvailability(loopback = true, elapsed = nowMs::get)
            val statusJson =
                """{"branch":"main","defaultBranch":"main","detached":false,"ahead":0,"behind":0,
                "staged":0,"unstaged":0,"untracked":0,"conflicted":0,"changed":0,"added":0,"removed":0,"files":[]}"""
            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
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
                val client = GitClient(origin, http, services = services)
                try {
                    server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "60"))
                    server.enqueue(MockResponse().setBody(statusJson))
                    server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "60"))
                    server.enqueue(MockResponse().setBody(statusJson))
                    server.enqueue(MockResponse().setBody("""{"available":true,"authenticated":true}"""))

                    // First scoped status read triggers 429 + Retry-After: 60.
                    val errA1 = runCatching { client.getStatus("/repo-a") }.exceptionOrNull() as? GitOperationException
                    assertEquals(429, errA1?.httpCode)
                    // Second read on the same repo fails closed locally without a second HTTP request.
                    val errA2 = runCatching { client.getStatus("/repo-a") }.exceptionOrNull()
                    assertTrue(errA2 is ServiceReadDeferred)
                    // Sibling repo remains unblocked.
                    assertEquals("main", client.getStatus("/repo-b")?.branch)
                    // Unscoped gh-auth read tracks its own Retry-After cooldown.
                    val ghErr1 = runCatching { client.getGhAuthStatus(refresh = true) }.exceptionOrNull() as? GitOperationException
                    assertEquals(503, ghErr1?.httpCode)
                    val ghErr2 = runCatching { client.getGhAuthStatus(refresh = true) }.exceptionOrNull()
                    assertTrue(ghErr2 is ServiceReadDeferred)
                    assertEquals(3, server.requestCount)

                    // Advancing past Retry-After allows both routes again.
                    nowMs.addAndGet(60_000L)
                    assertEquals("main", client.getStatus("/repo-a")?.branch)
                    assertTrue(client.getGhAuthStatus(refresh = true).authenticated)
                    assertEquals(5, server.requestCount)
                } finally {
                    services.retire()
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun buildGitErrorClassifiesWriteUncertaintyAndNormalizesDateAdjustedRetryAfter() =
        runTest {
            withGitServer { server, client ->
                for (code in listOf(408, 500, 502, 503, 504)) {
                    server.enqueue(MockResponse().setResponseCode(code).setBody("""{"detail":"err"}"""))
                    val err = runCatching { client.push("/repo") }.exceptionOrNull() as? GitOperationException
                    assertNotNull(err)
                    assertEquals(code, err?.httpCode)
                    assertFalse(err!!.retryable)
                    assertTrue(err.maybeAccepted)
                }

                // Read 503 with HTTP-date Retry-After adjusted against server Date header.
                server.enqueue(
                    MockResponse()
                        .setResponseCode(503)
                        .setHeader("Date", "Wed, 21 Oct 2026 07:28:00 GMT")
                        .setHeader("Retry-After", "Wed, 21 Oct 2026 07:28:45 GMT")
                        .setBody("""{"detail":"busy"}"""),
                )
                val readErr = runCatching { client.getStatus("/repo") }.exceptionOrNull() as? GitOperationException
                assertNotNull(readErr)
                assertTrue(readErr!!.retryable)
                assertFalse(readErr.maybeAccepted)
                assertEquals("45", readErr.retryAfterHeader)
            }
        }

    @Test
    fun gitTurnBaselineStoreEnforcesMonotonicityAliasesIsolationLruAndClearScopes() {
        val store = GitTurnBaselineStore()
        val ownerA =
            TaskOwner(
                server = "https://hermes.example",
                account = "acct-a",
                login = 1,
                authentication = 10L,
                profile = "dev",
                grant = 5L,
                profileEpoch = 0L to 0L,
            )
        val ownerAKey = gitTurnOwnerKey(ownerA)
        assertEquals(
            taskKey(
                ownerA.server,
                ownerA.account,
                ownerA.login.toString(),
                ownerA.authentication.toString(),
                ownerA.profile,
                ownerA.grant.toString(),
            ),
            ownerAKey,
        )
        val ownerBKey = gitTurnOwnerKey(ownerA.copy(profile = "ops"))
        val ownerCKey = gitTurnOwnerKey(ownerA.copy(account = "acct-b"))
        val ownerDKey = gitTurnOwnerKey(ownerA.copy(login = 2))
        val ownerEKey = gitTurnOwnerKey(ownerA.copy(authentication = 11L))
        val ownerFKey = gitTurnOwnerKey(ownerA.copy(grant = 6L))
        assertEquals(6, setOf(ownerAKey, ownerBKey, ownerCKey, ownerDKey, ownerEKey, ownerFKey).size)

        fun snap(
            repo: String,
            sha: String,
            capturedAtMs: Long,
            turnStartedAt: Long? = capturedAtMs,
            ownerKey: String = ownerAKey,
        ) = GitTurnSnapshot(
            baseSha = sha,
            capturedAtMs = capturedAtMs,
            preTurnFiles = emptyMap(),
            repoPath = repo,
            ownerKey = ownerKey,
            turnStartedAt = turnStartedAt,
        )

        // Invalid keys and conflicting owner snapshots are ignored.
        store.record("", "s1", null, snap("/repo", "bad0", 1_000L), profile = "dev")
        store.record(ownerAKey, "", null, snap("/repo", "bad1", 1_000L), profile = "dev")
        store.record(ownerAKey, "s1", null, snap("/", "bad2", 1_000L), profile = "dev")
        store.record(ownerAKey, "s1", null, snap("C:\\", "bad3", 1_000L), profile = "dev")
        store.record(ownerAKey, "s1", null, snap("/repo/../other", "bad4", 1_000L), profile = "dev")
        store.record(ownerAKey, "s1", null, snap("relative/repo", "bad-rel", 1_000L), profile = "dev")
        store.record(ownerAKey, "s1", null, snap("./repo", "bad-dot", 1_000L), profile = "dev")
        store.record(ownerAKey, "s1", null, snap("/repo", "bad5", 1_000L, ownerKey = ownerBKey), profile = "dev")
        assertNull(store.latestFor(ownerAKey, "s1", null, "/repo"))
        assertNull(store.latestFor(ownerAKey, "s1", null, "relative/repo"))

        // Monotonic guard: newer turn wins over older turn (even with later wall-clock capture)
        // and older capture at same turn timestamp cannot overwrite newer capture.
        store.record(ownerAKey, "s1", null, snap("C:\\repos\\demo\\", "sha-new", 2_400L, turnStartedAt = 2_000L), profile = "dev")
        store.record(ownerAKey, "s1", "sid-old", snap("C:/repos/demo", "sha-old", 3_900L, turnStartedAt = 1_500L), profile = "dev")
        store.record(ownerAKey, "s1", null, snap("C:/repos/demo", "sha-stale-cap", 2_300L, turnStartedAt = 2_000L), profile = "dev")
        assertEquals("sha-new", store.latestFor(ownerAKey, "s1", null, "C:/repos/demo")?.baseSha)
        assertNull(store.latestFor(ownerAKey, "s-other", "sid-old", "C:/repos/demo"))

        // bindSessionId attaches alias strictly to matching (ownerKey, sessionKey).
        store.bindSessionId(ownerAKey, "s1", "sid-1")
        assertEquals("sha-new", store.latestFor(ownerAKey, "s-reopened", "sid-1", "C:\\repos\\demo\\")?.baseSha)

        // Strict isolation across owner, profile, session, and repo.
        assertNull(store.latestFor(ownerBKey, "s1", "sid-1", "C:/repos/demo"))
        assertNull(store.latestFor(ownerCKey, "s1", "sid-1", "C:/repos/demo"))
        assertNull(store.latestFor(ownerAKey, "s2", "sid-2", "C:/repos/demo"))
        assertNull(store.latestFor(ownerAKey, "s1", "sid-1", "C:/repos/demo2"))

        // Newer turn on same (ownerKey, sessionKey, repo) keeps existing sessionId alias.
        store.record(ownerAKey, "s1", null, snap("C:/repos/demo", "sha-newer", 3_400L, turnStartedAt = 3_000L), profile = "dev")
        assertEquals("sha-newer", store.latestFor(ownerAKey, "s-reopened", "sid-1", "C:/repos/demo")?.baseSha)

        // Clear scopes, including clearForSessionIds (profile-scoped) and retainProfiles.
        store.record(ownerAKey, "s-keep", null, snap("/repos/a", "keep-a", 1_000L), profile = "dev")
        store.record(ownerBKey, "s-ops", "shared-sid", snap("/repos/a", "ops-a", 1_000L), profile = "ops")
        store.record(ownerAKey, "s-dev-sid", "shared-sid", snap("/repos/a", "dev-a", 1_000L), profile = "dev")
        store.clearForSessionIds(setOf("shared-sid"), profile = "ops")
        assertNull(store.latestFor(ownerBKey, "s-ops", "shared-sid", "/repos/a"))
        assertEquals("dev-a", store.latestFor(ownerAKey, "s-dev-sid", "shared-sid", "/repos/a")?.baseSha)
        store.clearForSessionIds(setOf("shared-sid"), profile = "dev")
        assertNull(store.latestFor(ownerAKey, "s-dev-sid", "shared-sid", "/repos/a"))
        store.clearForSessionKeys(setOf("s1"))
        assertNull(store.latestFor(ownerAKey, "s1", "sid-1", "C:/repos/demo"))
        assertEquals("keep-a", store.latestFor(ownerAKey, "s-keep", null, "/repos/a")?.baseSha)
        store.clearForOwner(ownerBKey)
        assertNull(store.latestFor(ownerBKey, "s-ops", null, "/repos/a"))
        store.record(ownerBKey, "s-ops2", null, snap("/repos/a", "ops-a2", 1_000L), profile = "ops")
        store.record(ownerAKey, "s-no-profile", null, snap("/repos/a", "no-prof", 1_000L), profile = null)
        store.retainProfiles(setOf("dev"))
        assertNull(store.latestFor(ownerBKey, "s-ops2", null, "/repos/a"))
        assertNull(store.latestFor(ownerAKey, "s-no-profile", null, "/repos/a"))
        assertEquals("keep-a", store.latestFor(ownerAKey, "s-keep", null, "/repos/a")?.baseSha)
        store.clearForProfile("dev")
        assertNull(store.latestFor(ownerAKey, "s-keep", null, "/repos/a"))
        store.record(ownerAKey, "s-clear-all", null, snap("/repos/a", "all-a", 1_000L), profile = "dev")
        store.clearAll()
        assertNull(store.latestFor(ownerAKey, "s-clear-all", null, "/repos/a"))

        // LRU eviction at 32 entries: touching s0 promotes it so s1 is evicted on entry #32.
        repeat(MAX_GIT_TURN_BASELINE_ENTRIES) { idx ->
            store.record(ownerAKey, "s-$idx", null, snap("/repos/lru", "sha-$idx", idx.toLong() + 1L), profile = "dev")
        }
        assertEquals("sha-0", store.latestFor(ownerAKey, "s-0", null, "/repos/lru")?.baseSha)
        store.record(ownerAKey, "s-32", null, snap("/repos/lru", "sha-32", 100L), profile = "dev")
        assertEquals("sha-0", store.latestFor(ownerAKey, "s-0", null, "/repos/lru")?.baseSha)
        assertNull(store.latestFor(ownerAKey, "s-1", null, "/repos/lru"))
        assertEquals("sha-32", store.latestFor(ownerAKey, "s-32", null, "/repos/lru")?.baseSha)
    }

    @Test
    fun resolveAgentTouchedRepoRelativePathsFiltersPrefixTraversalAndTimestamps() {
        val capturedAtMs = 10_000L
        val unixTouched =
            resolveAgentTouchedRepoRelativePaths(
                repoPath = "/repo/",
                artifactPaths =
                    listOf(
                        "/repo/src/Agent.kt" to 10_500L,
                        "/repo/./docs/Note.md" to 9_000L, // exact -1_000ms boundary accepted
                        "/repo/old/Stale.kt" to 8_999L, // older than -1_000ms rejected
                        "/repo2/Sibling.kt" to 10_500L, // sibling prefix rejected
                        "/repo/src/../escape.kt" to 10_500L, // parent traversal rejected
                        "/repo/dir/" to 10_500L, // directory rejected
                        "/repo/" to 10_500L,
                    ),
                capturedAtMs = capturedAtMs,
            )
        assertEquals(setOf("src/Agent.kt", "docs/Note.md"), unixTouched)

        val windowsTouched =
            resolveAgentTouchedRepoRelativePaths(
                repoPath = "C:\\Repos\\Demo\\",
                artifactPaths =
                    listOf(
                        "C:\\repos\\demo\\app\\Main.kt" to 10_100L,
                        "c:/REPOS/DEMO/README.md" to 9_500L,
                        "D:\\repos\\demo\\WrongDrive.kt" to 10_100L,
                        "C:\\repos\\demo2\\Sibling.kt" to 10_100L,
                        "C:\\repos\\demo\\..\\secret.txt" to 10_100L,
                    ),
                capturedAtMs = capturedAtMs,
            )
        assertEquals(setOf("app/Main.kt", "README.md"), windowsTouched)

        assertTrue(resolveAgentTouchedRepoRelativePaths("/", listOf("/a.kt" to 10_000L), 10_000L).isEmpty())
        assertTrue(resolveAgentTouchedRepoRelativePaths("C:\\", listOf("C:\\a.kt" to 10_000L), 10_000L).isEmpty())
        assertTrue(resolveAgentTouchedRepoRelativePaths("relative/repo", listOf("relative/repo/a.kt" to 10_000L), 10_000L).isEmpty())
        assertEquals(
            setOf("a.kt"),
            resolveAgentTouchedRepoRelativePaths("/repo", listOf("/repo/a.kt" to Long.MIN_VALUE), Long.MIN_VALUE),
        )
    }

    @Test
    fun resolveSessionGitTurnBaselineEnforcesSessionRevocationAndProfileGates() {
        val owner =
            TaskOwner(
                server = "https://hermes.example",
                account = "acct-1",
                login = 1,
                authentication = 7L,
                profile = "dev",
                grant = 3L,
                profileEpoch = 0L to 0L,
            )
        val ownerKey = gitTurnOwnerKey(owner)
        val repo = "/repos/demo"
        val store = GitTurnBaselineStore()
        store.record(
            ownerKey = ownerKey,
            sessionKey = "session-1",
            sessionId = "sid-1",
            snapshot =
                GitTurnSnapshot(
                    baseSha = "base-1",
                    capturedAtMs = 5_000L,
                    preTurnFiles = emptyMap(),
                    repoPath = repo,
                    ownerKey = ownerKey,
                    sessionKey = "session-1",
                    turnStartedAt = 4_900L,
                ),
            profile = "dev",
        )

        fun resolve(
            sessionProfile: String? = "dev",
            previewUnavailable: Boolean = false,
            placeholderSid: Boolean = false,
            storedSid: String? = "sid-1",
            runtimeSid: String? = "sid-1",
            retainedIds: Set<String> = setOf("sid-1"),
        ) = resolveSessionGitTurnBaseline(
            owner = owner,
            ownerKey = ownerKey,
            sessionProfile = sessionProfile,
            sessionPreviewUnavailable = previewUnavailable,
            sessionPlaceholderSid = placeholderSid,
            sessionKey = "session-1",
            storedSessionId = storedSid,
            runtimeSessionId = runtimeSid,
            baselines = store,
            repoPath = repo,
            isSessionRetained = { it in retainedIds },
            collectArtifactPaths = { listOf("$repo/src/A.kt" to 5_100L) },
        )

        assertNull(resolve(sessionProfile = "ops"))
        assertNull(resolve(previewUnavailable = true))
        assertNull(resolve(retainedIds = emptySet()))
        assertNull(resolve(storedSid = "sid-1", runtimeSid = "sid-hidden", retainedIds = setOf("sid-1")))

        val allowed = resolve()
        assertNotNull(allowed)
        assertEquals("base-1", allowed!!.snapshot?.baseSha)
        assertEquals(setOf("src/A.kt"), allowed.agentTouchedPaths)

        val placeholder = resolve(placeholderSid = true, retainedIds = emptySet())
        assertNotNull(placeholder)
        assertTrue(placeholder!!.agentTouchedPaths.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun gitReviewControllerUsesBaselineStoreForClientBaselineAndFallsBackWhenMissing() =
        runTest {
            val owner =
                TaskOwner(
                    server = "https://hermes.example",
                    account = "acct-1",
                    login = 1,
                    authentication = 7L,
                    profile = "dev",
                    grant = 3L,
                    profileEpoch = 0L to 0L,
                )
            val expectedOwnerKey = gitTurnOwnerKey(owner)
            val repo = "/repos/demo"
            val store = GitTurnBaselineStore()
            val preTurn =
                GitTurnSnapshot(
                    baseSha = "base-sha",
                    capturedAtMs = 5_000L,
                    preTurnFiles =
                        mapOf(
                            "user_only.kt" to GitTurnFileBaseline("user_only.kt", added = 3, removed = 0, status = "M", staged = false),
                            "mixed.kt" to GitTurnFileBaseline("mixed.kt", added = 2, removed = 0, status = "M", staged = false),
                        ),
                    repoPath = repo,
                    ownerKey = expectedOwnerKey,
                    sessionKey = "session-1",
                    turnStartedAt = 5_000L,
                    preTurnEntries =
                        mapOf(
                            gitTurnBaselineKey("user_only.kt", false) to
                                GitTurnFileBaseline("user_only.kt", added = 3, removed = 0, status = "M", staged = false),
                            gitTurnBaselineKey("mixed.kt", false) to
                                GitTurnFileBaseline("mixed.kt", added = 2, removed = 0, status = "M", staged = false),
                        ),
                )
            store.record(expectedOwnerKey, "session-1", "sid-1", preTurn, profile = "dev")

            val postFiles =
                listOf(
                    GitReviewFile("user_only.kt", added = 3, removed = 0, status = "M", staged = false),
                    GitReviewFile("mixed.kt", added = 2, removed = 0, status = "M", staged = false),
                    GitReviewFile("agent_new.kt", added = 12, removed = 0, status = "?", staged = false),
                )
            var serverLastTurn = GitReviewFileList(files = emptyList(), base = null)
            val gateway =
                object : GitReviewGateway {
                    override suspend fun getDefaultWorkspace(profile: String?) = GitWorkspaceDefault(repo, "main")

                    override suspend fun discoverGitRoot(
                        path: String,
                        profile: String?,
                    ) = repo

                    override suspend fun getStatus(path: String) =
                        GitRepoStatus("main", "main", false, 0, 0, 0, 2, 1, 0, 3, 17, 0, emptyList())

                    override suspend fun revParse(
                        path: String,
                        ref: String?,
                    ) = "head-sha"

                    override suspend fun listReviewFiles(
                        path: String,
                        scope: GitReviewScope,
                        base: String?,
                    ) = when (scope) {
                        GitReviewScope.LAST_TURN -> serverLastTurn
                        else -> GitReviewFileList(files = postFiles, base = null)
                    }

                    override suspend fun getReviewDiff(
                        path: String,
                        file: String,
                        scope: GitReviewScope,
                        base: String?,
                        staged: Boolean,
                    ) = ""

                    override suspend fun getCommitContext(path: String) = GitCommitContext("", "")

                    override suspend fun listBranches(path: String) = emptyList<GitBranchInfo>()

                    override suspend fun listBaseBranches(path: String) = emptyList<GitBaseBranchInfo>()

                    override suspend fun listWorktrees(path: String) = emptyList<GitWorktreeEntry>()

                    override suspend fun getShipInfo(path: String) = GitShipInfo(false, null)

                    override suspend fun getGhAuthStatus(refresh: Boolean) = GitGhAuthStatus(false, false)

                    override suspend fun listPrs(
                        path: String,
                        branches: List<String>,
                        numbers: List<Int>,
                    ) = GitPrListResult(false, emptyList())

                    override suspend fun stage(
                        path: String,
                        file: String?,
                    ) = false

                    override suspend fun unstage(
                        path: String,
                        file: String?,
                    ) = false

                    override suspend fun revert(
                        path: String,
                        file: String?,
                    ) = false

                    override suspend fun commit(
                        path: String,
                        message: String,
                        push: Boolean,
                    ) = false

                    override suspend fun push(path: String) = false

                    override suspend fun createPr(path: String) = GitCreatedPr("")

                    override suspend fun switchBranch(
                        path: String,
                        branch: String,
                    ) = branch

                    override suspend fun addWorktree(
                        path: String,
                        name: String?,
                        branch: String?,
                        base: String?,
                        existingBranch: String?,
                        ignoreDiskSpace: Boolean,
                    ): GitWorktreeAddResult = GitWorktreeAddResult.Created(path, branch ?: "wt", path)

                    override suspend fun removeWorktree(
                        path: String,
                        worktreePath: String,
                        force: Boolean,
                    ) = worktreePath
                }

            val access =
                object : GitReviewAccess {
                    override val serverLabel = "srv"
                    override val profile = "dev"
                    override val profileLabel = "Dev"
                    override val ownerKey = expectedOwnerKey

                    override fun isAuthorized() = true

                    override fun onUnauthorized() = Unit
                }

            val matchedController =
                GitReviewController(
                    gateway = gateway,
                    access = access,
                    scope = this,
                    baselineProvider = { repoPath ->
                        val snap = store.latestFor(expectedOwnerKey, "session-1", "sid-1", repoPath)
                        if (snap == null) {
                            null
                        } else {
                            val touched =
                                resolveAgentTouchedRepoRelativePaths(
                                    repoPath = repoPath,
                                    artifactPaths = listOf("$repoPath/mixed.kt" to 5_100L),
                                    capturedAtMs = snap.capturedAtMs,
                                )
                            GitTurnBaselineInput(snapshot = snap, agentTouchedPaths = touched)
                        }
                    },
                )
            matchedController.initialLoad(repo)
            advanceUntilIdle()
            matchedController.selectScope(GitReviewScope.LAST_TURN)
            advanceUntilIdle()
            assertEquals(GitLastTurnState.CLIENT_BASELINE, matchedController.state.lastTurnState)
            val byPath = matchedController.state.lastTurnClassified.associateBy { it.file.path }
            assertEquals(GitEditOrigin.AGENT_TURN, byPath["agent_new.kt"]?.origin)
            assertEquals(GitEditOrigin.MIXED_USER_AND_AGENT, byPath["mixed.kt"]?.origin)
            assertEquals(GitEditOrigin.USER_PREEXISTING, byPath["user_only.kt"]?.origin)

            // Cross-session lookup returns null -> UNAVAILABLE when server has no baseline.
            val missingController =
                GitReviewController(
                    gateway = gateway,
                    access = access,
                    scope = this,
                    baselineProvider = { repoPath ->
                        store
                            .latestFor(expectedOwnerKey, "other-session", "other-sid", repoPath)
                            ?.let { GitTurnBaselineInput(snapshot = it) }
                    },
                )
            missingController.initialLoad(repo)
            advanceUntilIdle()
            missingController.selectScope(GitReviewScope.LAST_TURN)
            advanceUntilIdle()
            assertEquals(GitLastTurnState.UNAVAILABLE, missingController.state.lastTurnState)

            // When server returns a baseline commit, missing client baseline falls back to SERVER_BASELINE.
            serverLastTurn = GitReviewFileList(files = postFiles.take(1), base = "srv123456")
            missingController.refresh(manual = true)
            advanceUntilIdle()
            assertEquals(GitLastTurnState.SERVER_BASELINE, missingController.state.lastTurnState)
        }
}
