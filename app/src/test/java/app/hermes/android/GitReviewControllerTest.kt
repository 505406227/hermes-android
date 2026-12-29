package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class GitReviewControllerTest {
    private class FakeAccess(
        override val serverLabel: String = "远端主机",
        override val profile: String = "dev",
        override val profileLabel: String = "开发伙伴",
        override val ownerKey: String = "owner-1",
    ) : GitReviewAccess {
        var authorized: Boolean = true
        var readBlock: String? = null
        var writeBlock: String? = null
        var routeEpoch: Long = 1L
        var unauthorizedCount: Int = 0

        override fun isAuthorized(): Boolean = authorized

        override fun currentRouteEpoch(): Long = routeEpoch

        override fun readBlockMessage(
            manual: Boolean,
            repoPath: String?,
        ): String? = if (!authorized) GIT_REVOKED_MESSAGE else readBlock

        override fun writeBlockMessage(repoPath: String?): String? = if (!authorized) GIT_REVOKED_MESSAGE else writeBlock

        override fun onUnauthorized() {
            unauthorizedCount++
        }
    }

    private data class RepoFixture(
        val path: String,
        val headSha: String,
        val status: GitRepoStatus?,
        val uncommitted: GitReviewFileList,
        val lastTurn: GitReviewFileList = GitReviewFileList(emptyList(), null),
        val branchFiles: GitReviewFileList = GitReviewFileList(emptyList(), null),
        val diffs: Map<String, String> = emptyMap(),
        val branches: List<GitBranchInfo> = emptyList(),
        val baseBranches: List<GitBaseBranchInfo> = emptyList(),
        val worktrees: List<GitWorktreeEntry> = emptyList(),
        val shipInfo: GitShipInfo = GitShipInfo(ghReady = true, pr = null),
        val prs: GitPrListResult = GitPrListResult(ghReady = true, prs = emptyList()),
    )

    private class FakeGateway(
        var defaultCwd: String = "/repos/a",
        val repos: MutableMap<String, RepoFixture> = LinkedHashMap(),
    ) : GitReviewGateway {
        var ghAuth: Result<GitGhAuthStatus> = Result.success(GitGhAuthStatus(available = true, authenticated = true))
        var discoverRootOverride: (suspend (String, String?) -> String?)? = null
        var statusOverride: (suspend (String) -> GitRepoStatus?)? = null
        var reviewListOverride: (suspend (String, GitReviewScope, String?) -> GitReviewFileList)? = null
        var diffOverride: (suspend (String, String, GitReviewScope, String?, Boolean) -> String)? = null
        var branchesOverride: (suspend (String) -> List<GitBranchInfo>)? = null
        var baseBranchesOverride: (suspend (String) -> List<GitBaseBranchInfo>)? = null
        var shipOverride: (suspend (String) -> GitShipInfo)? = null
        var stageOverride: (suspend (String, String?) -> Boolean)? = null
        var unstageOverride: (suspend (String, String?) -> Boolean)? = null
        var pushOverride: (suspend (String) -> Boolean)? = null
        var revertOverride: (suspend (String, String?) -> Boolean)? = null
        var commitOverride: (suspend (String, String, Boolean) -> Boolean)? = null
        var switchBranchOverride: (suspend (String, String) -> String)? = null
        var createPrOverride: (suspend (String) -> GitCreatedPr)? = null
        var removeWorktreeOverride: (suspend (String, String, Boolean) -> String)? = null

        val revertCalls = mutableListOf<Pair<String, String?>>()
        val commitCalls = mutableListOf<Triple<String, String, Boolean>>()
        val diffCalls = mutableListOf<Triple<String, String, Boolean>>()
        var branchesCalls = 0
        var baseBranchesCalls = 0

        private fun fixture(path: String): RepoFixture = repos[normalizeGitRepoPath(path)] ?: error("missing fixture for $path")

        override suspend fun getDefaultWorkspace(profile: String?): GitWorkspaceDefault =
            GitWorkspaceDefault(cwd = defaultCwd, branch = "main")

        override suspend fun discoverGitRoot(
            path: String,
            profile: String?,
        ): String? = discoverRootOverride?.invoke(path, profile) ?: path

        override suspend fun getStatus(path: String): GitRepoStatus? = statusOverride?.invoke(path) ?: fixture(path).status

        override suspend fun revParse(
            path: String,
            ref: String?,
        ): String? = fixture(path).headSha

        override suspend fun listReviewFiles(
            path: String,
            scope: GitReviewScope,
            base: String?,
        ): GitReviewFileList {
            reviewListOverride?.let { return it(path, scope, base) }
            val f = fixture(path)
            return when (scope) {
                GitReviewScope.UNCOMMITTED -> f.uncommitted
                GitReviewScope.LAST_TURN -> f.lastTurn
                GitReviewScope.BRANCH -> f.branchFiles
            }
        }

        override suspend fun getReviewDiff(
            path: String,
            file: String,
            scope: GitReviewScope,
            base: String?,
            staged: Boolean,
        ): String {
            diffCalls.add(Triple(path, file, staged))
            diffOverride?.let { return it(path, file, scope, base, staged) }
            return fixture(path).diffs[file].orEmpty()
        }

        override suspend fun getCommitContext(path: String): GitCommitContext = GitCommitContext(diff = "+line", recent = "feat: init")

        override suspend fun listBranches(path: String): List<GitBranchInfo> {
            branchesCalls++
            return branchesOverride?.invoke(path) ?: fixture(path).branches
        }

        override suspend fun listBaseBranches(path: String): List<GitBaseBranchInfo> {
            baseBranchesCalls++
            return baseBranchesOverride?.invoke(path) ?: fixture(path).baseBranches
        }

        override suspend fun listWorktrees(path: String): List<GitWorktreeEntry> = fixture(path).worktrees

        override suspend fun getShipInfo(path: String): GitShipInfo = shipOverride?.invoke(path) ?: fixture(path).shipInfo

        override suspend fun getGhAuthStatus(refresh: Boolean): GitGhAuthStatus = ghAuth.getOrThrow()

        override suspend fun listPrs(
            path: String,
            branches: List<String>,
            numbers: List<Int>,
        ): GitPrListResult = fixture(path).prs

        override suspend fun stage(
            path: String,
            file: String?,
        ): Boolean = stageOverride?.invoke(path, file) ?: true

        override suspend fun unstage(
            path: String,
            file: String?,
        ): Boolean = unstageOverride?.invoke(path, file) ?: true

        override suspend fun revert(
            path: String,
            file: String?,
        ): Boolean {
            revertCalls.add(path to file)
            return revertOverride?.invoke(path, file) ?: true
        }

        override suspend fun commit(
            path: String,
            message: String,
            push: Boolean,
        ): Boolean {
            commitCalls.add(Triple(path, message, push))
            return commitOverride?.invoke(path, message, push) ?: true
        }

        override suspend fun push(path: String): Boolean = pushOverride?.invoke(path) ?: true

        override suspend fun createPr(path: String): GitCreatedPr =
            createPrOverride?.invoke(path) ?: GitCreatedPr("https://github.com/o/r/pull/1")

        override suspend fun switchBranch(
            path: String,
            branch: String,
        ): String = switchBranchOverride?.invoke(path, branch) ?: branch

        override suspend fun addWorktree(
            path: String,
            name: String?,
            branch: String?,
            base: String?,
            existingBranch: String?,
            ignoreDiskSpace: Boolean,
        ): GitWorktreeAddResult = GitWorktreeAddResult.Created("$path/.worktrees/wt1", branch ?: "wt1", path)

        override suspend fun removeWorktree(
            path: String,
            worktreePath: String,
            force: Boolean,
        ): String = removeWorktreeOverride?.invoke(path, worktreePath, force) ?: worktreePath
    }

    private fun dirtyStatus(
        branch: String = "main",
        file: String = "README.md",
    ): GitRepoStatus =
        GitRepoStatus(
            branch = branch,
            defaultBranch = "main",
            detached = false,
            ahead = 1,
            behind = 0,
            staged = 0,
            unstaged = 1,
            untracked = 0,
            conflicted = 0,
            changed = 1,
            added = 4,
            removed = 1,
            files = listOf(GitStatusFile(file, staged = false, unstaged = true, untracked = false, conflicted = false)),
        )

    @Test
    fun switchingFromRepoAToRepoBIsolatesSameNamedFileDiffsAndDropsStaleResponses() =
        runTest {
            val sharedFile = GitReviewFile("README.md", added = 4, removed = 1, status = "M", staged = false)
            val slowDiffA = CompletableDeferred<String>()
            val gateway =
                FakeGateway(
                    defaultCwd = "/repos/a",
                    repos =
                        linkedMapOf(
                            "/repos/a" to
                                RepoFixture(
                                    path = "/repos/a",
                                    headSha = "aaaa111",
                                    status = dirtyStatus("feat/a"),
                                    uncommitted = GitReviewFileList(listOf(sharedFile), null),
                                    diffs = mapOf("README.md" to "@@ -1,1 +1,1 @@\n-oldA\n+newFromRepoA\n"),
                                    worktrees =
                                        listOf(
                                            GitWorktreeEntry("/repos/a", "feat/a", isMain = true, detached = false, locked = false),
                                        ),
                                ),
                            "/repos/b" to
                                RepoFixture(
                                    path = "/repos/b",
                                    headSha = "bbbb222",
                                    status = dirtyStatus("feat/b"),
                                    uncommitted = GitReviewFileList(listOf(sharedFile), null),
                                    diffs = mapOf("README.md" to "@@ -1,1 +1,1 @@\n-oldB\n+newFromRepoB\n"),
                                    worktrees =
                                        listOf(
                                            GitWorktreeEntry("/repos/b", "feat/b", isMain = true, detached = false, locked = false),
                                        ),
                                ),
                        ),
                )
            gateway.diffOverride = { path, file, _, _, _ ->
                if (normalizeGitRepoPath(path) == "/repos/a") {
                    slowDiffA.await()
                } else {
                    gateway.repos["/repos/b"]!!.diffs[file].orEmpty()
                }
            }

            val access = FakeAccess()
            val controller = GitReviewController(gateway, access, this)
            controller.initialLoad()
            advanceUntilIdle()
            assertEquals("/repos/a", controller.state.repoPath)
            assertEquals("a", controller.state.repoLabel)

            // Open same-named file and a pending revert confirmation in repo A.
            controller.toggleFileExpanded(sharedFile)
            controller.requestRevertFile(sharedFile)
            val pendingFromA = controller.state.pendingAction
            assertNotNull(pendingFromA)
            assertEquals("/repos/a", pendingFromA!!.target.repoPath)

            // Switch to repo B while repo A diff is still in flight.
            controller.selectRepo("/repos/b")
            advanceUntilIdle()
            assertEquals("/repos/b", controller.state.repoPath)
            assertNull(controller.state.pendingAction)
            assertTrue(controller.state.expandedKeys.isEmpty())
            assertTrue(controller.state.diffCache.isEmpty())

            // Complete repo A's slow diff late; it must be dropped and never contaminate repo B.
            slowDiffA.complete("@@ -1,1 +1,1 @@\n-oldA\n+LEAKED_FROM_A\n")
            advanceUntilIdle()
            assertTrue(
                controller.state.diffCache.values
                    .none { "LEAKED_FROM_A" in it },
            )
            assertTrue(controller.state.diffStates.isEmpty())

            // Attempting to confirm stale pending action from repo A must be rejected with 0 revert calls.
            controller.confirmPendingAction(pendingFromA)
            advanceUntilIdle()
            assertTrue(gateway.revertCalls.isEmpty())
            assertTrue(controller.state.receipt is TaskReceipt.Refused)

            // Expanding README.md in repo B loads only repo B's diff.
            controller.toggleFileExpanded(sharedFile)
            advanceUntilIdle()
            val keyB = gitReviewRowKey(GitReviewScope.UNCOMMITTED, sharedFile, "/repos/b", controller.state.diffRevision)
            val diffB = controller.state.diffStates[diffCacheEntryKey(keyB, sharedFile.staged)] as? GitDiffLoadState.Loaded
            assertNotNull(diffB)
            assertTrue(diffB!!.rawDiff.contains("newFromRepoB"))
            assertFalse(diffB.rawDiff.contains("LEAKED_FROM_A"))
        }

    @Test
    fun partialRefreshFailureNeverMasqueradesAsCleanWorkspaceAndPreservesOtherSections() =
        runTest {
            val gateway =
                FakeGateway(
                    defaultCwd = "/repos/a",
                    repos =
                        linkedMapOf(
                            "/repos/a" to
                                RepoFixture(
                                    path = "/repos/a",
                                    headSha = "aaaa111",
                                    status = dirtyStatus("main"),
                                    uncommitted = GitReviewFileList(emptyList(), null),
                                    branches =
                                        listOf(
                                            GitBranchInfo(
                                                "main",
                                                checkedOut = true,
                                                isDefault = true,
                                                isRemote = false,
                                                worktreePath = "/repos/a",
                                            ),
                                        ),
                                    worktrees =
                                        listOf(
                                            GitWorktreeEntry("/repos/a", "main", isMain = true, detached = false, locked = false),
                                        ),
                                ),
                        ),
                )
            gateway.reviewListOverride = { _, _, _ -> throw GitOperationException("review list timed out", 504) }
            gateway.shipOverride = { throw GitOperationException("ship info unavailable", 503) }
            gateway.ghAuth = Result.failure(GitOperationException("gh probe failed", 503))

            val controller = GitReviewController(gateway, FakeAccess(), this)
            controller.initialLoad()
            advanceUntilIdle()

            assertNotNull(controller.state.status)
            assertEquals(1, controller.state.status!!.changed)
            assertTrue(GitReviewSection.FILES in controller.state.sectionErrors)
            assertTrue(GitReviewSection.SHIP in controller.state.sectionErrors)
            assertTrue(GitReviewSection.GH_AUTH in controller.state.sectionErrors)
            assertEquals(1, controller.state.branches.size)
            assertNotNull(controller.state.error)
        }

    @Test
    fun lastTurnDefaultsToWorkspaceWithoutBaselineNeverFabricatesAttributionAndBlocksWholeRepoRevert() =
        runTest {
            val file = GitReviewFile("src/App.kt", added = 5, removed = 1, status = "M", staged = false)
            val gateway =
                FakeGateway(
                    defaultCwd = "/repos/a",
                    repos =
                        linkedMapOf(
                            "/repos/a" to
                                RepoFixture(
                                    path = "/repos/a",
                                    headSha = "sha1",
                                    status = dirtyStatus("main", "src/App.kt"),
                                    uncommitted = GitReviewFileList(listOf(file), null),
                                    lastTurn = GitReviewFileList(emptyList(), base = null),
                                ),
                        ),
                )
            val controller = GitReviewController(gateway, FakeAccess(), this)
            controller.initialLoad()
            advanceUntilIdle()

            // Without reliable turn baseline, defaults to UNCOMMITTED workspace with clear explanation.
            assertEquals(GitReviewScope.UNCOMMITTED, controller.state.scope)
            assertEquals(GitLastTurnState.UNAVAILABLE, controller.state.lastTurnState)
            assertNotNull(controller.state.lastTurnNotice)
            assertEquals(1, controller.state.reviewFiles.size)

            // Switching to LAST_TURN without baseline never fabricates attribution and refuses RevertAll.
            controller.selectScope(GitReviewScope.LAST_TURN)
            advanceUntilIdle()
            assertEquals(GitReviewScope.LAST_TURN, controller.state.scope)
            assertEquals(GitLastTurnState.UNAVAILABLE, controller.state.lastTurnState)
            assertTrue(controller.state.lastTurnClassified.isEmpty())

            controller.requestRevertAll()
            assertNull(controller.state.pendingAction)
            assertTrue(controller.state.receipt is TaskReceipt.Refused)
            assertTrue(gateway.revertCalls.isEmpty())
        }

    @Test
    fun unconfirmedWriteReceiptLocksWritesAndNeverAutoReplaysAfterNetworkRecovery() =
        runTest {
            val file = GitReviewFile("src/App.kt", added = 3, removed = 0, status = "M", staged = false)
            val gateway =
                FakeGateway(
                    defaultCwd = "/repos/a",
                    repos =
                        linkedMapOf(
                            "/repos/a" to
                                RepoFixture(
                                    path = "/repos/a",
                                    headSha = "sha1",
                                    status = dirtyStatus("main", "src/App.kt"),
                                    uncommitted = GitReviewFileList(listOf(file), null),
                                ),
                        ),
                )
            gateway.commitOverride = { _, _, _ ->
                throw ApiException("读取 Git 响应失败", 503, retryable = false, maybeAccepted = true)
            }
            val access = FakeAccess()
            val controller = GitReviewController(gateway, access, this)
            controller.initialLoad()
            advanceUntilIdle()

            val target = controller.beginCommitDialog()
            assertNotNull(target)
            controller.submitCommit(target, "feat: test", push = false)
            advanceUntilIdle()

            assertEquals(1, gateway.commitCalls.size)
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)

            // Even after network recovers, no automatic replay happens and further writes are refused until manual refresh.
            access.writeBlock = null
            advanceUntilIdle()
            assertEquals(1, gateway.commitCalls.size)

            controller.stageFile("src/App.kt")
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Refused)
            assertEquals(1, gateway.commitCalls.size)

            // Explicit manual refresh reconciles and clears the lock without replaying commit.
            controller.refresh(manual = true)
            advanceUntilIdle()
            assertFalse(controller.state.needsReconciliation)
            assertEquals(1, gateway.commitCalls.size)
        }

    @Test
    fun removingActiveLinkedWorktreeFallsBackToMainWorktreeAndDriftRejectsStaleConfirm() =
        runTest {
            val file = GitReviewFile("README.md", added = 2, removed = 0, status = "M", staged = false)
            val wtMain = GitWorktreeEntry("/repos/a", "main", isMain = true, detached = false, locked = false)
            val wtLinked = GitWorktreeEntry("/repos/a/.worktrees/wt1", "feat/wt1", isMain = false, detached = false, locked = false)
            val gateway =
                FakeGateway(
                    defaultCwd = "/repos/a/.worktrees/wt1",
                    repos =
                        linkedMapOf(
                            "/repos/a/.worktrees/wt1" to
                                RepoFixture(
                                    path = "/repos/a/.worktrees/wt1",
                                    headSha = "wt1111",
                                    status = dirtyStatus("feat/wt1"),
                                    uncommitted = GitReviewFileList(listOf(file), null),
                                    worktrees = listOf(wtMain, wtLinked),
                                ),
                            "/repos/a" to
                                RepoFixture(
                                    path = "/repos/a",
                                    headSha = "main000",
                                    status = dirtyStatus("main"),
                                    uncommitted = GitReviewFileList(listOf(file), null),
                                    worktrees = listOf(wtMain),
                                ),
                        ),
                )
            val controller = GitReviewController(gateway, FakeAccess(), this)
            controller.initialLoad()
            advanceUntilIdle()
            assertTrue(controller.state.isLinkedWorktree)
            assertEquals("wt1", controller.state.worktreeLabel)

            // Capture a push confirmation, then drift HEAD via refresh; old confirm must be invalidated.
            controller.requestPush()
            val stalePush = controller.state.pendingAction!!
            gateway.repos["/repos/a/.worktrees/wt1"] =
                gateway.repos["/repos/a/.worktrees/wt1"]!!.copy(headSha = "wt2222")
            controller.refresh(manual = true)
            advanceUntilIdle()
            assertNull(controller.state.pendingAction)
            controller.confirmPendingAction(stalePush)
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Refused)

            // Removing the active linked worktree automatically falls back to main worktree.
            controller.requestRemoveWorktree("/repos/a/.worktrees/wt1")
            val removeAction = controller.state.pendingAction as GitPendingAction.RemoveWorktree
            assertTrue(removeAction.isActiveWorktree)
            controller.confirmPendingAction(removeAction)
            advanceUntilIdle()
            assertEquals("/repos/a", controller.state.repoPath)
            assertFalse(controller.state.isLinkedWorktree)
            assertEquals("主工作树", controller.state.worktreeLabel)
            assertTrue(controller.state.receipt is TaskReceipt.Completed)
        }

    @Test
    fun revokedAuthorizationAnd401ClearStateAndBlockWritesBeforeNetworkWithMockWebServer() =
        runBlocking {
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
                val force401 = AtomicBoolean(false)
                val revertRequests = AtomicInteger(0)
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val path = request.path.orEmpty()
                            if (path.startsWith("/api/git/review/revert")) revertRequests.incrementAndGet()
                            if (force401.get()) {
                                return MockResponse().setResponseCode(401).setBody("""{"detail":"unauthorized"}""")
                            }
                            return when {
                                path.startsWith("/api/fs/git-root") -> MockResponse().setBody("""{"root":"/repos/secret"}""")
                                path.startsWith("/api/git/status") ->
                                    MockResponse().setBody(
                                        """{"branch":"main","defaultBranch":"main","detached":false,"ahead":0,"behind":0,
                                        "staged":0,"unstaged":1,"untracked":0,"conflicted":0,"changed":1,"added":2,"removed":1,
                                        "files":[{"path":"README.md","staged":false,"unstaged":true,"untracked":false,"conflicted":false}]}""",
                                    )
                                path.startsWith("/api/git/review/rev-parse") -> MockResponse().setBody("""{"sha":"abc123"}""")
                                path.startsWith("/api/git/review/list") ->
                                    MockResponse().setBody(
                                        """{"files":[{"path":"README.md","added":2,"removed":1,"status":"M","staged":false}],"base":null}""",
                                    )
                                path.startsWith("/api/git/branches") -> MockResponse().setBody("""{"branches":[]}""")
                                path.startsWith("/api/git/base-branches") -> MockResponse().setBody("""{"branches":[]}""")
                                path.startsWith("/api/git/worktrees") -> MockResponse().setBody("""{"worktrees":[]}""")
                                path.startsWith("/api/git/review/ship-info") -> MockResponse().setBody("""{"ghReady":false,"pr":null}""")
                                path.startsWith(
                                    "/api/git/gh-auth",
                                ) -> MockResponse().setBody("""{"available":false,"authenticated":false}""")
                                path.startsWith("/api/git/review/pr-list") -> MockResponse().setBody("""{"ghReady":false,"prs":[]}""")
                                else -> MockResponse().setResponseCode(404).setBody("""{"detail":"not found"}""")
                            }
                        }
                    }
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                val access = FakeAccess()
                var controllerRef: GitReviewController? = null
                val writeGuard =
                    NativeWriteGuard {
                        if (!access.isAuthorized()) throw ApiException(GIT_REVOKED_MESSAGE, 401)
                        if (controllerRef?.verifyInFlightWriteAllowed() != true) {
                            throw ApiException("stale target", 409)
                        }
                    }
                val readGuard =
                    NativeWriteGuard {
                        if (!access.isAuthorized()) throw ApiException(GIT_REVOKED_MESSAGE, 401)
                    }
                val client = GitClient(origin, http, writeGuard = writeGuard, readGuard = readGuard)
                val controller = GitReviewController(GitClientReviewGateway(client), access, this).also { controllerRef = it }
                try {
                    // 1. Load repo normally, open revert confirm, then revoke access: confirming must send 0 revert calls.
                    controller.initialLoad("/repos/secret")
                    withTimeout(5_000L) {
                        while (controller.state.loading || controller.state.status == null) delay(10)
                    }
                    val file = controller.state.reviewFiles.single()
                    controller.requestRevertFile(file)
                    val pending = controller.state.pendingAction
                    assertNotNull(pending)
                    access.authorized = false
                    controller.confirmPendingAction(pending!!)
                    delay(50)
                    assertTrue(controller.state.authorizationRevoked)
                    assertEquals(0, revertRequests.get())

                    // 2. A fresh controller hitting HTTP 401 notifies host once, clears state, and blocks subsequent calls.
                    force401.set(true)
                    val access2 = FakeAccess(ownerKey = "owner-2")
                    val client2 =
                        GitClient(
                            origin,
                            http,
                            writeGuard = NativeWriteGuard { if (!access2.isAuthorized()) throw ApiException(GIT_REVOKED_MESSAGE, 401) },
                            readGuard = NativeWriteGuard { if (!access2.isAuthorized()) throw ApiException(GIT_REVOKED_MESSAGE, 401) },
                        )
                    val controller2 = GitReviewController(GitClientReviewGateway(client2), access2, this)
                    try {
                        controller2.initialLoad("/repos/secret")
                        withTimeout(5_000L) {
                            while (!controller2.state.authorizationRevoked) delay(10)
                        }
                        assertEquals(1, access2.unauthorizedCount)
                        assertEquals("", controller2.state.repoPath)
                        val countAfter401 = server.requestCount
                        access2.authorized = false
                        controller2.refresh(manual = true)
                        controller2.stageFile("README.md")
                        delay(50)
                        assertEquals(countAfter401, server.requestCount)
                    } finally {
                        controller2.dispose()
                    }
                } finally {
                    controller.dispose()
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun explicitSubdirectoryNormalizesToRepoRootAndCoreFailureLocksWritesAndClearsPending() =
        runTest {
            val file = GitReviewFile("app/Main.kt", added = 4, removed = 1, status = "M", staged = false)
            val gateway =
                FakeGateway(
                    defaultCwd = "/repos/a",
                    repos =
                        linkedMapOf(
                            "/repos/a" to
                                RepoFixture(
                                    path = "/repos/a",
                                    headSha = "sha1",
                                    status = dirtyStatus("main", "app/Main.kt"),
                                    uncommitted = GitReviewFileList(listOf(file), null),
                                    worktrees =
                                        listOf(
                                            GitWorktreeEntry("/repos/a", "main", isMain = true, detached = false, locked = false),
                                        ),
                                ),
                        ),
                )
            gateway.discoverRootOverride = { path, _ ->
                if (normalizeGitRepoPath(path).startsWith("/repos/a")) "/repos/a" else path
            }
            val controller = GitReviewController(gateway, FakeAccess(), this)
            controller.selectRepo("/repos/a/app/src")
            advanceUntilIdle()
            assertEquals("/repos/a", controller.state.repoPath)
            assertEquals("主工作树", controller.state.worktreeLabel)

            // Open revert confirm, then fail core FILES refresh -> old list retained read-only, pending cleared, writes blocked.
            controller.requestRevertFile(file)
            assertNotNull(controller.state.pendingAction)
            gateway.reviewListOverride = { _, _, _ -> throw GitOperationException("list 500", 500) }
            controller.refresh(manual = true)
            advanceUntilIdle()

            assertTrue(controller.state.hasCoreReadFailure)
            assertNull(controller.state.pendingAction)
            assertEquals(1, controller.state.reviewFiles.size)
            controller.stageFile("app/Main.kt")
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Refused)
        }

    @Test
    fun writeMismatchPostRefreshErrorAndLockedReconciliationReceiptBehaveSafely() =
        runTest {
            val file = GitReviewFile("README.md", added = 2, removed = 0, status = "M", staged = false)
            val gateway =
                FakeGateway(
                    defaultCwd = "/repos/a",
                    repos =
                        linkedMapOf(
                            "/repos/a" to
                                RepoFixture(
                                    path = "/repos/a",
                                    headSha = "sha1",
                                    status = dirtyStatus("main"),
                                    uncommitted = GitReviewFileList(listOf(file), null),
                                    worktrees =
                                        listOf(
                                            GitWorktreeEntry("/repos/a", "main", isMain = true, detached = false, locked = false),
                                        ),
                                ),
                        ),
                )
            // 1. Non-HTTPS PR URL must be treated as Unconfirmed and keep reconciliation banner non-dismissible.
            val openedUrls = mutableListOf<String>()
            gateway.createPrOverride = { GitCreatedPr("http://insecure.example/pr/1") }
            val controller = GitReviewController(gateway, FakeAccess(), this, onOpenPrUrl = { openedUrls.add(it) })
            controller.initialLoad()
            advanceUntilIdle()
            controller.requestCreatePr()
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            assertTrue(openedUrls.isEmpty())
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)
            controller.dismissReceipt()
            assertNotNull(controller.state.receipt)
            assertTrue(controller.state.needsReconciliation)

            // Reconcile via manual refresh, then test mismatched switchBranch response -> Unconfirmed.
            controller.refresh(manual = true)
            advanceUntilIdle()
            assertFalse(controller.state.needsReconciliation)
            gateway.switchBranchOverride = { _, _ -> "wrong-branch" }
            controller.requestSwitchBranch(
                GitBranchInfo("feat/x", checkedOut = false, isDefault = false, isRemote = false, worktreePath = null),
            )
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertNull(controller.state.busyAction)

            // 2. Post-write refresh failure must release busyAction and emit Acknowledged (not stuck busy).
            controller.refresh(manual = true)
            advanceUntilIdle()
            var failNextStatus = false
            gateway.statusOverride = { path ->
                if (failNextStatus) throw RuntimeException("unexpected refresh crash")
                gateway.repos[normalizeGitRepoPath(path)]!!.status
            }
            gateway.revertOverride = { _, _ ->
                failNextStatus = true
                true
            }
            controller.requestRevertFile(file)
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            assertNull(controller.state.busyAction)
            assertTrue(controller.state.receipt is TaskReceipt.Acknowledged)
            assertTrue(controller.state.needsReconciliation)
        }

    @Test
    fun serverBaselineIsReadOnlyPreservesBaseLessFilesAndPartialStagedDiffAndRevertWarn() =
        runTest {
            val partialFile = GitReviewFile("src/App.kt", added = 5, removed = 1, status = "M", staged = true)
            val partialStatus =
                GitRepoStatus(
                    branch = "main",
                    defaultBranch = "main",
                    detached = false,
                    ahead = 0,
                    behind = 0,
                    staged = 1,
                    unstaged = 1,
                    untracked = 0,
                    conflicted = 0,
                    changed = 1,
                    added = 5,
                    removed = 1,
                    files = listOf(GitStatusFile("src/App.kt", staged = true, unstaged = true, untracked = false, conflicted = false)),
                )
            val gateway =
                FakeGateway(
                    defaultCwd = "/repos/a",
                    repos =
                        linkedMapOf(
                            "/repos/a" to
                                RepoFixture(
                                    path = "/repos/a",
                                    headSha = "sha1",
                                    status = partialStatus,
                                    uncommitted = GitReviewFileList(listOf(partialFile), null),
                                    lastTurn = GitReviewFileList(listOf(partialFile), base = null),
                                ),
                        ),
                )
            gateway.diffOverride = { _, _, _, _, staged ->
                if (staged) "@@ -1,1 +1,1 @@\n-old\n+STAGED_HUNK\n" else "@@ -1,1 +1,1 @@\n-old\n+UNSTAGED_HUNK\n"
            }
            val openedUrls = mutableListOf<String>()
            val access = FakeAccess()
            val controller = GitReviewController(gateway, access, this, onOpenPrUrl = { openedUrls.add(it) })
            controller.initialLoad()
            advanceUntilIdle()

            // Partial staged file supports switching between staged and unstaged diffs and flags both on revert confirm.
            controller.toggleFileExpanded(partialFile)
            advanceUntilIdle()
            val rowKey = gitReviewRowKey(GitReviewScope.UNCOMMITTED, partialFile, "/repos/a", controller.state.diffRevision)
            assertTrue(
                (controller.state.diffStates[diffCacheEntryKey(rowKey, true)] as GitDiffLoadState.Loaded).rawDiff.contains("STAGED_HUNK"),
            )
            controller.switchFileDiffStage(partialFile, viewStaged = false)
            advanceUntilIdle()
            assertTrue(
                (
                    controller.state.diffStates[
                        diffCacheEntryKey(
                            rowKey,
                            false,
                        ),
                    ] as GitDiffLoadState.Loaded
                ).rawDiff.contains("UNSTAGED_HUNK"),
            )

            controller.requestRevertFile(partialFile)
            val revertPending = controller.state.pendingAction as GitPendingAction.RevertFile
            assertTrue(revertPending.hasStagedChanges && revertPending.hasUnstagedChanges)
            controller.dismissPendingAction()

            // Base-less LAST_TURN files are preserved as read-only SERVER_BASELINE; revert and stage are refused.
            controller.selectScope(GitReviewScope.LAST_TURN)
            advanceUntilIdle()
            assertEquals(GitLastTurnState.SERVER_BASELINE, controller.state.lastTurnState)
            assertEquals(1, controller.state.lastTurnClassified.size)
            assertFalse(controller.state.canMutateFiles)
            controller.requestRevertFile(partialFile)
            assertNull(controller.state.pendingAction)
            assertTrue(controller.state.receipt is TaskReceipt.Refused)

            // PR URL opening checks HTTPS and authorization.
            controller.openPrUrl("http://not-https.example/pr/1")
            assertTrue(openedUrls.isEmpty())
            controller.openPrUrl("https://github.com/o/r/pull/9")
            assertEquals(listOf("https://github.com/o/r/pull/9"), openedUrls)
            access.authorized = false
            controller.openPrUrl("https://github.com/o/r/pull/10")
            assertEquals(1, openedUrls.size)
            assertTrue(controller.state.authorizationRevoked)
        }

    @Test
    fun routeInitialWorkspaceSeedingLazyLoadingAndMidSessionRevocationWorkSafely() =
        runTest {
            val workspace =
                resolveGitReviewInitialWorkspace(
                    projectDirectories = listOf("/repos/proj/" to "主项目", "relative/bad" to "忽略", "/repos/../escape" to "越权"),
                    artifactPaths =
                        listOf(
                            Triple("/repos/proj/src/Main.kt", "s1", 10_000L),
                            Triple("/repos/other/app/App.kt", "s2", 20_000L),
                            Triple("/repos/other/app/Util.kt", "s3", 30_000L),
                            Triple("/rootfile.txt", "s4", 40_000L),
                            Triple("relative.txt", "s5", 50_000L),
                        ),
                    worktreePaths = listOf("C:\\"),
                )
            assertEquals("/repos/proj", workspace.preferredPath)
            assertEquals(listOf("/repos/proj", "/repos/other/app", "/repos/proj/src"), workspace.initialRepos.map { it.root })
            assertEquals("主项目", workspace.initialRepos.first().label)
            assertEquals(2, workspace.initialRepos[1].sessions)

            val file = GitReviewFile("README.md", added = 2, removed = 0, status = "M", staged = false)
            val gateway =
                FakeGateway(
                    defaultCwd = "/repos/default-unused",
                    repos =
                        linkedMapOf(
                            "/repos/proj" to
                                RepoFixture(
                                    path = "/repos/proj",
                                    headSha = "proj111",
                                    status = dirtyStatus("main"),
                                    uncommitted = GitReviewFileList(listOf(file), null),
                                    branches =
                                        listOf(
                                            GitBranchInfo(
                                                "main",
                                                checkedOut = true,
                                                isDefault = true,
                                                isRemote = false,
                                                worktreePath = "/repos/proj",
                                            ),
                                        ),
                                    baseBranches = listOf(GitBaseBranchInfo("origin/main", isRemote = true, isDefault = true)),
                                    worktrees =
                                        listOf(
                                            GitWorktreeEntry("/repos/proj", "main", isMain = true, detached = false, locked = false),
                                        ),
                                ),
                        ),
                )
            var failBranchesOnce = true
            gateway.branchesOverride = { path ->
                if (failBranchesOnce) {
                    failBranchesOnce = false
                    throw GitOperationException("branch read failed", 503)
                }
                gateway.repos[normalizeGitRepoPath(path)]!!.branches
            }

            val access = FakeAccess()
            val openedUrls = mutableListOf<String>()
            val controller =
                GitReviewController(
                    gateway = gateway,
                    access = access,
                    scope = this,
                    initialRepos = workspace.initialRepos,
                    onOpenPrUrl = { openedUrls.add(it) },
                )
            controller.initialLoad(workspace.preferredPath)
            advanceUntilIdle()

            // Preferred path overrides default cwd, seeded repos are retained, and base-branches stay lazy.
            assertEquals("/repos/proj", controller.state.repoPath)
            assertTrue(controller.state.discoveredRepos.any { it.root == "/repos/other/app" })
            assertEquals(0, gateway.baseBranchesCalls)
            assertTrue(GitReviewSection.BRANCHES in controller.state.sectionErrors)

            // Opening branch & add-worktree pickers triggers lazy loading and clears prior section error.
            controller.ensureBranchesLoaded()
            controller.ensureBaseBranchesLoaded()
            advanceUntilIdle()
            assertEquals(1, controller.state.branches.size)
            assertFalse(GitReviewSection.BRANCHES in controller.state.sectionErrors)
            assertEquals(1, gateway.baseBranchesCalls)
            assertEquals(
                "origin/main",
                controller.state.baseBranches
                    .single()
                    .name,
            )

            // Repeated lazy call after clean load does not re-hit the network.
            val branchCallsBeforeRepeat = gateway.branchesCalls
            controller.ensureBranchesLoaded()
            controller.ensureBaseBranchesLoaded()
            advanceUntilIdle()
            assertEquals(branchCallsBeforeRepeat, gateway.branchesCalls)
            assertEquals(1, gateway.baseBranchesCalls)

            // Mid-session revocation via recheckAuthorization clears state and stops all subsequent lazy/PR/write calls.
            controller.requestRevertFile(file)
            assertNotNull(controller.state.pendingAction)
            access.authorized = false
            assertFalse(controller.recheckAuthorization())
            assertTrue(controller.state.authorizationRevoked)
            assertNull(controller.state.pendingAction)
            assertTrue(controller.state.reviewFiles.isEmpty())
            controller.ensureBranchesLoaded(force = true)
            controller.ensureBaseBranchesLoaded(force = true)
            controller.openPrUrl("https://github.com/o/r/pull/99")
            controller.stageFile("README.md")
            advanceUntilIdle()
            assertEquals(branchCallsBeforeRepeat, gateway.branchesCalls)
            assertEquals(1, gateway.baseBranchesCalls)
            assertTrue(openedUrls.isEmpty())
        }

    @Test
    fun staleCommitConfirmBlockedOnHeadOrStatusDriftWithZeroCommitCalls() =
        runTest {
            val file = GitReviewFile("src/App.kt", added = 2, removed = 0, status = "M", staged = true)
            val gateway =
                FakeGateway(
                    defaultCwd = "/repos/a",
                    repos =
                        linkedMapOf(
                            "/repos/a" to
                                RepoFixture(
                                    path = "/repos/a",
                                    headSha = "head-1",
                                    status = dirtyStatus("main", "src/App.kt").copy(staged = 1, unstaged = 0),
                                    uncommitted = GitReviewFileList(listOf(file), null),
                                ),
                        ),
                )
            val controller = GitReviewController(gateway, FakeAccess(), this)
            controller.initialLoad()
            advanceUntilIdle()

            val target = controller.beginCommitDialog()
            assertNotNull(target)
            // Drift HEAD sha while dialog is open -> stale target rejected with zero commit calls.
            gateway.repos["/repos/a"] = gateway.repos["/repos/a"]!!.copy(headSha = "head-2")
            controller.refresh(manual = true)
            advanceUntilIdle()
            assertNull(controller.state.commitDialogTarget)
            controller.submitCommit(target, "feat: stale", push = false)
            advanceUntilIdle()
            assertTrue(gateway.commitCalls.isEmpty())
            assertTrue(controller.state.receipt is TaskReceipt.Refused)

            // Drift statusSignature (new unstaged edit) while dialog is open -> rejected with zero commit calls.
            val target2 = controller.beginCommitDialog()
            assertNotNull(target2)
            gateway.repos["/repos/a"] =
                gateway.repos["/repos/a"]!!.copy(
                    status = dirtyStatus("main", "src/App.kt").copy(staged = 1, unstaged = 1, changed = 2),
                )
            controller.refresh(manual = true)
            advanceUntilIdle()
            controller.submitCommit(target2, "feat: stale2", push = true)
            advanceUntilIdle()
            assertTrue(gateway.commitCalls.isEmpty())
            assertTrue(controller.state.receipt is TaskReceipt.Refused)
        }

    @Test
    fun revertOkTrueStillDirtyAfterRefreshEmitsUnconfirmedMismatchNotCompleted() =
        runTest {
            val file = GitReviewFile("new-staged.kt", added = 5, removed = 0, status = "A", staged = true)
            val stillDirty =
                GitRepoStatus(
                    branch = "main",
                    defaultBranch = "main",
                    detached = false,
                    ahead = 0,
                    behind = 0,
                    staged = 1,
                    unstaged = 0,
                    untracked = 0,
                    conflicted = 0,
                    changed = 1,
                    added = 5,
                    removed = 0,
                    files = listOf(GitStatusFile("new-staged.kt", staged = true, unstaged = false, untracked = false, conflicted = false)),
                )
            val gateway =
                FakeGateway(
                    defaultCwd = "/repos/a",
                    repos =
                        linkedMapOf(
                            "/repos/a" to
                                RepoFixture(
                                    path = "/repos/a",
                                    headSha = "sha-1",
                                    status = stillDirty,
                                    uncommitted = GitReviewFileList(listOf(file), null),
                                ),
                        ),
                )
            // Upstream web_git.py ignores exit codes and returns ok=true even when file remains staged/dirty.
            gateway.revertOverride = { _, _ -> true }
            val controller = GitReviewController(gateway, FakeAccess(), this)
            controller.initialLoad()
            advanceUntilIdle()

            // Single-file revert mismatch
            controller.requestRevertFile(file)
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            assertFalse(controller.state.receipt is TaskReceipt.Completed)
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)
            assertTrue(
                controller.state.receipt!!
                    .message
                    .contains("new-staged.kt"),
            )

            // Explicit manual refresh clears the reconciliation lock before another write can start.
            controller.refresh(manual = true)
            advanceUntilIdle()
            assertFalse(controller.state.needsReconciliation)

            // Revert-all mismatch
            controller.requestRevertAll()
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            assertFalse(controller.state.receipt is TaskReceipt.Completed)
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)
            assertTrue(
                controller.state.receipt!!
                    .message
                    .contains("仍有"),
            )
        }

    @Test
    fun commitPushHttp400AfterLocalCommitRefreshesClearsDraftAndReportsPartialSuccess() =
        runTest {
            val file = GitReviewFile("src/App.kt", added = 3, removed = 0, status = "M", staged = true)
            val gateway =
                FakeGateway(
                    defaultCwd = "/repos/a",
                    repos =
                        linkedMapOf(
                            "/repos/a" to
                                RepoFixture(
                                    path = "/repos/a",
                                    headSha = "sha-before",
                                    status = dirtyStatus("main", "src/App.kt").copy(staged = 1, unstaged = 0, ahead = 0),
                                    uncommitted = GitReviewFileList(listOf(file), null),
                                ),
                        ),
                )
            gateway.commitOverride = { path, _, _ ->
                // Simulate server creating local commit and failing push with HTTP 400.
                gateway.repos[normalizeGitRepoPath(path)] =
                    gateway.repos[normalizeGitRepoPath(path)]!!.copy(
                        headSha = "sha-after",
                        status =
                            GitRepoStatus(
                                branch = "main",
                                defaultBranch = "main",
                                detached = false,
                                ahead = 1,
                                behind = 0,
                                staged = 0,
                                unstaged = 0,
                                untracked = 0,
                                conflicted = 0,
                                changed = 0,
                                added = 0,
                                removed = 0,
                                files = emptyList(),
                            ),
                        uncommitted = GitReviewFileList(emptyList(), null),
                    )
                throw GitOperationException("push rejected: non-fast-forward", 400)
            }
            val controller = GitReviewController(gateway, FakeAccess(), this)
            controller.initialLoad()
            advanceUntilIdle()

            val target = controller.beginCommitDialog()!!
            controller.submitCommit(target, "feat: local commit", push = true)
            advanceUntilIdle()

            assertEquals("sha-after", controller.state.headSha)
            assertEquals(1, controller.state.status?.ahead)
            assertEquals("", controller.state.draftCommitMessage)
            assertTrue(controller.state.needsReconciliation)
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(
                controller.state.receipt!!
                    .message
                    .contains("本地提交已创建"),
            )
            assertTrue(
                controller.state.receipt!!
                    .message
                    .contains("推送失败"),
            )
        }

    @Test
    fun stageUnstageCommitPushAndCreatePrVerifyPostRefreshStateAndReconcileHttp400() =
        runTest {
            val file = GitReviewFile("src/App.kt", added = 3, removed = 0, status = "M", staged = false)
            val gateway =
                FakeGateway(
                    defaultCwd = "/repos/a",
                    repos =
                        linkedMapOf(
                            "/repos/a" to
                                RepoFixture(
                                    path = "/repos/a",
                                    headSha = "sha-1",
                                    status = dirtyStatus("main", "src/App.kt").copy(ahead = 2, staged = 0, unstaged = 1),
                                    uncommitted = GitReviewFileList(listOf(file), null),
                                    shipInfo = GitShipInfo(ghReady = true, pr = null),
                                ),
                        ),
                )
            val openedPrUrls = mutableListOf<String>()
            val controller = GitReviewController(gateway, FakeAccess(), this, onOpenPrUrl = { openedPrUrls.add(it) })
            controller.initialLoad()
            advanceUntilIdle()

            // Silent no-op stage ok=true while file remains unstaged -> Unconfirmed and stays locked.
            controller.stageFile("src/App.kt")
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)
            controller.refresh(manual = true)
            advanceUntilIdle()
            assertFalse(controller.state.needsReconciliation)

            // Silent no-op commit(push=false) ok=true while HEAD unchanged -> keeps draft, emits Unconfirmed and stays locked.
            val target = controller.beginCommitDialog()!!
            controller.submitCommit(target, "keep this draft", push = false)
            advanceUntilIdle()
            assertEquals("keep this draft", controller.state.draftCommitMessage)
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)
            assertTrue(
                controller.state.receipt!!
                    .message
                    .contains("HEAD 未变化"),
            )
            controller.refresh(manual = true)
            advanceUntilIdle()

            // Commit(push=true) ok=true where HEAD advanced but ahead remains 1 -> clears draft, warns not pushed, stays locked.
            gateway.commitOverride = { path, _, _ ->
                val cur = gateway.repos[normalizeGitRepoPath(path)]!!
                gateway.repos[normalizeGitRepoPath(path)] =
                    cur.copy(headSha = "sha-2", status = cur.status!!.copy(ahead = 1, unstaged = 0, changed = 0, files = emptyList()))
                true
            }
            val target2 = controller.beginCommitDialog()!!
            controller.submitCommit(target2, "feat: committed", push = true)
            advanceUntilIdle()
            assertEquals("", controller.state.draftCommitMessage)
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)
            assertTrue(
                controller.state.receipt!!
                    .message
                    .contains("尚未推送到远端"),
            )
            controller.refresh(manual = true)
            advanceUntilIdle()

            // Silent no-op push ok=true while ahead stays 1 -> Unconfirmed and stays locked.
            controller.requestPush()
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)
            assertTrue(
                controller.state.receipt!!
                    .message
                    .contains("仍领先远端"),
            )

            // Silent no-op unstage ok=true when staged > 0 -> Unconfirmed and stays locked.
            gateway.repos["/repos/a"] =
                gateway.repos["/repos/a"]!!.copy(
                    status =
                        dirtyStatus("main", "src/App.kt").copy(
                            staged = 1,
                            unstaged = 0,
                            ahead = 1,
                            files =
                                listOf(
                                    GitStatusFile("src/App.kt", staged = true, unstaged = false, untracked = false, conflicted = false),
                                ),
                        ),
                )
            controller.refresh(manual = true)
            advanceUntilIdle()
            controller.unstageFile("src/App.kt")
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)
            assertTrue(
                controller.state.receipt!!
                    .message
                    .contains("已暂存"),
            )
            controller.refresh(manual = true)
            advanceUntilIdle()

            // Create PR returning valid HTTPS URL when shipInfo does NOT reflect PR yet -> Unconfirmed, locked, browser NOT opened.
            gateway.createPrOverride = { GitCreatedPr("https://github.com/o/r/pull/7") }
            gateway.shipOverride = { GitShipInfo(ghReady = true, pr = null) }
            controller.requestCreatePr()
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)
            assertTrue(openedPrUrls.isEmpty())
            controller.refresh(manual = true)
            advanceUntilIdle()

            // Create PR verified in shipInfo -> Completed, unlocked, and browser opens AFTER verification.
            gateway.createPrOverride = { GitCreatedPr("https://github.com/o/r/pull/8") }
            gateway.shipOverride = {
                GitShipInfo(ghReady = true, pr = GitBranchPrSummary("https://github.com/o/r/pull/8", "open", 8))
            }
            controller.requestCreatePr()
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Completed)
            assertFalse(controller.state.needsReconciliation)
            assertEquals(listOf("https://github.com/o/r/pull/8"), openedPrUrls)

            // Create PR returning HTTP 400 when PR already exists in shipInfo -> Unconfirmed referencing existing PR, stays locked.
            gateway.createPrOverride = { throw GitOperationException("a pull request already exists", 400) }
            gateway.shipOverride = {
                GitShipInfo(ghReady = true, pr = GitBranchPrSummary("https://github.com/o/r/pull/7", "open", 7))
            }
            controller.requestCreatePr()
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)
            assertTrue(
                controller.state.receipt!!
                    .message
                    .contains("PR #7"),
            )
            assertEquals(
                7,
                controller.state.shipInfo
                    ?.pr
                    ?.number,
            )
        }

    @Test
    fun prListPostRateLimitAnd503BackoffBlocksOnlySameRepoPrRefreshWhileOtherRepoAndStatusStayUnblocked() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val statusCalls = LinkedHashMap<String, AtomicInteger>()
                val prListCalls = LinkedHashMap<String, AtomicInteger>()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val url = request.requestUrl ?: return MockResponse().setResponseCode(404)
                            val path = url.encodedPath
                            val queryRepo = url.queryParameter("path").orEmpty()
                            val bodyText = if (request.method == "POST") request.body.readUtf8() else ""
                            val repo =
                                if (queryRepo.isNotEmpty()) {
                                    queryRepo
                                } else {
                                    runCatching { org.json.JSONObject(bodyText).optString("path") }.getOrDefault("")
                                }
                            return when (path) {
                                "/api/fs/git-root" -> MockResponse().setBody("""{"root":"$repo"}""")
                                "/api/git/status" -> {
                                    statusCalls.getOrPut(repo) { AtomicInteger(0) }.incrementAndGet()
                                    MockResponse().setBody(
                                        """{"branch":"main","defaultBranch":"main","detached":false,"ahead":0,"behind":0,
                                        "staged":0,"unstaged":0,"untracked":0,"conflicted":0,"changed":0,"added":0,"removed":0,
                                        "files":[]}""",
                                    )
                                }
                                "/api/git/review/rev-parse" -> MockResponse().setBody("""{"sha":"sha-$repo"}""")
                                "/api/git/review/list" -> MockResponse().setBody("""{"files":[],"base":null}""")
                                "/api/git/worktrees" ->
                                    MockResponse().setBody(
                                        """{"worktrees":[{"path":"$repo","branch":"main","isMain":true,""" +
                                            """"detached":false,"locked":false}]}""",
                                    )
                                "/api/git/branches" ->
                                    MockResponse().setBody(
                                        """{"branches":[{"name":"main","checkedOut":true,"isDefault":true,"isRemote":false,
                                        "worktreePath":"$repo"}]}""",
                                    )
                                "/api/git/review/ship-info" -> MockResponse().setBody("""{"ghReady":true,"pr":null}""")
                                "/api/git/review/pr-list" -> {
                                    prListCalls.getOrPut(repo) { AtomicInteger(0) }.incrementAndGet()
                                    when (repo) {
                                        "/repos/a" ->
                                            MockResponse()
                                                .setResponseCode(429)
                                                .setHeader("Retry-After", "30")
                                                .setBody("""{"detail":"rate limited"}""")
                                        "/repos/c" ->
                                            MockResponse()
                                                .setResponseCode(503)
                                                .setHeader("Retry-After", "30")
                                                .setBody("""{"detail":"service unavailable"}""")
                                        else ->
                                            MockResponse().setBody(
                                                """{"ghReady":true,"prs":[{"branch":"main","draft":false,"number":42,
                                                "state":"open","title":"Repo B PR","url":"https://github.com/o/r/pull/42"}]}""",
                                            )
                                    }
                                }
                                else -> MockResponse().setResponseCode(404).setBody("""{"detail":"not found"}""")
                            }
                        }
                    }
                val access =
                    object : GitReviewAccess {
                        override val serverLabel = "测试主机"
                        override val profile = "dev"
                        override val profileLabel = "开发"
                        override val ownerKey = "owner-backoff"

                        override fun isAuthorized() = true

                        override fun readBlockMessage(
                            manual: Boolean,
                            repoPath: String?,
                        ) = checkGitRestReadBlockMessage(api.services, "/api/git/status", "GET", manual, repoPath)

                        override fun prListReadBlockMessage(
                            manual: Boolean,
                            repoPath: String,
                        ) = checkGitRestReadBlockMessage(api.services, "/api/git/review/pr-list", "POST", manual, repoPath)

                        override fun onUnauthorized() = Unit
                    }
                val gitClient = GitClient(api.origin, api.authenticatedHttpClient)
                val controller = GitReviewController(GitClientReviewGateway(gitClient), access, this)
                try {
                    // 1. Repo A hits 429 Retry-After on POST /api/git/review/pr-list.
                    controller.initialLoad("/repos/a")
                    withTimeout(5_000L) {
                        while (controller.state.loading || GitReviewSection.PRS !in controller.state.sectionErrors) delay(10)
                    }
                    assertEquals(1, prListCalls["/repos/a"]?.get())
                    assertEquals(1, statusCalls["/repos/a"]?.get())
                    assertTrue(
                        api.services.mayRead(
                            api.services.rest("/api/git/status", "GET", null, ServiceScope.of("/repos/a")),
                            manual = true,
                        ),
                    )
                    assertFalse(
                        api.services.mayRead(
                            api.services.rest("/api/git/review/pr-list", "POST", null, ServiceScope.of("/repos/a")),
                            manual = true,
                        ),
                    )
                    assertTrue(
                        api.services.mayRead(
                            api.services.rest("/api/git/review/pr-list", "POST", null, ServiceScope.of("/repos/b")),
                            manual = true,
                        ),
                    )

                    // 2. Refreshing Repo A during Retry-After still calls GET status, but skips repeat POST pr-list.
                    controller.refresh(manual = true)
                    withTimeout(5_000L) {
                        while (
                            (statusCalls["/repos/a"]?.get() ?: 0) < 2 ||
                            controller.state.loading ||
                            GitReviewSection.PRS !in controller.state.sectionErrors
                        ) {
                            delay(10)
                        }
                    }
                    assertEquals(2, statusCalls["/repos/a"]?.get())
                    assertEquals(1, prListCalls["/repos/a"]?.get())
                    assertTrue(GitReviewSection.PRS in controller.state.sectionErrors)

                    // 3. Repo B POST pr-list stays completely unblocked.
                    controller.selectRepo("/repos/b")
                    withTimeout(5_000L) {
                        while (controller.state.loading || controller.state.prList == null) delay(10)
                    }
                    assertEquals(1, prListCalls["/repos/b"]?.get())
                    assertEquals(
                        42,
                        controller.state.prList
                            ?.prs
                            ?.single()
                            ?.number,
                    )

                    // 4. Repo C hitting 503 Retry-After also blocks repeat PR list POST while keeping status unblocked.
                    controller.selectRepo("/repos/c")
                    withTimeout(5_000L) {
                        while (controller.state.loading || GitReviewSection.PRS !in controller.state.sectionErrors) delay(10)
                    }
                    assertEquals(1, prListCalls["/repos/c"]?.get())
                    controller.refresh(manual = true)
                    withTimeout(5_000L) {
                        while (
                            (statusCalls["/repos/c"]?.get() ?: 0) < 2 ||
                            controller.state.loading ||
                            GitReviewSection.PRS !in controller.state.sectionErrors
                        ) {
                            delay(10)
                        }
                    }
                    assertEquals(2, statusCalls["/repos/c"]?.get())
                    assertEquals(1, prListCalls["/repos/c"]?.get())
                } finally {
                    controller.dispose()
                }
            }
        }

    @Test
    fun truncatedStatusFiles200CapChecksUncommittedListAndFailsClosedWhenEvidenceIncomplete() =
        runTest {
            val cappedStatusFiles =
                (1..200).map { idx ->
                    GitStatusFile(
                        path = "src/file-$idx.kt",
                        staged = false,
                        unstaged = true,
                        untracked = false,
                        conflicted = false,
                    )
                }
            val item201 = GitReviewFile("src/item-201.kt", added = 1, removed = 0, status = "M", staged = false)
            val review201 =
                (1..200).map { idx ->
                    GitReviewFile("src/file-$idx.kt", added = 1, removed = 0, status = "M", staged = false)
                } + item201
            val gateway =
                FakeGateway(
                    defaultCwd = "/repos/a",
                    repos =
                        linkedMapOf(
                            "/repos/a" to
                                RepoFixture(
                                    path = "/repos/a",
                                    headSha = "sha-cap",
                                    status =
                                        GitRepoStatus(
                                            branch = "main",
                                            defaultBranch = "main",
                                            detached = false,
                                            ahead = 0,
                                            behind = 0,
                                            staged = 0,
                                            unstaged = 201,
                                            untracked = 0,
                                            conflicted = 0,
                                            changed = 201,
                                            added = 201,
                                            removed = 0,
                                            files = cappedStatusFiles,
                                        ),
                                    uncommitted = GitReviewFileList(review201, null),
                                ),
                        ),
                )
            gateway.revertOverride = { _, _ -> true }
            gateway.stageOverride = { _, _ -> true }
            gateway.unstageOverride = { _, _ -> true }

            val controller = GitReviewController(gateway, FakeAccess(), this)
            controller.initialLoad()
            advanceUntilIdle()

            // Item #201 is absent from capped status.files (200), still present in uncommitted -> revert MUST stay Unconfirmed.
            controller.requestRevertFile(item201)
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)
            assertTrue(
                controller.state.receipt!!
                    .message
                    .contains("item-201.kt"),
            )

            // Same item #201 still unstaged in uncommitted -> stage MUST stay Unconfirmed.
            controller.refresh(manual = true)
            advanceUntilIdle()
            controller.stageFile("src/item-201.kt")
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)

            // Unstage item #201 when uncommitted still reports staged=true -> Unconfirmed.
            val staged201 = item201.copy(staged = true)
            gateway.repos["/repos/a"] =
                gateway.repos["/repos/a"]!!.copy(
                    uncommitted = GitReviewFileList(review201.dropLast(1) + staged201, null),
                )
            controller.refresh(manual = true)
            advanceUntilIdle()
            controller.unstageFile("src/item-201.kt")
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)

            // When both status.files (200) and uncommitted (200) are truncated below changed (201) -> fail closed.
            gateway.repos["/repos/a"] =
                gateway.repos["/repos/a"]!!.copy(
                    uncommitted = GitReviewFileList(review201.dropLast(1), null),
                )
            controller.refresh(manual = true)
            advanceUntilIdle()
            controller.requestRevertFile(item201)
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)
            assertTrue(
                controller.state.receipt!!
                    .message
                    .contains("不完整"),
            )
        }

    @Test
    fun createPrVerifiesMatchingPrUrlOrNumberAndIgnoresStaleShipInfoAfterRepoSwitch() =
        runTest {
            assertTrue(
                matchesCreatedPr(
                    "https://github.com/o/r/pull/8/?tab=checks",
                    GitBranchPrSummary("HTTPS://GITHUB.COM/o/r/pull/8", "open", 8),
                ),
            )
            assertFalse(
                matchesCreatedPr(
                    "https://github.com/o/r/pull/8",
                    GitBranchPrSummary("https://github.com/o/r/pull/7", "open", 7),
                ),
            )
            assertFalse(
                matchesCreatedPr(
                    "https://github.com/o/r/pull/8",
                    GitBranchPrSummary("https://github.com/other/r/pull/8", "open", 8),
                ),
            )

            var activeRepoAShipGate: CompletableDeferred<GitShipInfo>? = null
            val openedPrUrls = mutableListOf<String>()
            val gateway =
                FakeGateway(
                    defaultCwd = "/repos/a",
                    repos =
                        linkedMapOf(
                            "/repos/a" to
                                RepoFixture(
                                    path = "/repos/a",
                                    headSha = "sha-a",
                                    status = dirtyStatus("feat", "src/A.kt").copy(ahead = 1),
                                    uncommitted = GitReviewFileList(emptyList(), null),
                                    shipInfo =
                                        GitShipInfo(
                                            ghReady = true,
                                            pr = GitBranchPrSummary("https://github.com/o/r/pull/7", "open", 7),
                                        ),
                                ),
                            "/repos/b" to
                                RepoFixture(
                                    path = "/repos/b",
                                    headSha = "sha-b",
                                    status = dirtyStatus("main", "src/B.kt"),
                                    uncommitted = GitReviewFileList(emptyList(), null),
                                    shipInfo =
                                        GitShipInfo(
                                            ghReady = true,
                                            pr = GitBranchPrSummary("https://github.com/o/b/pull/99", "open", 99),
                                        ),
                                ),
                        ),
                )
            gateway.shipOverride = { path ->
                val gate = activeRepoAShipGate
                if (gate != null && normalizeGitRepoPath(path) == "/repos/a") {
                    gate.await()
                } else {
                    gateway.repos[normalizeGitRepoPath(path)]!!.shipInfo
                }
            }
            val controller = GitReviewController(gateway, FakeAccess(), this, onOpenPrUrl = { openedPrUrls.add(it) })
            controller.initialLoad()
            advanceUntilIdle()

            // Pre-existing PR #7 must NOT verify newly created PR #8.
            gateway.createPrOverride = { GitCreatedPr("https://github.com/o/r/pull/8") }
            controller.requestCreatePr()
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)
            assertTrue(openedPrUrls.isEmpty())
            assertTrue(
                controller.state.receipt!!
                    .message
                    .contains("PR #7"),
            )

            // (a) While busyAction != null (CreatePr verification in flight), selectRepo("/repos/b") is rejected and keeps repo A.
            controller.refresh(manual = true)
            advanceUntilIdle()
            val busyShipGate = CompletableDeferred<GitShipInfo>()
            activeRepoAShipGate = busyShipGate
            gateway.createPrOverride = { GitCreatedPr("https://github.com/o/r/pull/8") }
            controller.requestCreatePr()
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            assertNotNull(controller.state.busyAction)

            controller.selectRepo("/repos/b")
            advanceUntilIdle()
            assertEquals("/repos/a", normalizeGitRepoPath(controller.state.repoPath))
            assertEquals(
                7,
                controller.state.shipInfo
                    ?.pr
                    ?.number,
            )
            assertTrue(openedPrUrls.isEmpty())

            busyShipGate.complete(GitShipInfo(ghReady = true, pr = GitBranchPrSummary("https://github.com/o/r/pull/8", "open", 8)))
            advanceUntilIdle()
            assertNull(controller.state.busyAction)
            assertEquals("/repos/a", normalizeGitRepoPath(controller.state.repoPath))
            assertTrue(controller.state.receipt is TaskReceipt.Completed)
            assertEquals(
                8,
                controller.state.shipInfo
                    ?.pr
                    ?.number,
            )
            assertEquals(listOf("https://github.com/o/r/pull/8"), openedPrUrls)

            // (b) When non-busy (auxiliary refresh in flight), selectRepo("/repos/b") switches cleanly and discards repo A's late response.
            val lateShipGate = CompletableDeferred<GitShipInfo>()
            activeRepoAShipGate = lateShipGate
            controller.refresh(manual = true)
            advanceUntilIdle()
            assertNull(controller.state.busyAction)

            controller.selectRepo("/repos/b")
            advanceUntilIdle()
            assertEquals("/repos/b", normalizeGitRepoPath(controller.state.repoPath))
            assertEquals(
                99,
                controller.state.shipInfo
                    ?.pr
                    ?.number,
            )

            lateShipGate.complete(GitShipInfo(ghReady = true, pr = GitBranchPrSummary("https://github.com/o/r/pull/88", "open", 88)))
            advanceUntilIdle()
            assertEquals("/repos/b", normalizeGitRepoPath(controller.state.repoPath))
            assertEquals(
                99,
                controller.state.shipInfo
                    ?.pr
                    ?.number,
            )
            assertEquals(listOf("https://github.com/o/r/pull/8"), openedPrUrls)
        }

    @Test
    fun createPrHttp400AfterAheadDropPreservesPushedStateAndLocksReconciliation() =
        runTest {
            val remoteFeat = GitBranchInfo("origin/feat", checkedOut = false, isDefault = false, isRemote = true, worktreePath = null)
            val localFeat = GitBranchInfo("feat", checkedOut = true, isDefault = false, isRemote = false, worktreePath = null)
            val gateway =
                FakeGateway(
                    defaultCwd = "/repos/a",
                    repos =
                        linkedMapOf(
                            "/repos/a" to
                                RepoFixture(
                                    path = "/repos/a",
                                    headSha = "sha-a",
                                    status = dirtyStatus("feat", "src/A.kt").copy(ahead = 1),
                                    uncommitted = GitReviewFileList(emptyList(), null),
                                    branches = listOf(localFeat, remoteFeat),
                                    shipInfo = GitShipInfo(ghReady = true, pr = null),
                                ),
                        ),
                )
            val controller = GitReviewController(gateway, FakeAccess(), this)
            controller.initialLoad()
            advanceUntilIdle()

            // Server ahead drops 1 -> 0 before HTTP 400 with no PR -> Unconfirmed (does NOT assert pushed definitively) & locked.
            gateway.createPrOverride = { path ->
                val cur = gateway.repos[normalizeGitRepoPath(path)]!!
                gateway.repos[normalizeGitRepoPath(path)] = cur.copy(status = cur.status!!.copy(ahead = 0))
                throw GitOperationException("gh pr create failed", 400)
            }
            controller.requestCreatePr()
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)
            assertEquals(0, controller.state.status?.ahead)
            assertTrue(
                controller.state.receipt!!
                    .message
                    .contains("可能已发生推送"),
            )
            assertTrue(
                controller.state.receipt!!
                    .message
                    .contains("1 变为 0"),
            )

            // Blind duplicate write is blocked while needsReconciliation stays true.
            controller.requestCreatePr()
            assertNull(controller.state.pendingAction)

            // Untracked branch (ahead 0 -> 0) with HTTP 400 MUST stay Unconfirmed & locked (server may have run `push -u`).
            gateway.repos["/repos/a"] =
                gateway.repos["/repos/a"]!!.copy(
                    status = dirtyStatus("feat", "src/A.kt").copy(ahead = 0),
                    branches = listOf(localFeat),
                )
            controller.refresh(manual = true)
            advanceUntilIdle()
            gateway.createPrOverride = { path ->
                val cur = gateway.repos[normalizeGitRepoPath(path)]!!
                gateway.repos[normalizeGitRepoPath(path)] = cur.copy(branches = listOf(localFeat, remoteFeat))
                throw GitOperationException("gh pr create failed after push -u", 400)
            }
            controller.requestCreatePr()
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)
            assertTrue(
                controller.state.receipt!!
                    .message
                    .contains("push -u"),
            )

            // Untracked branch 0 -> 0 even WITHOUT visible remote branch stays Unconfirmed (no upstream field in status).
            gateway.repos["/repos/a"] =
                gateway.repos["/repos/a"]!!.copy(
                    status = dirtyStatus("feat", "src/A.kt").copy(ahead = 0),
                    branches = listOf(localFeat),
                )
            controller.refresh(manual = true)
            advanceUntilIdle()
            gateway.createPrOverride = { throw GitOperationException("gh pr create failed", 400) }
            controller.requestCreatePr()
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)
            assertTrue(
                controller.state.receipt!!
                    .message
                    .contains("0 → 0"),
            )

            // Failed ship-info on HTTP 400 stays Unconfirmed & locked (never declares "not pushed").
            gateway.repos["/repos/a"] =
                gateway.repos["/repos/a"]!!.copy(
                    status = dirtyStatus("feat", "src/A.kt").copy(ahead = 1),
                    branches = listOf(localFeat, remoteFeat),
                )
            controller.refresh(manual = true)
            advanceUntilIdle()
            gateway.shipOverride = { throw GitOperationException("ship info timeout", 503) }
            gateway.createPrOverride = { throw GitOperationException("bad base branch", 400) }
            controller.requestCreatePr()
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
            assertTrue(controller.state.needsReconciliation)
            assertTrue(
                controller.state.receipt!!
                    .message
                    .contains("未能读取最新 PR 状态"),
            )

            // Tracked branch with same repo/branch/HEAD, valid ship-info (no PR), and ahead unchanged (1 -> 1) returns Refused.
            gateway.shipOverride = null
            controller.refresh(manual = true)
            advanceUntilIdle()
            gateway.createPrOverride = { throw GitOperationException("bad base branch", 400) }
            controller.requestCreatePr()
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            assertTrue(controller.state.receipt is TaskReceipt.Refused)
            assertFalse(controller.state.needsReconciliation)
        }

    @Test
    fun diffCacheEnforcesLruAndByteCapsAndDisposeCancelsWriteWithUnconfirmedNotice() =
        runTest {
            var cache: Map<String, String> = emptyMap()
            for (i in 1..10) {
                cache = putBoundedDiffCache(cache, "k$i", "v$i", maxEntries = 8, maxBytes = 64)
            }
            assertEquals(8, cache.size)
            assertFalse("k1" in cache)
            assertFalse("k2" in cache)
            assertTrue("k10" in cache)

            // Oversized single entry is not stored and evicts nothing else.
            val unchanged = putBoundedDiffCache(cache, "huge", "x".repeat(65), maxEntries = 8, maxBytes = 64)
            assertEquals(cache.keys, unchanged.keys)

            // Refresh k3 then insert k11 -> k4 evicted instead of k3.
            val touched = putBoundedDiffCache(cache, "k3", "new", maxEntries = 8, maxBytes = 64)
            val after = putBoundedDiffCache(touched, "k11", "v11", maxEntries = 8, maxBytes = 64)
            assertTrue("k3" in after)
            assertFalse("k4" in after)

            val writeStarted = CompletableDeferred<Unit>()
            val writeGate = CompletableDeferred<Boolean>()
            val gateway =
                FakeGateway(
                    defaultCwd = "/repos/a",
                    repos =
                        linkedMapOf(
                            "/repos/a" to
                                RepoFixture(
                                    path = "/repos/a",
                                    headSha = "sha-a",
                                    status = dirtyStatus("feat", "src/A.kt"),
                                    uncommitted = GitReviewFileList(emptyList(), null),
                                ),
                        ),
                )
            gateway.pushOverride = {
                writeStarted.complete(Unit)
                writeGate.await()
            }
            val controller = GitReviewController(gateway, FakeAccess(), this)
            controller.initialLoad()
            advanceUntilIdle()

            controller.requestPush()
            controller.confirmPendingAction(controller.state.pendingAction!!)
            advanceUntilIdle()
            writeStarted.await()

            controller.dispose()
            assertTrue(controller.state.needsReconciliation)
            assertTrue(controller.state.receipt is TaskReceipt.Unconfirmed)
        }
}
