package app.hermes.android

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.net.URI
import java.util.Locale

private const val GIT_STATUS_FILES_CAP = 200
internal const val MAX_GIT_DIFF_CACHE_ENTRIES = 8
internal const val MAX_GIT_DIFF_CACHE_BYTES = 8 * 1024 * 1024
private val githubPrNumberRegex = Regex("/(?:pull|pulls)/([0-9]+)(?:[/?#]|$)")
private val githubPrHostRepoRegex = Regex("^(.*?)/(?:pull|pulls)/[0-9]+/?$")

private fun normalizePrUrl(rawUrl: String): String? {
    val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
    if (scheme != "http" && scheme != "https") return null
    val host = uri.host?.lowercase(Locale.ROOT)?.takeIf(String::isNotBlank) ?: return null
    val port = if (uri.port > 0) ":${uri.port}" else ""
    val path = uri.rawPath.orEmpty().trimEnd('/')
    return "$scheme://$host$port$path"
}

private fun extractPrNumber(rawUrl: String): Int? =
    githubPrNumberRegex
        .find(rawUrl.trim())
        ?.groupValues
        ?.getOrNull(1)
        ?.toIntOrNull()

private fun extractPrHostAndRepo(rawUrl: String): String? {
    val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return null
    val host = uri.host?.lowercase(Locale.ROOT)?.takeIf(String::isNotBlank) ?: return null
    val port = if (uri.port > 0) ":${uri.port}" else ""
    val path = uri.rawPath.orEmpty()
    val repoPrefix =
        githubPrHostRepoRegex
            .find(path)
            ?.groupValues
            ?.getOrNull(1)
            ?.trimEnd('/')
            ?: return null
    return "$host$port$repoPrefix"
}

internal fun matchesCreatedPr(
    expectedPrUrl: String?,
    actualPr: GitBranchPrSummary?,
): Boolean {
    if (expectedPrUrl.isNullOrBlank() || actualPr == null) return false
    val expected = normalizePrUrl(expectedPrUrl) ?: return false
    val actual = normalizePrUrl(actualPr.url)
    if (actual != null && actual == expected) return true
    val expectedNum = extractPrNumber(expectedPrUrl) ?: return false
    if (actualPr.number != expectedNum) return false
    val expectedHostRepo = extractPrHostAndRepo(expectedPrUrl) ?: return false
    val actualHostRepo = extractPrHostAndRepo(actualPr.url) ?: return false
    return expectedHostRepo == actualHostRepo
}

internal enum class GitReviewSection(
    val label: String,
) {
    STATUS("仓库状态"),
    FILES("变更列表"),
    BRANCHES("分支列表"),
    BASE_BRANCHES("基线分支"),
    WORKTREES("工作树"),
    SHIP("PR 状态"),
    GH_AUTH("GitHub CLI"),
    PRS("关联 PR"),
}

internal sealed interface GitDiffLoadState {
    data object Loading : GitDiffLoadState

    @Immutable
    data class Loaded(
        val rawDiff: String,
    ) : GitDiffLoadState

    @Immutable
    data class Failed(
        val message: String,
    ) : GitDiffLoadState
}

internal enum class GitLastTurnState {
    UNAVAILABLE,
    CLIENT_BASELINE,
    SERVER_BASELINE,
}

@Immutable
internal data class GitActionTarget(
    val ownerKey: String,
    val serverLabel: String,
    val repoPath: String,
    val repoLabel: String,
    val worktreeLabel: String,
    val branch: String?,
    val detached: Boolean,
    val headSha: String?,
    val statusSignature: String,
    val scope: GitReviewScope,
    val refreshEpoch: Long,
) {
    val branchDisplay: String
        get() =
            when {
                detached -> "HEAD (游离)"
                !branch.isNullOrBlank() -> branch
                else -> "HEAD"
            }

    val targetSummary: String
        get() = "$serverLabel · ${repoLabel.ifBlank { repoPath }} · $worktreeLabel · $branchDisplay"
}

internal sealed interface GitPendingAction {
    val target: GitActionTarget

    @Immutable
    data class RevertFile(
        override val target: GitActionTarget,
        val file: String,
        val staged: Boolean,
        val status: String,
        val origin: GitEditOrigin? = null,
        val fromLastTurn: Boolean = false,
        val hasStagedChanges: Boolean = staged,
        val hasUnstagedChanges: Boolean = !staged,
    ) : GitPendingAction

    @Immutable
    data class RevertAll(
        override val target: GitActionTarget,
        val stagedCount: Int,
        val unstagedCount: Int,
        val untrackedCount: Int,
    ) : GitPendingAction

    @Immutable
    data class Push(
        override val target: GitActionTarget,
        val ahead: Int,
    ) : GitPendingAction

    @Immutable
    data class CreatePr(
        override val target: GitActionTarget,
        val ahead: Int,
    ) : GitPendingAction

    @Immutable
    data class SwitchBranch(
        override val target: GitActionTarget,
        val branch: String,
        val dirtyCount: Int,
    ) : GitPendingAction

    @Immutable
    data class SwitchToWorktreeForBranch(
        override val target: GitActionTarget,
        val branch: String,
        val worktreePath: String,
    ) : GitPendingAction

    @Immutable
    data class RemoveWorktree(
        override val target: GitActionTarget,
        val worktreePath: String,
        val branch: String?,
        val isActiveWorktree: Boolean,
        val force: Boolean = false,
    ) : GitPendingAction

    @Immutable
    data class AddWorktreeForceDisk(
        override val target: GitActionTarget,
        val name: String?,
        val branch: String?,
        val base: String?,
        val existingBranch: String?,
        val lowDisk: GitWorktreeAddResult.LowDisk,
    ) : GitPendingAction
}

internal data class GitTurnBaselineInput(
    val snapshot: GitTurnSnapshot?,
    val agentTouchedPaths: Set<String> = emptySet(),
)

internal interface GitReviewAccess {
    val serverLabel: String
    val profile: String
    val profileLabel: String
    val ownerKey: String

    fun isAuthorized(): Boolean

    fun currentRouteEpoch(): Long = 0L

    fun readBlockMessage(
        manual: Boolean,
        repoPath: String? = null,
    ): String? = null

    fun prListReadBlockMessage(
        manual: Boolean,
        repoPath: String,
    ): String? = null

    fun writeBlockMessage(repoPath: String? = null): String? = null

    fun onUnauthorized()
}

internal fun checkGitRestReadBlockMessage(
    services: ServiceAvailability,
    route: String,
    method: String,
    manual: Boolean,
    repoPath: String?,
): String? {
    val scope = repoPath?.trim()?.takeIf(String::isNotEmpty)?.let { ServiceScope.of(normalizeGitRepoPath(it)) }
    val target = services.rest(route, method, null, scope)
    if (!services.mayRead(target, manual = manual)) {
        return gitServiceIssueMessage(services.state(target).issue, isWrite = false)
    }
    return null
}

internal class TaskAccessGitReviewAccess(
    private val api: Api,
    private val owner: TaskOwner,
    private val taskAccess: TaskAccess,
    override val serverLabel: String,
    override val profileLabel: String,
    private val notifyUnauthorized: (Int) -> Unit,
) : GitReviewAccess {
    override val profile: String = owner.profile
    override val ownerKey: String =
        taskKey(
            owner.server,
            owner.account,
            owner.login.toString(),
            owner.authentication.toString(),
            owner.profile,
            owner.grant.toString(),
        )

    @Volatile
    private var notifiedUnauthorized = false

    override fun isAuthorized(): Boolean = taskAccess.active && taskAccess.retains(owner) && owner.matches(api)

    override fun currentRouteEpoch(): Long = if (api.services.instancePath == ServicePath.LOOPBACK) 0L else api.services.routeEpoch

    override fun readBlockMessage(
        manual: Boolean,
        repoPath: String?,
    ): String? {
        if (!isAuthorized()) return GIT_REVOKED_MESSAGE
        return checkGitRestReadBlockMessage(api.services, "/api/git/status", "GET", manual, repoPath)
    }

    override fun prListReadBlockMessage(
        manual: Boolean,
        repoPath: String,
    ): String? {
        if (!isAuthorized()) return GIT_REVOKED_MESSAGE
        return checkGitRestReadBlockMessage(api.services, "/api/git/review/pr-list", "POST", manual, repoPath)
    }

    override fun writeBlockMessage(repoPath: String?): String? {
        if (!isAuthorized()) return GIT_REVOKED_MESSAGE
        val isLoopback = api.services.instancePath == ServicePath.LOOPBACK
        if (!isLoopback && api.services.network.disconnected) {
            return "当前网络已断开，无法执行 Git 写操作；网络恢复后不会自动重发。"
        }
        val scope = repoPath?.trim()?.takeIf(String::isNotEmpty)?.let { ServiceScope.of(normalizeGitRepoPath(it)) }
        val state = api.services.state(api.services.rest("/api/git/review/commit", "POST", null, scope))
        return when (state.issue) {
            ServiceIssue.OFFLINE -> if (isLoopback) null else gitServiceIssueMessage(state.issue, isWrite = true)
            ServiceIssue.APP_RESTRICTED,
            ServiceIssue.AUTHENTICATION,
            ServiceIssue.PERMISSION,
            ServiceIssue.UNSUPPORTED,
            -> gitServiceIssueMessage(state.issue, isWrite = true)
            else -> null
        }
    }

    override fun onUnauthorized() {
        if (notifiedUnauthorized) return
        notifiedUnauthorized = true
        notifyUnauthorized(owner.login)
    }
}

internal fun gitServiceIssueMessage(
    issue: ServiceIssue?,
    isWrite: Boolean,
): String =
    when (issue) {
        ServiceIssue.OFFLINE ->
            if (isWrite) "当前离线，无法执行写操作；恢复后不会自动重发。" else "当前离线，请联网后手动刷新。"
        ServiceIssue.APP_RESTRICTED -> "系统限制了应用网络访问，请在系统设置中检查。"
        ServiceIssue.CAPTIVE_PORTAL -> "当前网络需要认证后才能访问服务器。"
        ServiceIssue.AUTHENTICATION -> "登录状态已失效，请重新登录后再操作。"
        ServiceIssue.PERMISSION -> "当前账号无权访问此 Git 仓库。"
        ServiceIssue.UNSUPPORTED -> "当前服务器暂不支持该 Git 接口。"
        ServiceIssue.RATE_LIMITED -> "请求过于频繁，请稍后手动重试。"
        ServiceIssue.TLS -> "服务器安全证书校验失败。"
        ServiceIssue.DNS, ServiceIssue.CONNECTION -> "无法连接到远端 Hermes 服务器。"
        ServiceIssue.TIMEOUT -> "服务器响应超时，请稍后手动刷新。"
        else -> if (isWrite) "服务暂不可用，操作未发送。" else "暂时无法读取 Git 状态，请稍后刷新。"
    }

internal interface GitReviewGateway {
    suspend fun getDefaultWorkspace(profile: String?): GitWorkspaceDefault

    suspend fun discoverGitRoot(
        path: String,
        profile: String?,
    ): String?

    suspend fun getStatus(path: String): GitRepoStatus?

    suspend fun revParse(
        path: String,
        ref: String? = "HEAD",
    ): String?

    suspend fun listReviewFiles(
        path: String,
        scope: GitReviewScope,
        base: String? = null,
    ): GitReviewFileList

    suspend fun getReviewDiff(
        path: String,
        file: String,
        scope: GitReviewScope,
        base: String? = null,
        staged: Boolean = false,
    ): String

    suspend fun getCommitContext(path: String): GitCommitContext

    suspend fun listBranches(path: String): List<GitBranchInfo>

    suspend fun listBaseBranches(path: String): List<GitBaseBranchInfo>

    suspend fun listWorktrees(path: String): List<GitWorktreeEntry>

    suspend fun getShipInfo(path: String): GitShipInfo

    suspend fun getGhAuthStatus(refresh: Boolean = false): GitGhAuthStatus

    suspend fun listPrs(
        path: String,
        branches: List<String> = emptyList(),
        numbers: List<Int> = emptyList(),
    ): GitPrListResult

    suspend fun stage(
        path: String,
        file: String? = null,
    ): Boolean

    suspend fun unstage(
        path: String,
        file: String? = null,
    ): Boolean

    suspend fun revert(
        path: String,
        file: String? = null,
    ): Boolean

    suspend fun commit(
        path: String,
        message: String,
        push: Boolean = false,
    ): Boolean

    suspend fun push(path: String): Boolean

    suspend fun createPr(path: String): GitCreatedPr

    suspend fun switchBranch(
        path: String,
        branch: String,
    ): String

    suspend fun addWorktree(
        path: String,
        name: String? = null,
        branch: String? = null,
        base: String? = null,
        existingBranch: String? = null,
        ignoreDiskSpace: Boolean = false,
    ): GitWorktreeAddResult

    suspend fun removeWorktree(
        path: String,
        worktreePath: String,
        force: Boolean = false,
    ): String
}

internal class GitClientReviewGateway(
    private val client: GitClient,
) : GitReviewGateway {
    override suspend fun getDefaultWorkspace(profile: String?) = client.getDefaultWorkspace(profile)

    override suspend fun discoverGitRoot(
        path: String,
        profile: String?,
    ) = client.discoverGitRoot(path, profile)

    override suspend fun getStatus(path: String) = client.getStatus(path)

    override suspend fun revParse(
        path: String,
        ref: String?,
    ) = client.revParse(path, ref)

    override suspend fun listReviewFiles(
        path: String,
        scope: GitReviewScope,
        base: String?,
    ) = client.listReviewFiles(path, scope, base)

    override suspend fun getReviewDiff(
        path: String,
        file: String,
        scope: GitReviewScope,
        base: String?,
        staged: Boolean,
    ) = client.getReviewDiff(path, file, scope, base, staged)

    override suspend fun getCommitContext(path: String) = client.getCommitContext(path)

    override suspend fun listBranches(path: String) = client.listBranches(path)

    override suspend fun listBaseBranches(path: String) = client.listBaseBranches(path)

    override suspend fun listWorktrees(path: String) = client.listWorktrees(path)

    override suspend fun getShipInfo(path: String) = client.getShipInfo(path)

    override suspend fun getGhAuthStatus(refresh: Boolean) = client.getGhAuthStatus(refresh)

    override suspend fun listPrs(
        path: String,
        branches: List<String>,
        numbers: List<Int>,
    ) = client.listPrs(path, branches, numbers)

    override suspend fun stage(
        path: String,
        file: String?,
    ) = client.stage(path, file)

    override suspend fun unstage(
        path: String,
        file: String?,
    ) = client.unstage(path, file)

    override suspend fun revert(
        path: String,
        file: String?,
    ) = client.revert(path, file)

    override suspend fun commit(
        path: String,
        message: String,
        push: Boolean,
    ) = client.commit(path, message, push)

    override suspend fun push(path: String) = client.push(path)

    override suspend fun createPr(path: String) = client.createPr(path)

    override suspend fun switchBranch(
        path: String,
        branch: String,
    ) = client.switchBranch(path, branch)

    override suspend fun addWorktree(
        path: String,
        name: String?,
        branch: String?,
        base: String?,
        existingBranch: String?,
        ignoreDiskSpace: Boolean,
    ) = client.addWorktree(path, name, branch, base, existingBranch, ignoreDiskSpace)

    override suspend fun removeWorktree(
        path: String,
        worktreePath: String,
        force: Boolean,
    ) = client.removeWorktree(path, worktreePath, force)
}

internal const val GIT_REVOKED_MESSAGE = "账号或访问权限已变化，请重新打开 Git 审查。"

internal fun isGitWorkspaceDirty(status: GitRepoStatus?): Boolean =
    status != null &&
        (status.changed > 0 || status.staged > 0 || status.unstaged > 0 || status.untracked > 0 || status.conflicted > 0)

internal fun gitStatusSignature(status: GitRepoStatus?): String {
    if (status == null) return "none"
    val fileDigest =
        status.files
            .sortedBy { it.path }
            .joinToString(";") { f ->
                "${f.path}:${if (f.staged) 1 else 0}${if (f.unstaged) 1 else 0}${if (f.untracked) 1 else 0}${if (f.conflicted) 1 else 0}"
            }
    return taskKey(
        status.branch,
        status.detached.toString(),
        status.ahead.toString(),
        status.behind.toString(),
        status.staged.toString(),
        status.unstaged.toString(),
        status.untracked.toString(),
        status.conflicted.toString(),
        status.changed.toString(),
        status.added.toString(),
        status.removed.toString(),
        fileDigest,
    )
}

private fun buildDiffRevision(
    headSha: String?,
    statusSignature: String,
    reviewBase: String?,
    scope: GitReviewScope,
): String = taskKey(headSha, statusSignature, reviewBase, scope.wireValue)

private data class InFlightWriteTicket(
    val target: GitActionTarget,
    val routeEpoch: Long,
)

private data class ReviewListResolution(
    val files: List<GitReviewFile>,
    val reviewBase: String?,
    val lastTurnState: GitLastTurnState,
    val lastTurnNotice: String?,
    val lastTurnClassified: List<GitTurnClassifiedFile>,
    val filesError: String?,
)

@Stable
internal class GitReviewController(
    private val gateway: GitReviewGateway,
    private val access: GitReviewAccess,
    private val scope: CoroutineScope,
    private val baselineProvider: (repoPath: String) -> GitTurnBaselineInput? = { null },
    private val initialRepos: List<GitDiscoveredRepo> = emptyList(),
    private val onOpenPrUrl: (String) -> Unit = {},
) {
    var state by mutableStateOf(
        GitReviewUiState(
            serverLabel = access.serverLabel,
            profileLabel = access.profileLabel,
            ownerKey = access.ownerKey,
            scope = GitReviewScope.UNCOMMITTED,
            discoveredRepos = initialRepos,
            loading = false,
        ),
    )
        private set

    private var loadEpoch: Long = 0L
    private var completedRefreshEpoch: Long = 0L
    private var refreshJob: Job? = null
    private var auxiliaryJob: Job? = null
    private var branchesJob: Job? = null
    private var baseBranchesJob: Job? = null
    private val diffJobs = LinkedHashMap<String, Job>()
    private var commitMessageJob: Job? = null
    private var writeJob: Job? = null
    private var commitDialogTarget: GitActionTarget? = null
    private var userExplicitlySelectedScope: Boolean = false
    private val rememberedRepos =
        LinkedHashMap<String, GitDiscoveredRepo>().apply {
            initialRepos.forEach { put(normalizeGitRepoPath(it.root), it) }
        }

    // Thread-safe atomic mirrors read by OkHttp NativeWriteGuard on background threads.
    @Volatile
    private var inFlightWriteTicket: InFlightWriteTicket? = null

    @Volatile
    private var revokedFlag: Boolean = false

    @Volatile
    private var currentTargetSnapshot: GitActionTarget? = null

    /** Safe to call from OkHttp network interceptors; never touches Compose SnapshotState. */
    fun verifyInFlightWriteAllowed(): Boolean {
        val ticket = inFlightWriteTicket ?: return false
        if (revokedFlag || !access.isAuthorized()) return false
        if (access.currentRouteEpoch() != ticket.routeEpoch) return false
        return currentTargetSnapshot == ticket.target
    }

    fun recheckAuthorization(): Boolean {
        if (state.authorizationRevoked || revokedFlag) return false
        if (!access.isAuthorized()) {
            revokeAccess(notifyHost = false)
            return false
        }
        return true
    }

    fun initialLoad(preferredPath: String? = null) {
        if (!recheckAuthorization()) return
        launchRefresh(
            requestedPath = preferredPath?.trim()?.takeIf(String::isNotEmpty),
            requestedScope = null,
            manual = false,
            clearContextFirst = false,
        )
    }

    fun refresh(manual: Boolean = true) {
        if (!recheckAuthorization() || state.busyAction != null) return
        launchRefresh(
            requestedPath = state.repoPath.takeIf(String::isNotBlank),
            requestedScope = state.scope,
            manual = manual,
            clearContextFirst = false,
        )
    }

    fun selectScope(nextScope: GitReviewScope) {
        if (!recheckAuthorization() || state.busyAction != null) return
        if (nextScope == state.scope && state.repoPath.isNotBlank() && !state.loading) return
        userExplicitlySelectedScope = true
        cancelDiffAndDraftJobs()
        commitDialogTarget = null
        publishState(
            state.copy(
                scope = nextScope,
                expandedKeys = emptySet(),
                diffCache = emptyMap(),
                diffStates = emptyMap(),
                diffStagedOverrides = emptyMap(),
                pendingAction = null,
                lowDiskPrompt = null,
                commitDialogTarget = null,
                error = null,
            ),
        )
        launchRefresh(
            requestedPath = state.repoPath.takeIf(String::isNotBlank),
            requestedScope = nextScope,
            manual = true,
            clearContextFirst = false,
        )
    }

    fun selectRepo(repoPath: String) = switchWorkspacePath(repoPath, manual = true)

    fun selectWorktree(worktreePath: String) = switchWorkspacePath(worktreePath, manual = true)

    fun ensureBranchesLoaded(force: Boolean = false) {
        if (!recheckAuthorization()) return
        val repoPath = state.repoPath.takeIf(String::isNotBlank) ?: return
        if (state.isNonGitRepo) return
        if (!force && state.branches.isNotEmpty() && GitReviewSection.BRANCHES !in state.sectionErrors) return
        val expectedEpoch = loadEpoch
        branchesJob?.cancel()
        branchesJob =
            scope.launch {
                val outcome = safeCall { gateway.listBranches(repoPath) }
                if (handleOutcomeUnauthorized(outcome) || !recheckAuthorization() || expectedEpoch != loadEpoch) return@launch
                if (normalizeGitRepoPath(state.repoPath) != normalizeGitRepoPath(repoPath)) return@launch
                if (outcome.isSuccess) {
                    publishState(
                        state.copy(
                            branches = outcome.getOrNull().orEmpty(),
                            sectionErrors = state.sectionErrors - GitReviewSection.BRANCHES,
                        ),
                    )
                } else {
                    publishState(
                        state.copy(
                            sectionErrors = state.sectionErrors + (GitReviewSection.BRANCHES to outcome.errorMessage("分支列表读取失败")),
                        ),
                    )
                }
            }
    }

    fun ensureBaseBranchesLoaded(force: Boolean = false) {
        if (!recheckAuthorization()) return
        val repoPath = state.repoPath.takeIf(String::isNotBlank) ?: return
        if (state.isNonGitRepo) return
        if (!force && state.baseBranches.isNotEmpty() && GitReviewSection.BASE_BRANCHES !in state.sectionErrors) return
        val expectedEpoch = loadEpoch
        baseBranchesJob?.cancel()
        baseBranchesJob =
            scope.launch {
                val outcome = safeCall { gateway.listBaseBranches(repoPath) }
                if (handleOutcomeUnauthorized(outcome) || !recheckAuthorization() || expectedEpoch != loadEpoch) return@launch
                if (normalizeGitRepoPath(state.repoPath) != normalizeGitRepoPath(repoPath)) return@launch
                if (outcome.isSuccess) {
                    publishState(
                        state.copy(
                            baseBranches = outcome.getOrNull().orEmpty(),
                            sectionErrors = state.sectionErrors - GitReviewSection.BASE_BRANCHES,
                        ),
                    )
                } else {
                    publishState(
                        state.copy(
                            sectionErrors = state.sectionErrors + (GitReviewSection.BASE_BRANCHES to outcome.errorMessage("基线分支读取失败")),
                        ),
                    )
                }
            }
    }

    fun openPrUrl(url: String) {
        if (!recheckAuthorization()) return
        val clean = url.trim()
        if (!isAllowedExternalBrowserUrl(clean)) {
            emitRefused("PR 链接无效或非 HTTPS 地址，已阻止打开。")
            return
        }
        onOpenPrUrl(clean)
    }

    fun toggleFileExpanded(file: GitReviewFile) {
        if (!recheckAuthorization()) return
        val currentPath = state.repoPath
        if (currentPath.isBlank()) return
        val rowKey = gitReviewRowKey(state.scope, file, currentPath, state.diffRevision)
        if (rowKey in state.expandedKeys) {
            diffJobs.remove(diffCacheEntryKey(rowKey, true))?.cancel()
            diffJobs.remove(diffCacheEntryKey(rowKey, false))?.cancel()
            publishState(state.copy(expandedKeys = state.expandedKeys - rowKey))
            return
        }
        publishState(state.copy(expandedKeys = state.expandedKeys + rowKey))
        val stagedView = state.diffStagedOverrides[rowKey] ?: file.staged
        val diffKey = diffCacheEntryKey(rowKey, stagedView)
        val existing = state.diffStates[diffKey]
        if (existing !is GitDiffLoadState.Loaded && existing !is GitDiffLoadState.Loading) {
            loadFileDiffInternal(file = file, rowKey = rowKey, stagedView = stagedView, expectedEpoch = loadEpoch)
        }
    }

    fun switchFileDiffStage(
        file: GitReviewFile,
        viewStaged: Boolean,
    ) {
        if (!recheckAuthorization()) return
        val currentPath = state.repoPath
        if (currentPath.isBlank() || state.scope == GitReviewScope.BRANCH) return
        val rowKey = gitReviewRowKey(state.scope, file, currentPath, state.diffRevision)
        publishState(
            state.copy(
                expandedKeys = state.expandedKeys + rowKey,
                diffStagedOverrides = state.diffStagedOverrides + (rowKey to viewStaged),
            ),
        )
        val diffKey = diffCacheEntryKey(rowKey, viewStaged)
        val existing = state.diffStates[diffKey]
        if (existing !is GitDiffLoadState.Loaded && existing !is GitDiffLoadState.Loading) {
            loadFileDiffInternal(file = file, rowKey = rowKey, stagedView = viewStaged, expectedEpoch = loadEpoch)
        }
    }

    fun retryFileDiff(file: GitReviewFile) {
        if (!recheckAuthorization()) return
        val currentPath = state.repoPath
        if (currentPath.isBlank()) return
        val rowKey = gitReviewRowKey(state.scope, file, currentPath, state.diffRevision)
        val stagedView = state.diffStagedOverrides[rowKey] ?: file.staged
        publishState(state.copy(expandedKeys = state.expandedKeys + rowKey))
        loadFileDiffInternal(file = file, rowKey = rowKey, stagedView = stagedView, expectedEpoch = loadEpoch)
    }

    fun beginCommitDialog(): GitActionTarget? {
        if (!recheckAuthorization() || !canStartWriteAction(requireCleanReconciliation = true)) return null
        val target = currentActionTarget() ?: return null
        if (state.status?.detached == true) {
            emitRefused("当前处于游离 HEAD，请先切换到具体分支再提交。")
            return null
        }
        if (!isGitWorkspaceDirty(state.status)) {
            emitRefused("工作区没有可提交的修改。")
            return null
        }
        commitDialogTarget = target
        publishState(state.copy(commitDialogTarget = target, error = null))
        return target
    }

    fun dismissCommitDialog() {
        commitMessageJob?.cancel()
        commitMessageJob = null
        commitDialogTarget = null
        publishState(state.copy(commitDialogTarget = null, generatingCommitMessage = false))
    }

    fun updateDraftCommitMessage(message: String) {
        if (state.authorizationRevoked) return
        publishState(state.copy(draftCommitMessage = message))
    }

    fun generateCommitMessage() {
        if (!recheckAuthorization()) return
        val repoPath = state.repoPath.takeIf(String::isNotBlank) ?: return
        access.readBlockMessage(manual = true, repoPath = repoPath)?.let {
            emitRefused(it)
            return
        }
        val expectedEpoch = loadEpoch
        val expectedRevision = state.diffRevision
        commitMessageJob?.cancel()
        publishState(state.copy(generatingCommitMessage = true, error = null))
        commitMessageJob =
            scope.launch {
                try {
                    val context = gateway.getCommitContext(repoPath)
                    if (!recheckAuthorization() ||
                        expectedEpoch != loadEpoch ||
                        normalizeGitRepoPath(state.repoPath) != normalizeGitRepoPath(repoPath) ||
                        state.diffRevision != expectedRevision
                    ) {
                        return@launch
                    }
                    val filesForDraft = state.reviewFiles.ifEmpty { state.lastTurnClassified.map { it.file } }
                    val draft = generateDraftCommitMessage(context, filesForDraft)
                    publishState(state.copy(draftCommitMessage = draft, generatingCommitMessage = false))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (handleIfUnauthorized(error)) return@launch
                    if (expectedEpoch == loadEpoch && normalizeGitRepoPath(state.repoPath) == normalizeGitRepoPath(repoPath)) {
                        publishState(state.copy(generatingCommitMessage = false, error = error.message ?: "无法生成提交信息"))
                    }
                }
            }
    }

    fun submitCommit(
        expectedTarget: GitActionTarget?,
        message: String,
        push: Boolean,
    ) {
        if (!recheckAuthorization()) return
        val target = expectedTarget ?: commitDialogTarget
        if (target == null || target != currentActionTarget()) {
            commitDialogTarget = null
            publishState(state.copy(commitDialogTarget = null))
            emitRefused("工作区状态或目标仓库已变化，请核对后再提交。")
            return
        }
        val cleanMessage = message.trim()
        if (cleanMessage.isEmpty()) {
            emitRefused("提交信息不能为空。")
            return
        }
        commitDialogTarget = null
        publishState(state.copy(commitDialogTarget = null, draftCommitMessage = cleanMessage))
        val label = if (push) "提交并推送" else "提交"
        executeWrite(
            target = target,
            busyLabel = if (push) "正在提交并推送…" else "正在提交…",
            actionName = label,
            verifyAfterRefresh = { _, preHead, after, _, _ ->
                checkCommitAfterRefresh(preHead = preHead, push = push, after = after)
            },
            reconcileOnHttp400 = { error, _, _, preHead, after, _, _ ->
                reconcileCommitHttp400(error = error, preHead = preHead, push = push, after = after)
            },
            run = {
                val ok = gateway.commit(target.repoPath, cleanMessage, push)
                if (!ok) {
                    WriteOutcome.Unconfirmed("服务端未返回明确${label}确认，请刷新核对。")
                } else {
                    WriteOutcome.Confirmed(if (push) "已提交并推送到远端。" else "提交已完成。")
                }
            },
        )
    }

    fun stageFile(file: String?) = runFileIndexMutation(file, stage = true)

    fun unstageFile(file: String?) = runFileIndexMutation(file, stage = false)

    private fun runFileIndexMutation(
        file: String?,
        stage: Boolean,
    ) {
        if (!recheckAuthorization() || !canStartWriteAction(requireCleanReconciliation = true)) return
        if (!state.canMutateFiles) {
            emitRefused("当前视图为只读，请切换到“工作区”执行暂存或取消暂存。")
            return
        }
        val target = currentActionTarget() ?: return
        val verb = if (stage) "暂存" else "取消暂存"
        val actionName = if (file == null) "${verb}全部" else "$verb $file"
        executeWrite(
            target = target,
            busyLabel = "正在$verb…",
            actionName = actionName,
            verifyAfterRefresh = { _, _, after, _, expectedEpoch ->
                if (stage) {
                    checkStageAfterRefresh(target.repoPath, file, after, expectedEpoch)
                } else {
                    checkUnstageAfterRefresh(target.repoPath, file, after, expectedEpoch)
                }
            },
            reconcileOnHttp400 = { error, _, preStatusSig, _, after, _, _ ->
                reconcileStatusSignatureHttp400(actionName, error, preStatusSig, after)
            },
            run = {
                val ok = if (stage) gateway.stage(target.repoPath, file) else gateway.unstage(target.repoPath, file)
                if (!ok) {
                    WriteOutcome.Unconfirmed("服务端未返回明确${verb}确认，请刷新核对。")
                } else {
                    WriteOutcome.Confirmed(if (file == null) "已${verb}全部更改。" else "已$verb $file。")
                }
            },
        )
    }

    fun requestRevertFile(
        file: GitReviewFile,
        origin: GitEditOrigin? = null,
    ) {
        if (!recheckAuthorization() || !canStartWriteAction(requireCleanReconciliation = true)) return
        if (!state.canMutateFiles) {
            emitRefused("当前视图为只读（无可靠本地归因或分支对比），请切换到“工作区”核对后再撤销。")
            return
        }
        val target = currentActionTarget() ?: return
        val normFile = normalizeGitFilePath(file.path)
        val statusEntry = state.status?.files?.firstOrNull { normalizeGitFilePath(it.path) == normFile }
        val hasStaged = file.staged || statusEntry?.staged == true
        val hasUnstaged = !file.staged || statusEntry?.unstaged == true || statusEntry?.untracked == true
        publishState(
            state.copy(
                pendingAction =
                    GitPendingAction.RevertFile(
                        target = target,
                        file = file.path,
                        staged = file.staged,
                        status = file.status,
                        origin = origin,
                        fromLastTurn = state.scope == GitReviewScope.LAST_TURN,
                        hasStagedChanges = hasStaged,
                        hasUnstagedChanges = hasUnstaged,
                    ),
                error = null,
            ),
        )
    }

    fun requestRevertAll() {
        if (!recheckAuthorization() || !canStartWriteAction(requireCleanReconciliation = true)) return
        if (state.scope != GitReviewScope.UNCOMMITTED) {
            emitRefused("为防止误清原有改动，请在“工作区”视图核对后再执行撤销全部。")
            return
        }
        val status = state.status
        if (!isGitWorkspaceDirty(status)) {
            emitRefused("工作区干净，没有可撤销的更改。")
            return
        }
        val target = currentActionTarget() ?: return
        publishState(
            state.copy(
                pendingAction =
                    GitPendingAction.RevertAll(
                        target = target,
                        stagedCount = status?.staged ?: 0,
                        unstagedCount = status?.unstaged ?: 0,
                        untrackedCount = status?.untracked ?: 0,
                    ),
                error = null,
            ),
        )
    }

    fun requestPush() {
        if (!recheckAuthorization() || !canStartWriteAction(requireCleanReconciliation = true)) return
        val status = state.status
        if (status == null || status.detached || status.branch.isNullOrBlank()) {
            emitRefused("当前处于游离 HEAD 或未检测到分支，无法推送。")
            return
        }
        val target = currentActionTarget() ?: return
        publishState(state.copy(pendingAction = GitPendingAction.Push(target = target, ahead = status.ahead), error = null))
    }

    fun requestCreatePr() {
        if (!recheckAuthorization() || !canStartWriteAction(requireCleanReconciliation = true)) return
        val status = state.status
        if (status == null || status.detached || status.branch.isNullOrBlank()) {
            emitRefused("当前处于游离 HEAD 或未检测到分支，无法创建 PR。")
            return
        }
        val target = currentActionTarget() ?: return
        publishState(state.copy(pendingAction = GitPendingAction.CreatePr(target = target, ahead = status.ahead), error = null))
    }

    fun requestSwitchBranch(branch: GitBranchInfo) {
        if (!recheckAuthorization() || !canStartWriteAction(requireCleanReconciliation = true)) return
        val status = state.status
        if (status != null && !status.detached && status.branch == branch.name) {
            publishState(state.copy(notice = "当前已在分支 ${branch.name}。", receipt = TaskReceipt.Completed("当前已在分支 ${branch.name}。")))
            return
        }
        val target = currentActionTarget() ?: return
        val wt = branch.worktreePath?.trim()?.takeIf(String::isNotEmpty)
        if (wt != null && normalizeGitRepoPath(wt) != normalizeGitRepoPath(target.repoPath)) {
            publishState(
                state.copy(
                    pendingAction = GitPendingAction.SwitchToWorktreeForBranch(target = target, branch = branch.name, worktreePath = wt),
                    error = null,
                ),
            )
            return
        }
        val dirtyCount =
            if (status == null) 0 else (status.staged + status.unstaged + status.untracked).coerceAtLeast(status.changed)
        if (dirtyCount > 0) {
            publishState(
                state.copy(
                    pendingAction = GitPendingAction.SwitchBranch(target = target, branch = branch.name, dirtyCount = dirtyCount),
                    error = null,
                ),
            )
            return
        }
        executeSwitchBranch(target, branch.name)
    }

    fun requestAddWorktree(
        name: String?,
        branch: String?,
        base: String?,
        existingBranch: String?,
    ) {
        if (!recheckAuthorization() || !canStartWriteAction(requireCleanReconciliation = true)) return
        val target = currentActionTarget() ?: return
        executeAddWorktree(
            target = target,
            name = name?.trim()?.ifEmpty { null },
            branch = branch?.trim()?.ifEmpty { null },
            base = base?.trim()?.ifEmpty { null },
            existingBranch = existingBranch?.trim()?.ifEmpty { null },
            ignoreDiskSpace = false,
        )
    }

    fun requestRemoveWorktree(worktreePath: String) {
        if (!recheckAuthorization() || !canStartWriteAction(requireCleanReconciliation = true)) return
        val clean = worktreePath.trim()
        if (clean.isEmpty()) return
        val target = currentActionTarget() ?: return
        val entry = state.worktrees.firstOrNull { normalizeGitRepoPath(it.path) == normalizeGitRepoPath(clean) }
        if (entry?.isMain == true) {
            emitRefused("不能移除主工作树。")
            return
        }
        val isActive = normalizeGitRepoPath(clean) == normalizeGitRepoPath(target.repoPath)
        publishState(
            state.copy(
                pendingAction =
                    GitPendingAction.RemoveWorktree(
                        target = target,
                        worktreePath = clean,
                        branch = entry?.branch,
                        isActiveWorktree = isActive,
                        force = false,
                    ),
                error = null,
            ),
        )
    }

    fun updatePendingRemoveWorktreeForce(force: Boolean) {
        val current = state.pendingAction as? GitPendingAction.RemoveWorktree ?: return
        publishState(state.copy(pendingAction = current.copy(force = force)))
    }

    fun dismissPendingAction() {
        publishState(state.copy(pendingAction = null, lowDiskPrompt = null))
    }

    fun dismissReceipt() {
        // Never hide an unreconciled receipt while writes remain locked for reconciliation.
        if (state.needsReconciliation) return
        publishState(state.copy(receipt = null, error = null, notice = null))
    }

    fun confirmPendingAction(action: GitPendingAction) {
        if (!recheckAuthorization()) return
        if (state.pendingAction != action) {
            emitRefused("待确认操作已过期，请重新核对。")
            return
        }
        val current = currentActionTarget()
        if (current == null || current != action.target) {
            publishState(state.copy(pendingAction = null, lowDiskPrompt = null))
            emitRefused("目标工作区或状态已变化，已取消操作，请刷新核对。")
            return
        }
        publishState(state.copy(pendingAction = null, lowDiskPrompt = null))
        when (action) {
            is GitPendingAction.RevertFile ->
                executeWrite(
                    target = action.target,
                    busyLabel = "正在撤销 ${action.file}…",
                    actionName = "撤销 ${action.file}",
                    verifyAfterRefresh = { _, _, after, _, expectedEpoch ->
                        checkRevertFileAfterRefresh(action.target.repoPath, action.file, after, expectedEpoch)
                    },
                    reconcileOnHttp400 = { error, _, preStatusSig, _, after, _, _ ->
                        reconcileStatusSignatureHttp400("撤销 ${action.file}", error, preStatusSig, after)
                    },
                    run = {
                        val ok = gateway.revert(action.target.repoPath, action.file)
                        if (!ok) {
                            WriteOutcome.Unconfirmed("服务端未返回明确撤销确认，请刷新核对。")
                        } else {
                            WriteOutcome.Confirmed("已撤销 ${action.file} 的未提交修改。")
                        }
                    },
                )
            is GitPendingAction.RevertAll -> {
                if (action.target.scope != GitReviewScope.UNCOMMITTED) {
                    emitRefused("仅允许在工作区视图执行撤销全部。")
                    return
                }
                executeWrite(
                    target = action.target,
                    busyLabel = "正在撤销全部修改…",
                    actionName = "撤销全部修改",
                    verifyAfterRefresh = { _, _, after, _, _ -> checkRevertAllAfterRefresh(after) },
                    reconcileOnHttp400 = { error, _, preStatusSig, _, after, _, _ ->
                        reconcileStatusSignatureHttp400("撤销全部修改", error, preStatusSig, after)
                    },
                    run = {
                        val ok = gateway.revert(action.target.repoPath, null)
                        if (!ok) {
                            WriteOutcome.Unconfirmed("服务端未返回明确撤销确认，请刷新核对。")
                        } else {
                            WriteOutcome.Confirmed("已恢复当前工作树至 HEAD。")
                        }
                    },
                )
            }
            is GitPendingAction.Push ->
                executeWrite(
                    target = action.target,
                    busyLabel = "正在推送到远端…",
                    actionName = "推送分支 ${action.target.branchDisplay}",
                    verifyAfterRefresh = { preStatus, _, after, _, _ ->
                        checkPushAfterRefresh(preStatus, action.target.branchDisplay, after)
                    },
                    reconcileOnHttp400 = { error, preStatus, _, _, after, _, _ ->
                        reconcilePushHttp400(error, preStatus, after)
                    },
                    run = {
                        val ok = gateway.push(action.target.repoPath)
                        if (!ok) {
                            WriteOutcome.Unconfirmed("服务端未返回明确推送确认，请刷新核对。")
                        } else {
                            WriteOutcome.Confirmed("已推送分支 ${action.target.branchDisplay}。")
                        }
                    },
                )
            is GitPendingAction.CreatePr ->
                executeWrite(
                    target = action.target,
                    busyLabel = "正在创建 Pull Request…",
                    actionName = "创建 PR",
                    verifyAfterRefresh = { _, _, _, outcome, expectedEpoch ->
                        verifyCreatePrShipInfo(action.target.repoPath, outcome.prUrlToOpen, expectedEpoch)
                    },
                    reconcileOnHttp400 = { error, preStatus, _, preHead, after, expectedEpoch, preBranches ->
                        reconcileCreatePrHttp400(action.target.repoPath, error, preStatus, preHead, preBranches, after, expectedEpoch)
                    },
                    run = {
                        val url = gateway.createPr(action.target.repoPath).url.trim()
                        if (!isAllowedExternalBrowserUrl(url)) {
                            WriteOutcome.Unconfirmed("服务端未返回有效的 HTTPS PR 地址，请刷新核对是否已创建。")
                        } else {
                            WriteOutcome.Confirmed("已创建 PR。", prUrlToOpen = url)
                        }
                    },
                )
            is GitPendingAction.SwitchBranch -> executeSwitchBranch(action.target, action.branch)
            is GitPendingAction.SwitchToWorktreeForBranch -> selectWorktree(action.worktreePath)
            is GitPendingAction.RemoveWorktree -> executeRemoveWorktree(action)
            is GitPendingAction.AddWorktreeForceDisk ->
                executeAddWorktree(
                    target = action.target,
                    name = action.name,
                    branch = action.branch,
                    base = action.base,
                    existingBranch = action.existingBranch,
                    ignoreDiskSpace = true,
                )
        }
    }

    fun dispose() {
        val hadInFlightWrite = writeJob?.isActive == true || inFlightWriteTicket != null
        refreshJob?.cancel()
        refreshJob = null
        auxiliaryJob?.cancel()
        auxiliaryJob = null
        branchesJob?.cancel()
        branchesJob = null
        baseBranchesJob?.cancel()
        baseBranchesJob = null
        writeJob?.cancel()
        writeJob = null
        cancelDiffAndDraftJobs()
        inFlightWriteTicket = null
        commitDialogTarget = null
        if (hadInFlightWrite) {
            val msg = "页面已关闭，进行中的 Git 写操作可能已在服务端生效。返回后请手动刷新核对，系统不会自动重发。"
            publishState(
                state.copy(
                    busyAction = null,
                    needsReconciliation = true,
                    receipt = TaskReceipt.Unconfirmed(msg),
                    error = null,
                    notice = null,
                ),
            )
        }
    }

    private fun switchWorkspacePath(
        rawPath: String,
        manual: Boolean,
    ) {
        if (!recheckAuthorization() || state.busyAction != null) return
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) {
            emitRefused("仓库路径不能为空。")
            return
        }
        val samePath = normalizeGitRepoPath(trimmed) == normalizeGitRepoPath(state.repoPath)
        if (!samePath) userExplicitlySelectedScope = false
        launchRefresh(
            requestedPath = trimmed,
            requestedScope = if (samePath) state.scope else null,
            manual = manual,
            clearContextFirst = !samePath,
        )
    }

    private fun executeSwitchBranch(
        target: GitActionTarget,
        branch: String,
    ) {
        val expectedSanitized = sanitizeGitBranchInput(branch)
        executeWrite(
            target = target,
            busyLabel = "正在切换到 $branch…",
            actionName = "切换分支 $branch",
            clearContextOnNextPath = true,
            run = {
                val switched = gateway.switchBranch(target.repoPath, branch).trim()
                val matchesTarget =
                    switched.isNotEmpty() &&
                        (switched == branch.trim() || switched == expectedSanitized)
                if (!matchesTarget) {
                    WriteOutcome.Unconfirmed("服务端返回的分支「${switched.ifEmpty { "空" }}」与目标「$branch」不一致，请刷新核对。")
                } else {
                    WriteOutcome.Confirmed("已切换到分支 $switched。")
                }
            },
        )
    }

    private fun executeRemoveWorktree(action: GitPendingAction.RemoveWorktree) {
        val targetNorm = normalizeGitRepoPath(action.worktreePath)
        val fallbackPath =
            if (action.isActiveWorktree) {
                state.worktrees.firstOrNull { it.isMain && normalizeGitRepoPath(it.path) != targetNorm }?.path
                    ?: state.worktrees.firstOrNull { normalizeGitRepoPath(it.path) != targetNorm }?.path
            } else {
                action.target.repoPath
            }
        executeWrite(
            target = action.target,
            busyLabel = "正在移除工作树…",
            actionName = "移除工作树",
            nextRepoPathOnSuccess = { fallbackPath },
            clearContextOnNextPath = action.isActiveWorktree,
            run = {
                val removed = gateway.removeWorktree(action.target.repoPath, action.worktreePath, action.force).trim()
                if (removed.isEmpty() || normalizeGitRepoPath(removed) != targetNorm) {
                    WriteOutcome.Unconfirmed("服务端返回的移除路径与目标工作树不一致，请刷新核对。")
                } else if (action.isActiveWorktree) {
                    WriteOutcome.Confirmed("已移除当前工作树并切回主工作树。")
                } else {
                    WriteOutcome.Confirmed("已移除工作树 ${gitRepoDisplayLabel(removed)}。")
                }
            },
        )
    }

    private fun executeAddWorktree(
        target: GitActionTarget,
        name: String?,
        branch: String?,
        base: String?,
        existingBranch: String?,
        ignoreDiskSpace: Boolean,
    ) {
        var createdPath: String? = null
        executeWrite(
            target = target,
            busyLabel = "正在创建工作树…",
            actionName = "创建工作树",
            nextRepoPathOnSuccess = { createdPath ?: target.repoPath },
            clearContextOnNextPath = true,
            run = {
                when (val result = gateway.addWorktree(target.repoPath, name, branch, base, existingBranch, ignoreDiskSpace)) {
                    is GitWorktreeAddResult.LowDisk ->
                        WriteOutcome.NeedsLowDiskConfirm(
                            GitPendingAction.AddWorktreeForceDisk(
                                target = target,
                                name = name,
                                branch = branch,
                                base = base,
                                existingBranch = existingBranch,
                                lowDisk = result,
                            ),
                        )
                    is GitWorktreeAddResult.Created -> {
                        val path = result.path.trim()
                        val createdBranch = result.branch.trim()
                        if (path.isEmpty() || createdBranch.isEmpty()) {
                            WriteOutcome.Unconfirmed("服务端未返回完整的新工作树路径或分支，请刷新核对。")
                        } else {
                            createdPath = path
                            WriteOutcome.Confirmed("已创建并切换到工作树 ${gitRepoDisplayLabel(path)}（$createdBranch）。")
                        }
                    }
                }
            },
        )
    }

    private sealed interface WriteOutcome {
        data class Confirmed(
            val message: String,
            val prUrlToOpen: String? = null,
        ) : WriteOutcome

        data class Unconfirmed(
            val message: String,
        ) : WriteOutcome

        data class NeedsLowDiskConfirm(
            val action: GitPendingAction.AddWorktreeForceDisk,
        ) : WriteOutcome
    }

    private sealed interface PostWriteCheck {
        val clearCommitDraft: Boolean

        data class Verified(
            val message: String,
            override val clearCommitDraft: Boolean = false,
        ) : PostWriteCheck

        data class Mismatch(
            val message: String,
            override val clearCommitDraft: Boolean = false,
        ) : PostWriteCheck
    }

    private data class Http400ReconcileResult(
        val receipt: TaskReceipt,
        val clearCommitDraft: Boolean = false,
        val errorText: String? = null,
    )

    private fun isStatusFilesPossiblyTruncated(status: GitRepoStatus): Boolean =
        status.files.size >= GIT_STATUS_FILES_CAP || status.changed > status.files.size

    private suspend fun resolveUncommittedFilesForCheck(
        repoPath: String,
        after: GitReviewUiState,
        expectedEpoch: Long,
    ): List<GitReviewFile>? {
        if (after.scope == GitReviewScope.UNCOMMITTED && GitReviewSection.FILES !in after.sectionErrors) {
            return after.reviewFiles
        }
        val outcome = safeCall { gateway.listReviewFiles(repoPath, GitReviewScope.UNCOMMITTED) }
        if (handleOutcomeUnauthorized(outcome)) return null
        if (!recheckAuthorization() || expectedEpoch != loadEpoch) return null
        return outcome.getOrNull()?.files
    }

    private fun isUncommittedEvidenceTruncated(
        status: GitRepoStatus,
        uncommittedFiles: List<GitReviewFile>,
    ): Boolean {
        val distinctPaths = uncommittedFiles.mapTo(HashSet()) { normalizeGitFilePath(it.path) }.size
        return status.changed > distinctPaths
    }

    private suspend fun checkRevertFileAfterRefresh(
        repoPath: String,
        file: String,
        after: GitReviewUiState,
        expectedEpoch: Long,
    ): PostWriteCheck {
        val status = after.status ?: return PostWriteCheck.Mismatch("撤销后未能读取最新仓库状态，请核对文件 $file 是否已恢复。")
        val norm = normalizeGitFilePath(file)
        val statusEntry = status.files.firstOrNull { normalizeGitFilePath(it.path) == norm }
        val stillDirtyInStatus =
            statusEntry != null && (statusEntry.staged || statusEntry.unstaged || statusEntry.untracked || statusEntry.conflicted)
        if (stillDirtyInStatus) {
            return PostWriteCheck.Mismatch("服务端返回成功，但文件 $file 仍有未提交更改（可能为新增已暂存文件或撤销失败），请核对当前状态。")
        }
        val truncated = isStatusFilesPossiblyTruncated(status)
        if (statusEntry == null && (status.files.isEmpty() || truncated)) {
            val uncommitted =
                resolveUncommittedFilesForCheck(repoPath, after, expectedEpoch)
                    ?: return PostWriteCheck.Mismatch("撤销后未能读取完整未提交列表，无法确认文件 $file 是否已恢复，请刷新核对。")
            if (uncommitted.any { normalizeGitFilePath(it.path) == norm }) {
                return PostWriteCheck.Mismatch("服务端返回成功，但未提交列表中仍包含文件 $file（可能为撤销失败），请核对当前状态。")
            }
            if (truncated && isUncommittedEvidenceTruncated(status, uncommitted)) {
                return PostWriteCheck.Mismatch("变更文件较多，状态列表与未提交列表均不完整，无法确认文件 $file 是否已恢复，请刷新核对。")
            }
        }
        return PostWriteCheck.Verified("已撤销 $file 的未提交修改。")
    }

    private fun checkRevertAllAfterRefresh(after: GitReviewUiState): PostWriteCheck {
        val status = after.status ?: return PostWriteCheck.Mismatch("撤销后未能读取最新仓库状态，请刷新核对。")
        if (isGitWorkspaceDirty(status)) {
            val remaining = (status.staged + status.unstaged + status.untracked + status.conflicted).coerceAtLeast(status.changed)
            return PostWriteCheck.Mismatch("服务端返回成功，但工作区仍有 $remaining 处未提交更改（可能为新增已暂存文件或撤销失败），请核对当前状态。")
        }
        return PostWriteCheck.Verified("已恢复当前工作树至 HEAD。")
    }

    private suspend fun checkStageAfterRefresh(
        repoPath: String,
        file: String?,
        after: GitReviewUiState,
        expectedEpoch: Long,
    ): PostWriteCheck {
        val status = after.status ?: return PostWriteCheck.Mismatch("暂存后未能读取最新仓库状态，请刷新核对。")
        if (file == null) {
            return if (status.unstaged > 0 || status.untracked > 0) {
                PostWriteCheck.Mismatch("服务端返回暂存成功，但工作区仍有未暂存（${status.unstaged}）或未跟踪（${status.untracked}）文件，请核对当前状态。")
            } else {
                PostWriteCheck.Verified("已暂存全部更改。")
            }
        }
        val norm = normalizeGitFilePath(file)
        val entry = status.files.firstOrNull { normalizeGitFilePath(it.path) == norm }
        if (entry != null && (!entry.staged || entry.unstaged || entry.untracked)) {
            return PostWriteCheck.Mismatch("服务端返回暂存成功，但文件 $file 仍存在未暂存更改，请核对当前状态。")
        }
        val truncated = isStatusFilesPossiblyTruncated(status)
        if (entry == null && (status.files.isEmpty() || truncated)) {
            val uncommitted =
                resolveUncommittedFilesForCheck(repoPath, after, expectedEpoch)
                    ?: return PostWriteCheck.Mismatch("暂存后未能读取完整未提交列表，无法确认文件 $file 是否已暂存，请刷新核对。")
            if (uncommitted.any { normalizeGitFilePath(it.path) == norm && !it.staged }) {
                return PostWriteCheck.Mismatch("服务端返回暂存成功，但未提交列表中文件 $file 仍未暂存，请核对当前状态。")
            }
            if (truncated && isUncommittedEvidenceTruncated(status, uncommitted)) {
                return PostWriteCheck.Mismatch("变更文件较多，状态列表与未提交列表均不完整，无法确认文件 $file 是否已暂存，请刷新核对。")
            }
        }
        return PostWriteCheck.Verified("已暂存 $file。")
    }

    private suspend fun checkUnstageAfterRefresh(
        repoPath: String,
        file: String?,
        after: GitReviewUiState,
        expectedEpoch: Long,
    ): PostWriteCheck {
        val status = after.status ?: return PostWriteCheck.Mismatch("取消暂存后未能读取最新仓库状态，请刷新核对。")
        if (file == null) {
            return if (status.staged > 0) {
                PostWriteCheck.Mismatch("服务端返回取消暂存成功，但仍有 ${status.staged} 个已暂存文件，请核对当前状态。")
            } else {
                PostWriteCheck.Verified("已取消暂存全部更改。")
            }
        }
        val norm = normalizeGitFilePath(file)
        val entry = status.files.firstOrNull { normalizeGitFilePath(it.path) == norm }
        if (entry != null && entry.staged) {
            return PostWriteCheck.Mismatch("服务端返回取消暂存成功，但文件 $file 仍处于已暂存状态，请核对当前状态。")
        }
        val truncated = isStatusFilesPossiblyTruncated(status)
        if (entry == null && (status.files.isEmpty() || truncated)) {
            val uncommitted =
                resolveUncommittedFilesForCheck(repoPath, after, expectedEpoch)
                    ?: return PostWriteCheck.Mismatch("取消暂存后未能读取完整未提交列表，无法确认文件 $file 是否已取消暂存，请刷新核对。")
            if (uncommitted.any { normalizeGitFilePath(it.path) == norm && it.staged }) {
                return PostWriteCheck.Mismatch("服务端返回取消暂存成功，但未提交列表中文件 $file 仍处于已暂存状态，请核对当前状态。")
            }
            if (truncated && isUncommittedEvidenceTruncated(status, uncommitted)) {
                return PostWriteCheck.Mismatch("变更文件较多，状态列表与未提交列表均不完整，无法确认文件 $file 是否已取消暂存，请刷新核对。")
            }
        }
        return PostWriteCheck.Verified("已取消暂存 $file。")
    }

    private fun checkCommitAfterRefresh(
        preHead: String?,
        push: Boolean,
        after: GitReviewUiState,
    ): PostWriteCheck {
        val committed = after.headSha != null && after.headSha != preHead
        if (!committed) {
            val msg =
                if (push) {
                    "服务端返回成功，但未检测到新提交（HEAD 未变化），草稿已保留，请核对当前状态。"
                } else {
                    "服务端返回提交成功，但未检测到新提交（HEAD 未变化），草稿已保留，请核对当前状态。"
                }
            return PostWriteCheck.Mismatch(msg, clearCommitDraft = false)
        }
        if (!push) return PostWriteCheck.Verified("提交已完成。", clearCommitDraft = true)
        val ahead = after.status?.ahead
        return if (ahead == 0) {
            PostWriteCheck.Verified("已提交并推送到远端。", clearCommitDraft = true)
        } else {
            PostWriteCheck.Mismatch(
                "已在本地创建新提交，但尚未推送到远端（领先 ${ahead ?: "?"} 个提交），请核对后单独推送。",
                clearCommitDraft = true,
            )
        }
    }

    private fun checkPushAfterRefresh(
        preStatus: GitRepoStatus?,
        branchDisplay: String,
        after: GitReviewUiState,
    ): PostWriteCheck {
        val status = after.status ?: return PostWriteCheck.Mismatch("推送后未能读取最新仓库状态，请核对远端分支状态。")
        val aheadDecreased = preStatus != null && status.ahead < preStatus.ahead
        return if (status.ahead == 0 || aheadDecreased) {
            PostWriteCheck.Verified("已推送分支 $branchDisplay。")
        } else {
            PostWriteCheck.Mismatch("服务端返回推送成功，但本地仍领先远端 ${status.ahead} 个提交，请核对远端分支状态。")
        }
    }

    private suspend fun verifyCreatePrShipInfo(
        repoPath: String,
        expectedPrUrl: String?,
        expectedEpoch: Long,
    ): PostWriteCheck {
        val shipOutcome = safeCall { gateway.getShipInfo(repoPath) }
        if (handleOutcomeUnauthorized(shipOutcome)) {
            return PostWriteCheck.Mismatch(GIT_REVOKED_MESSAGE)
        }
        if (!recheckAuthorization() ||
            expectedEpoch != loadEpoch ||
            normalizeGitRepoPath(state.repoPath) != normalizeGitRepoPath(repoPath)
        ) {
            return PostWriteCheck.Mismatch("仓库或登录状态已变化，请刷新核对 PR 状态。")
        }
        val ship = shipOutcome.getOrNull()
        if (ship != null) {
            publishState(state.copy(shipInfo = ship, sectionErrors = state.sectionErrors - GitReviewSection.SHIP))
        }
        val actualPr = ship?.pr
        return if (actualPr != null && matchesCreatedPr(expectedPrUrl, actualPr)) {
            PostWriteCheck.Verified("已创建 PR #${actualPr.number}。")
        } else if (actualPr != null) {
            PostWriteCheck.Mismatch(
                "服务端返回了新 PR 地址，但当前分支状态仍指向 PR #${actualPr.number}，请核对远端 PR 列表。",
            )
        } else {
            PostWriteCheck.Mismatch("服务端返回了 PR 地址，但当前分支状态暂未反映该 PR，请核对远端 PR 列表。")
        }
    }

    private fun reconcileCommitHttp400(
        error: ApiException,
        preHead: String?,
        push: Boolean,
        after: GitReviewUiState,
    ): Http400ReconcileResult {
        val errorMsg = error.message?.takeIf(String::isNotBlank) ?: if (push) "提交并推送失败。" else "提交失败。"
        val committed = after.headSha != null && after.headSha != preHead
        if (committed) {
            val msg =
                if (push) {
                    "本地提交已创建，但推送失败：$errorMsg。无需重复提交，可直接核对后推送。"
                } else {
                    "操作返回 400，但检测到本地 HEAD 已前进，提交可能已生效，请核对：$errorMsg"
                }
            return Http400ReconcileResult(
                receipt = TaskReceipt.Unconfirmed(msg),
                clearCommitDraft = true,
                errorText = null,
            )
        }
        return Http400ReconcileResult(receipt = TaskReceipt.Refused(errorMsg), errorText = errorMsg)
    }

    private fun reconcilePushHttp400(
        error: ApiException,
        preStatus: GitRepoStatus?,
        after: GitReviewUiState,
    ): Http400ReconcileResult {
        val errorMsg = error.message?.takeIf(String::isNotBlank) ?: "推送失败。"
        val status = after.status
        val updated = status != null && (status.ahead == 0 || (preStatus != null && status.ahead < preStatus.ahead))
        return if (status != null && updated) {
            Http400ReconcileResult(
                receipt = TaskReceipt.Unconfirmed("推送请求返回 400，但刷新显示远端状态已更新（领先 ${status.ahead}），请核对：$errorMsg"),
                errorText = null,
            )
        } else {
            Http400ReconcileResult(receipt = TaskReceipt.Refused(errorMsg), errorText = errorMsg)
        }
    }

    private fun findRemoteBranchMatch(
        branches: List<GitBranchInfo>,
        branchName: String,
    ): GitBranchInfo? = branches.firstOrNull { it.isRemote && (it.name == branchName || it.name.endsWith("/$branchName")) }

    private suspend fun reconcileCreatePrHttp400(
        repoPath: String,
        error: ApiException,
        preStatus: GitRepoStatus?,
        preHead: String?,
        preBranches: List<GitBranchInfo>?,
        after: GitReviewUiState,
        expectedEpoch: Long,
    ): Http400ReconcileResult {
        val errorMsg = error.message?.takeIf(String::isNotBlank) ?: "创建 PR 失败。"
        val shipOutcome = safeCall { gateway.getShipInfo(repoPath) }
        if (handleOutcomeUnauthorized(shipOutcome)) {
            return Http400ReconcileResult(receipt = TaskReceipt.Refused(GIT_REVOKED_MESSAGE), errorText = GIT_REVOKED_MESSAGE)
        }
        val branchesOutcome = safeCall { gateway.listBranches(repoPath) }
        if (handleOutcomeUnauthorized(branchesOutcome)) {
            return Http400ReconcileResult(receipt = TaskReceipt.Refused(GIT_REVOKED_MESSAGE), errorText = GIT_REVOKED_MESSAGE)
        }
        if (!recheckAuthorization() ||
            expectedEpoch != loadEpoch ||
            normalizeGitRepoPath(state.repoPath) != normalizeGitRepoPath(repoPath)
        ) {
            return Http400ReconcileResult(
                receipt = TaskReceipt.Unconfirmed("仓库或登录状态已变化，未能确认 PR 状态，请刷新核对：$errorMsg"),
                errorText = null,
            )
        }
        val ship = shipOutcome.getOrNull()
        val afterBranches = branchesOutcome.getOrNull()
        val nextErrors = LinkedHashMap(state.sectionErrors)
        if (ship != null) nextErrors.remove(GitReviewSection.SHIP)
        if (afterBranches != null) nextErrors.remove(GitReviewSection.BRANCHES)
        if (ship != null || afterBranches != null) {
            publishState(
                state.copy(
                    shipInfo = ship ?: state.shipInfo,
                    branches = afterBranches ?: state.branches,
                    sectionErrors = nextErrors,
                ),
            )
        }
        val afterStatus = after.status
        val preAhead = preStatus?.ahead
        val afterAhead = afterStatus?.ahead
        val branchName = afterStatus?.branch
        val existingPr = ship?.pr
        val preRemoteMatch =
            if (!branchName.isNullOrBlank() && preBranches != null) {
                findRemoteBranchMatch(preBranches, branchName)
            } else {
                null
            }
        val afterRemoteMatch =
            if (!branchName.isNullOrBlank() && afterBranches != null) {
                findRemoteBranchMatch(afterBranches, branchName)
            } else {
                null
            }
        // Upstream web_git.py:255-276,457-463,612-630 may `push -u` before PR creation (leaving ahead 0 -> 0).
        // Never infer "not pushed" from unchanged ahead or failed ship-info, and never assert "pushed" solely from ahead shrinking.
        return when {
            existingPr != null && preAhead != null && afterAhead != null && afterAhead < preAhead -> {
                val msg =
                    "创建 PR 返回 400，刷新显示领先数由 $preAhead 变为 $afterAhead（可能已发生推送），" +
                        "且当前分支已存在 PR #${existingPr.number}（${existingPr.state}），请核对：$errorMsg"
                Http400ReconcileResult(receipt = TaskReceipt.Unconfirmed(msg), errorText = null)
            }
            existingPr != null -> {
                val msg = "创建 PR 返回 400，但当前分支已存在 PR #${existingPr.number}（${existingPr.state}），请直接核对：$errorMsg"
                Http400ReconcileResult(receipt = TaskReceipt.Unconfirmed(msg), errorText = null)
            }
            ship == null -> {
                val msg = "创建 PR 返回 400，且未能读取最新 PR 状态，无法确认是否已推送或创建 PR，请刷新核对：$errorMsg"
                Http400ReconcileResult(receipt = TaskReceipt.Unconfirmed(msg), errorText = null)
            }
            branchName.isNullOrBlank() || preStatus == null || afterStatus == null || preStatus.branch != branchName -> {
                val msg = "创建 PR 返回 400，但分支状态缺失或已变化，无法确认是否已推送，请刷新核对：$errorMsg"
                Http400ReconcileResult(receipt = TaskReceipt.Unconfirmed(msg), errorText = null)
            }
            preBranches != null && preRemoteMatch == null && afterRemoteMatch != null -> {
                val msg =
                    "创建 PR 返回 400，但远端已出现分支 ${afterRemoteMatch.name}（可能已执行 push -u），" +
                        "且暂未检测到 PR。请先核对远端状态，避免重复操作：$errorMsg"
                Http400ReconcileResult(receipt = TaskReceipt.Unconfirmed(msg), errorText = null)
            }
            preAhead != null && afterAhead != null && afterAhead < preAhead -> {
                val remoteNote = afterRemoteMatch?.let { "，远端分支 ${it.name} 存在" }.orEmpty()
                val msg =
                    "创建 PR 返回 400，刷新显示分支 $branchName 领先数由 $preAhead 变为 $afterAhead（可能已发生推送$remoteNote），" +
                        "且暂未检测到 PR。请核对远端状态，避免重复操作：$errorMsg"
                Http400ReconcileResult(receipt = TaskReceipt.Unconfirmed(msg), errorText = null)
            }
            preAhead == 0 && afterAhead == 0 -> {
                val msg =
                    "创建 PR 返回 400；当前状态缺少明确 upstream 跟踪信息，领先数 0 → 0 无法确认是否已推送" +
                        "（如未跟踪分支已执行 push -u），请刷新并核对远端分支：$errorMsg"
                Http400ReconcileResult(receipt = TaskReceipt.Unconfirmed(msg), errorText = null)
            }
            preHead == null ||
                after.headSha != preHead ||
                preBranches == null ||
                afterBranches == null ||
                preRemoteMatch == null ||
                afterRemoteMatch == null ||
                preAhead == null ||
                afterAhead == null -> {
                val msg = "创建 PR 返回 400，但当前分支跟踪或提交证据不足，无法确认是否已推送，请刷新核对远端状态：$errorMsg"
                Http400ReconcileResult(receipt = TaskReceipt.Unconfirmed(msg), errorText = null)
            }
            else -> Http400ReconcileResult(receipt = TaskReceipt.Refused(errorMsg), errorText = errorMsg)
        }
    }

    private fun reconcileStatusSignatureHttp400(
        actionName: String,
        error: ApiException,
        preStatusSig: String,
        after: GitReviewUiState,
    ): Http400ReconcileResult {
        val errorMsg = error.message?.takeIf(String::isNotBlank) ?: "${actionName}失败。"
        return if (gitStatusSignature(after.status) != preStatusSig) {
            Http400ReconcileResult(
                receipt = TaskReceipt.Unconfirmed("${actionName}返回 400，但刷新显示工作区状态已发生变化，可能已部分生效，请核对：$errorMsg"),
                errorText = null,
            )
        } else {
            Http400ReconcileResult(receipt = TaskReceipt.Refused(errorMsg), errorText = errorMsg)
        }
    }

    private fun executeWrite(
        target: GitActionTarget,
        busyLabel: String,
        actionName: String,
        nextRepoPathOnSuccess: () -> String? = { target.repoPath },
        clearContextOnNextPath: Boolean = false,
        verifyAfterRefresh: (
            suspend (
                preStatus: GitRepoStatus?,
                preHead: String?,
                after: GitReviewUiState,
                outcome: WriteOutcome.Confirmed,
                expectedEpoch: Long,
            ) -> PostWriteCheck
        )? = null,
        reconcileOnHttp400: (
            suspend (
                error: ApiException,
                preStatus: GitRepoStatus?,
                preStatusSig: String,
                preHead: String?,
                after: GitReviewUiState,
                expectedEpoch: Long,
                preBranches: List<GitBranchInfo>?,
            ) -> Http400ReconcileResult
        )? = null,
        run: suspend () -> WriteOutcome,
    ) {
        if (!recheckAuthorization() || !canStartWriteAction(requireCleanReconciliation = true)) return
        if (currentActionTarget() != target) {
            emitRefused("工作区状态或目标仓库已变化，请核对后再操作。")
            return
        }
        access.writeBlockMessage(target.repoPath)?.let {
            emitRefused(it)
            return
        }
        val preStatus = state.status
        val preStatusSig = gitStatusSignature(preStatus)
        val preHead = target.headSha
        val preBranches = state.branches.takeIf { GitReviewSection.BRANCHES !in state.sectionErrors && it.isNotEmpty() }
        refreshJob?.cancel()
        refreshJob = null
        auxiliaryJob?.cancel()
        auxiliaryJob = null
        cancelDiffAndDraftJobs()

        val writeEpoch = ++loadEpoch
        val ticket = InFlightWriteTicket(target = target, routeEpoch = access.currentRouteEpoch())
        inFlightWriteTicket = ticket
        publishState(state.copy(busyAction = busyLabel, error = null, notice = null, receipt = null))
        val job =
            scope.launch {
                var postRefreshEpoch = writeEpoch
                try {
                    val outcome =
                        try {
                            run()
                        } finally {
                            if (inFlightWriteTicket == ticket) inFlightWriteTicket = null
                        }
                    if (!recheckAuthorization()) return@launch
                    when (outcome) {
                        is WriteOutcome.NeedsLowDiskConfirm ->
                            publishState(
                                state.copy(
                                    busyAction = null,
                                    pendingAction = outcome.action,
                                    lowDiskPrompt = outcome.action.lowDisk,
                                ),
                            )
                        is WriteOutcome.Unconfirmed ->
                            publishState(
                                state.copy(
                                    busyAction = null,
                                    needsReconciliation = true,
                                    receipt = TaskReceipt.Unconfirmed(outcome.message),
                                    error = null,
                                    notice = null,
                                ),
                            )
                        is WriteOutcome.Confirmed -> {
                            postRefreshEpoch = ++loadEpoch
                            val refreshedCleanly =
                                try {
                                    performRefresh(
                                        epoch = postRefreshEpoch,
                                        requestedPath = nextRepoPathOnSuccess(),
                                        requestedScope = if (clearContextOnNextPath) null else state.scope,
                                        manual = true,
                                        clearContextFirst = clearContextOnNextPath,
                                    )
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (refreshError: Exception) {
                                    if (handleIfUnauthorized(refreshError)) return@launch
                                    false
                                }
                            if (!recheckAuthorization() || postRefreshEpoch != loadEpoch) return@launch
                            if (!refreshedCleanly) {
                                publishState(
                                    state.copy(
                                        busyAction = null,
                                        needsReconciliation = true,
                                        receipt = TaskReceipt.Acknowledged("${actionName}已由服务端受理，但刷新最新状态失败，请手动刷新核对。"),
                                        notice = null,
                                        error = null,
                                    ),
                                )
                            } else {
                                val check =
                                    verifyAfterRefresh?.invoke(preStatus, preHead, state, outcome, postRefreshEpoch)
                                        ?: PostWriteCheck.Verified(outcome.message)
                                if (!recheckAuthorization() || postRefreshEpoch != loadEpoch) return@launch
                                val nextDraft = if (check.clearCommitDraft) "" else state.draftCommitMessage
                                val isVerified = check is PostWriteCheck.Verified
                                val receipt =
                                    when (check) {
                                        is PostWriteCheck.Verified -> TaskReceipt.Completed(check.message)
                                        is PostWriteCheck.Mismatch -> TaskReceipt.Unconfirmed(check.message)
                                    }
                                publishState(
                                    state.copy(
                                        busyAction = null,
                                        needsReconciliation = !isVerified,
                                        draftCommitMessage = nextDraft,
                                        receipt = receipt,
                                        notice = if (isVerified) check.message else null,
                                        error = null,
                                    ),
                                )
                                if (isVerified) {
                                    outcome.prUrlToOpen?.let { url ->
                                        if (isAllowedExternalBrowserUrl(url) && access.isAuthorized()) onOpenPrUrl(url)
                                    }
                                }
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (handleIfUnauthorized(error)) return@launch
                    val apiErr = error as? ApiException
                    if (apiErr?.maybeAccepted == true) {
                        val msg = "网络或响应中断，${actionName}可能已在服务端生效。请手动刷新核对，系统不会自动重发。"
                        publishState(
                            state.copy(
                                busyAction = null,
                                needsReconciliation = true,
                                receipt = TaskReceipt.Unconfirmed(msg),
                                error = null,
                                notice = null,
                            ),
                        )
                    } else if (apiErr?.httpCode == 400 && reconcileOnHttp400 != null) {
                        postRefreshEpoch = ++loadEpoch
                        val refreshedCleanly =
                            try {
                                performRefresh(
                                    epoch = postRefreshEpoch,
                                    requestedPath = nextRepoPathOnSuccess(),
                                    requestedScope = if (clearContextOnNextPath) null else state.scope,
                                    manual = true,
                                    clearContextFirst = clearContextOnNextPath,
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (refreshError: Exception) {
                                if (handleIfUnauthorized(refreshError)) return@launch
                                false
                            }
                        if (!recheckAuthorization() || postRefreshEpoch != loadEpoch) return@launch
                        if (!refreshedCleanly) {
                            val msg = "${actionName}返回 400 且状态刷新失败，无法确认是否已部分生效，请手动刷新核对。"
                            publishState(
                                state.copy(
                                    busyAction = null,
                                    needsReconciliation = true,
                                    receipt = TaskReceipt.Unconfirmed(msg),
                                    error = null,
                                    notice = null,
                                ),
                            )
                        } else {
                            val reconciled =
                                reconcileOnHttp400(
                                    apiErr,
                                    preStatus,
                                    preStatusSig,
                                    preHead,
                                    state,
                                    postRefreshEpoch,
                                    preBranches,
                                )
                            if (!recheckAuthorization() || postRefreshEpoch != loadEpoch) return@launch
                            val nextDraft = if (reconciled.clearCommitDraft) "" else state.draftCommitMessage
                            val stayLocked =
                                reconciled.receipt is TaskReceipt.Unconfirmed ||
                                    reconciled.receipt is TaskReceipt.Acknowledged
                            publishState(
                                state.copy(
                                    busyAction = null,
                                    needsReconciliation = stayLocked,
                                    draftCommitMessage = nextDraft,
                                    receipt = reconciled.receipt,
                                    error = reconciled.errorText,
                                    notice = null,
                                ),
                            )
                        }
                    } else {
                        val msg = error.message?.takeIf(String::isNotBlank) ?: "${actionName}失败。"
                        publishState(state.copy(busyAction = null, receipt = TaskReceipt.Refused(msg), error = msg, notice = null))
                    }
                } finally {
                    if (inFlightWriteTicket == ticket) {
                        inFlightWriteTicket = null
                        writeJob = null
                    }
                    if (!state.authorizationRevoked &&
                        state.busyAction == busyLabel &&
                        (loadEpoch == writeEpoch || loadEpoch == postRefreshEpoch)
                    ) {
                        publishState(state.copy(busyAction = null))
                    }
                }
            }
        writeJob = job.takeIf { it.isActive }
    }

    private fun launchRefresh(
        requestedPath: String?,
        requestedScope: GitReviewScope?,
        manual: Boolean,
        clearContextFirst: Boolean,
    ) {
        val block = access.readBlockMessage(manual = manual, repoPath = requestedPath ?: state.repoPath)
        if (block != null) {
            if (!access.isAuthorized()) {
                revokeAccess(notifyHost = false)
            } else {
                publishState(state.copy(loading = false, error = block, receipt = TaskReceipt.Refused(block)))
            }
            return
        }
        refreshJob?.cancel()
        auxiliaryJob?.cancel()
        auxiliaryJob = null
        if (clearContextFirst) cancelDiffAndDraftJobs()
        val epoch = ++loadEpoch
        refreshJob =
            scope.launch {
                val ok =
                    performRefresh(
                        epoch = epoch,
                        requestedPath = requestedPath,
                        requestedScope = requestedScope,
                        manual = manual,
                        clearContextFirst = clearContextFirst,
                    )
                if (ok && epoch == loadEpoch && !state.authorizationRevoked && state.needsReconciliation) {
                    publishState(
                        state.copy(
                            needsReconciliation = false,
                            receipt = TaskReceipt.Completed("已刷新最新工作区状态，请核对当前结果。"),
                            notice = "已刷新最新工作区状态。",
                        ),
                    )
                }
            }
    }

    private suspend fun performRefresh(
        epoch: Long,
        requestedPath: String?,
        requestedScope: GitReviewScope?,
        manual: Boolean,
        clearContextFirst: Boolean,
    ): Boolean {
        if (!recheckAuthorization()) return false
        val previousState = state
        val switchingPath =
            clearContextFirst ||
                (!requestedPath.isNullOrBlank() && normalizeGitRepoPath(requestedPath) != normalizeGitRepoPath(previousState.repoPath))
        if (switchingPath) {
            resetContextForSwitch(previousState, requestedPath.orEmpty())
        } else {
            publishState(previousState.copy(loading = true, error = null))
        }

        val resolvedPath =
            try {
                resolveCanonicalRepoRoot(requestedPath)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (handleIfUnauthorized(error)) return false
                if (epoch != loadEpoch) return false
                val msg = error.message?.takeIf(String::isNotBlank) ?: "无法解析默认工作区路径"
                commitDialogTarget = null
                publishState(
                    state.copy(
                        loading = false,
                        error = msg,
                        pendingAction = null,
                        lowDiskPrompt = null,
                        commitDialogTarget = null,
                        sectionErrors = state.sectionErrors + (GitReviewSection.STATUS to msg),
                    ),
                )
                return false
            }

        if (!recheckAuthorization() || epoch != loadEpoch) return false
        if (resolvedPath.isBlank()) {
            commitDialogTarget = null
            publishState(
                state.copy(
                    repoPath = "",
                    repoLabel = "",
                    status = null,
                    isNonGitRepo = true,
                    reviewFiles = emptyList(),
                    lastTurnClassified = emptyList(),
                    pendingAction = null,
                    commitDialogTarget = null,
                    loading = false,
                    error = "当前工作区未配置默认目录，可在仓库切换中输入远端仓库路径。",
                ),
            )
            return false
        }

        val baselineInput = resolveValidBaselineInput(resolvedPath)
        val hasClientBaseline = baselineInput?.snapshot != null
        val targetScope =
            when {
                requestedScope != null -> requestedScope
                !userExplicitlySelectedScope && !hasClientBaseline -> GitReviewScope.UNCOMMITTED
                !userExplicitlySelectedScope && hasClientBaseline -> GitReviewScope.LAST_TURN
                else -> state.scope
            }
        val autoFallbackNotice =
            if (requestedScope == null && !userExplicitlySelectedScope && !hasClientBaseline) {
                "暂无本轮改动基线，已默认展示当前工作区变更。"
            } else {
                null
            }

        return coroutineScope {
            val statusDeferred = async { safeCall { gateway.getStatus(resolvedPath) } }
            val headDeferred = async { safeCall { gateway.revParse(resolvedPath, "HEAD") } }
            val worktreesDeferred = async { safeCall { gateway.listWorktrees(resolvedPath) } }
            val uncommittedDeferred =
                async {
                    if (targetScope == GitReviewScope.UNCOMMITTED || (targetScope == GitReviewScope.LAST_TURN && hasClientBaseline)) {
                        safeCall { gateway.listReviewFiles(resolvedPath, GitReviewScope.UNCOMMITTED) }
                    } else {
                        null
                    }
                }
            val scopedDeferred =
                async {
                    when (targetScope) {
                        GitReviewScope.UNCOMMITTED -> null
                        GitReviewScope.LAST_TURN ->
                            safeCall {
                                gateway.listReviewFiles(
                                    resolvedPath,
                                    GitReviewScope.LAST_TURN,
                                    base = baselineInput?.snapshot?.baseSha,
                                )
                            }
                        GitReviewScope.BRANCH ->
                            safeCall { gateway.listReviewFiles(resolvedPath, GitReviewScope.BRANCH) }
                    }
                }

            val statusOutcome = statusDeferred.await()
            val headOutcome = headDeferred.await()
            val worktreesOutcome = worktreesDeferred.await()
            val uncommittedOutcome = uncommittedDeferred.await()
            val scopedOutcome = scopedDeferred.await()

            val coreOutcomes = listOfNotNull(statusOutcome, headOutcome, worktreesOutcome, uncommittedOutcome, scopedOutcome)
            coreOutcomes.firstNotNullOfOrNull { it.exceptionOrNull()?.takeIf(::isUnauthorizedError) }?.let { err ->
                handleIfUnauthorized(err)
                return@coroutineScope false
            }
            if (!recheckAuthorization() || epoch != loadEpoch) return@coroutineScope false

            val currentBeforeCommit = state
            val sameRepo =
                !switchingPath && normalizeGitRepoPath(currentBeforeCommit.repoPath) == normalizeGitRepoPath(resolvedPath)

            if (statusOutcome.isSuccess && statusOutcome.getOrNull() == null) {
                commitNonRepoState(epoch, resolvedPath, targetScope, currentBeforeCommit)
                return@coroutineScope true
            }

            val errors = LinkedHashMap<GitReviewSection, String>()
            val resolvedStatus =
                if (statusOutcome.isSuccess) {
                    statusOutcome.getOrNull()
                } else {
                    errors[GitReviewSection.STATUS] = statusOutcome.errorMessage("无法读取仓库状态")
                    if (sameRepo) currentBeforeCommit.status else null
                }
            val resolvedHead =
                if (headOutcome.isSuccess) {
                    headOutcome.getOrNull()
                } else if (sameRepo) {
                    currentBeforeCommit.headSha
                } else {
                    null
                }
            val resolvedWorktrees =
                if (worktreesOutcome.isSuccess) {
                    worktreesOutcome.getOrNull().orEmpty()
                } else {
                    errors[GitReviewSection.WORKTREES] = worktreesOutcome.errorMessage("工作树列表读取失败")
                    if (sameRepo) currentBeforeCommit.worktrees else emptyList()
                }

            val listResolution =
                resolveReviewList(
                    targetScope = targetScope,
                    hasClientBaseline = hasClientBaseline,
                    baselineInput = baselineInput,
                    autoFallbackNotice = autoFallbackNotice,
                    uncommittedOutcome = uncommittedOutcome,
                    scopedOutcome = scopedOutcome,
                    sameRepo = sameRepo,
                    previous = currentBeforeCommit,
                )
            listResolution.filesError?.let { errors[GitReviewSection.FILES] = it }

            val normResolved = normalizeGitRepoPath(resolvedPath)
            val matchedWt = resolvedWorktrees.firstOrNull { normalizeGitRepoPath(it.path) == normResolved }
            val mainWt = resolvedWorktrees.firstOrNull { it.isMain }
            val isLinked = matchedWt?.let { !it.isMain } ?: false
            val worktreeLabel = if (isLinked) gitRepoDisplayLabel(matchedWt!!.path).ifBlank { "联动工作树" } else "主工作树"
            val repoRootForLabel = mainWt?.path ?: resolvedPath
            val repoLabel = gitRepoDisplayLabel(repoRootForLabel).ifBlank { resolvedPath }
            rememberRepo(repoRootForLabel, repoLabel, resolvedStatus != null)

            val newStatusSig = gitStatusSignature(resolvedStatus)
            val newDiffRevision = buildDiffRevision(resolvedHead, newStatusSig, listResolution.reviewBase, targetScope)
            val coreFailed = GitReviewSection.STATUS in errors || GitReviewSection.FILES in errors

            val diffTransition =
                reconcileExpandedDiffs(
                    sameRepo = sameRepo,
                    previous = currentBeforeCommit,
                    nextRepoPath = resolvedPath,
                    nextScope = targetScope,
                    nextDiffRevision = newDiffRevision,
                    visibleAfter =
                        if (targetScope == GitReviewScope.LAST_TURN) {
                            listResolution.lastTurnClassified.map { it.file }
                        } else {
                            listResolution.files
                        },
                )

            completedRefreshEpoch = epoch
            val pendingStillValid =
                !coreFailed &&
                    currentBeforeCommit.pendingAction?.let { pending ->
                        pending.target.ownerKey == access.ownerKey &&
                            normalizeGitRepoPath(pending.target.repoPath) == normResolved &&
                            pending.target.headSha == resolvedHead &&
                            pending.target.statusSignature == newStatusSig &&
                            pending.target.scope == targetScope
                    } == true
            val invalidatedPending = currentBeforeCommit.pendingAction != null && !pendingStillValid
            if (coreFailed ||
                commitDialogTarget != null &&
                (
                    normalizeGitRepoPath(commitDialogTarget!!.repoPath) != normResolved ||
                        commitDialogTarget!!.headSha != resolvedHead ||
                        commitDialogTarget!!.statusSignature != newStatusSig
                )
            ) {
                commitDialogTarget = null
            }

            val topError = errors[GitReviewSection.STATUS] ?: errors[GitReviewSection.FILES]
            val partialNote =
                when {
                    topError == null && errors.isNotEmpty() ->
                        "部分信息未更新（${errors.keys.joinToString("、") { it.label }}），其余内容可继续查看。"
                    invalidatedPending -> "工作区状态已变化，已取消先前的待确认操作，请重新核对。"
                    else -> null
                }

            publishState(
                currentBeforeCommit.copy(
                    repoPath = resolvedPath,
                    repoLabel = repoLabel,
                    worktreeLabel = worktreeLabel,
                    isLinkedWorktree = isLinked,
                    headSha = resolvedHead,
                    reviewBase = listResolution.reviewBase,
                    diffRevision = newDiffRevision,
                    status = resolvedStatus,
                    isNonGitRepo = false,
                    scope = targetScope,
                    lastTurnState = listResolution.lastTurnState,
                    lastTurnNotice = listResolution.lastTurnNotice,
                    lastTurnClassified = listResolution.lastTurnClassified,
                    reviewFiles = listResolution.files,
                    diffCache = diffTransition.diffCache,
                    diffStates = diffTransition.diffStates,
                    diffStagedOverrides = diffTransition.stagedOverrides,
                    expandedKeys = diffTransition.expandedKeys,
                    worktrees = resolvedWorktrees,
                    discoveredRepos = rememberedRepos.values.toList(),
                    sectionErrors = errors,
                    pendingAction = if (pendingStillValid) currentBeforeCommit.pendingAction else null,
                    lowDiskPrompt = if (pendingStillValid) currentBeforeCommit.lowDiskPrompt else null,
                    commitDialogTarget = commitDialogTarget,
                    loading = false,
                    error = topError,
                    notice = partialNote ?: currentBeforeCommit.notice.takeIf { !switchingPath && topError == null },
                ),
            )

            diffTransition.filesToReload.forEach { (file, rowKey, stagedView) ->
                loadFileDiffInternal(file = file, rowKey = rowKey, stagedView = stagedView, expectedEpoch = epoch)
            }

            if (resolvedStatus != null) {
                launchAuxiliaryRefresh(epoch = epoch, repoPath = resolvedPath, activeBranch = resolvedStatus.branch, manual = manual)
            }
            !coreFailed
        }
    }

    /** Secondary metadata loads asynchronously after core status/files render to avoid 10-way bursts. */
    private fun launchAuxiliaryRefresh(
        epoch: Long,
        repoPath: String,
        activeBranch: String?,
        manual: Boolean,
    ) {
        auxiliaryJob?.cancel()
        auxiliaryJob =
            scope.launch {
                coroutineScope {
                    val branchesDeferred = async { safeCall { gateway.listBranches(repoPath) } }
                    val shipDeferred = async { safeCall { gateway.getShipInfo(repoPath) } }
                    val branchesOutcome = branchesDeferred.await()
                    val shipOutcome = shipDeferred.await()

                    if (handleOutcomeUnauthorized(branchesOutcome) || handleOutcomeUnauthorized(shipOutcome)) return@coroutineScope
                    if (!recheckAuthorization() ||
                        epoch != loadEpoch ||
                        normalizeGitRepoPath(state.repoPath) != normalizeGitRepoPath(repoPath)
                    ) {
                        return@coroutineScope
                    }

                    val ship = shipOutcome.getOrNull()
                    val ghOutcome =
                        if (ship?.ghReady == true) {
                            null
                        } else {
                            safeCall { gateway.getGhAuthStatus(refresh = manual) }
                        }
                    val prBranches =
                        buildList {
                            activeBranch?.takeIf(String::isNotBlank)?.let(::add)
                            branchesOutcome
                                .getOrNull()
                                .orEmpty()
                                .filterNot { it.isRemote }
                                .mapTo(this) { it.name }
                        }.distinct().take(12)
                    val prBlockedMessage =
                        if (ship?.ghReady == true && prBranches.isNotEmpty()) {
                            access.prListReadBlockMessage(manual = manual, repoPath = repoPath)
                        } else {
                            null
                        }
                    val prOutcome =
                        if (ship?.ghReady == true && prBranches.isNotEmpty() && prBlockedMessage == null) {
                            safeCall { gateway.listPrs(repoPath, branches = prBranches) }
                        } else {
                            null
                        }

                    if (handleOutcomeUnauthorized(ghOutcome) || handleOutcomeUnauthorized(prOutcome)) return@coroutineScope
                    if (!recheckAuthorization() ||
                        epoch != loadEpoch ||
                        normalizeGitRepoPath(state.repoPath) != normalizeGitRepoPath(repoPath)
                    ) {
                        return@coroutineScope
                    }

                    val nextErrors = LinkedHashMap(state.sectionErrors)
                    val nextBranches =
                        if (branchesOutcome.isSuccess) {
                            nextErrors.remove(GitReviewSection.BRANCHES)
                            branchesOutcome.getOrNull().orEmpty()
                        } else {
                            nextErrors[GitReviewSection.BRANCHES] = branchesOutcome.errorMessage("分支列表读取失败")
                            state.branches
                        }
                    val nextShip =
                        if (shipOutcome.isSuccess) {
                            nextErrors.remove(GitReviewSection.SHIP)
                            ship
                        } else {
                            nextErrors[GitReviewSection.SHIP] = shipOutcome.errorMessage("PR 状态读取失败")
                            state.shipInfo
                        }
                    val nextGh =
                        when {
                            ghOutcome == null ->
                                GitGhAuthStatus(
                                    available = true,
                                    authenticated = true,
                                ).also { nextErrors.remove(GitReviewSection.GH_AUTH) }
                            ghOutcome.isSuccess -> ghOutcome.getOrNull().also { nextErrors.remove(GitReviewSection.GH_AUTH) }
                            else -> {
                                nextErrors[GitReviewSection.GH_AUTH] = ghOutcome.errorMessage("GitHub CLI 状态读取失败")
                                state.ghAuth
                            }
                        }
                    val nextPrs =
                        when {
                            prBlockedMessage != null -> {
                                nextErrors[GitReviewSection.PRS] = prBlockedMessage
                                state.prList
                            }
                            prOutcome == null -> state.prList
                            prOutcome.isSuccess -> prOutcome.getOrNull().also { nextErrors.remove(GitReviewSection.PRS) }
                            else -> {
                                nextErrors[GitReviewSection.PRS] = prOutcome.errorMessage("关联 PR 读取失败")
                                state.prList
                            }
                        }
                    publishState(
                        state.copy(
                            branches = nextBranches,
                            shipInfo = nextShip,
                            ghAuth = nextGh,
                            prList = nextPrs,
                            sectionErrors = nextErrors,
                        ),
                    )
                }
            }
    }

    private fun resolveReviewList(
        targetScope: GitReviewScope,
        hasClientBaseline: Boolean,
        baselineInput: GitTurnBaselineInput?,
        autoFallbackNotice: String?,
        uncommittedOutcome: Result<GitReviewFileList>?,
        scopedOutcome: Result<GitReviewFileList>?,
        sameRepo: Boolean,
        previous: GitReviewUiState,
    ): ReviewListResolution {
        val keepPrev = sameRepo && previous.scope == targetScope
        val fallbackFiles = if (keepPrev) previous.reviewFiles else emptyList()
        val fallbackBase = if (keepPrev) previous.reviewBase else null
        val fallbackClassified = if (keepPrev) previous.lastTurnClassified else emptyList()

        return when (targetScope) {
            GitReviewScope.UNCOMMITTED -> {
                if (uncommittedOutcome?.isSuccess == true) {
                    val list = uncommittedOutcome.getOrNull()
                    ReviewListResolution(
                        files = list?.files.orEmpty(),
                        reviewBase = list?.base,
                        lastTurnState = if (hasClientBaseline) GitLastTurnState.CLIENT_BASELINE else GitLastTurnState.UNAVAILABLE,
                        lastTurnNotice = autoFallbackNotice,
                        lastTurnClassified = emptyList(),
                        filesError = null,
                    )
                } else {
                    ReviewListResolution(
                        files = fallbackFiles,
                        reviewBase = fallbackBase,
                        lastTurnState = if (hasClientBaseline) GitLastTurnState.CLIENT_BASELINE else GitLastTurnState.UNAVAILABLE,
                        lastTurnNotice = autoFallbackNotice,
                        lastTurnClassified = emptyList(),
                        filesError = uncommittedOutcome?.errorMessage("变更文件列表读取失败") ?: "变更文件列表读取失败",
                    )
                }
            }
            GitReviewScope.BRANCH -> {
                if (scopedOutcome?.isSuccess == true) {
                    val list = scopedOutcome.getOrNull()
                    ReviewListResolution(
                        files = list?.files.orEmpty(),
                        reviewBase = list?.base,
                        lastTurnState = if (hasClientBaseline) GitLastTurnState.CLIENT_BASELINE else GitLastTurnState.UNAVAILABLE,
                        lastTurnNotice = null,
                        lastTurnClassified = emptyList(),
                        filesError = null,
                    )
                } else {
                    ReviewListResolution(
                        files = fallbackFiles,
                        reviewBase = fallbackBase,
                        lastTurnState = if (hasClientBaseline) GitLastTurnState.CLIENT_BASELINE else GitLastTurnState.UNAVAILABLE,
                        lastTurnNotice = null,
                        lastTurnClassified = emptyList(),
                        filesError = scopedOutcome?.errorMessage("分支对比列表读取失败") ?: "分支对比列表读取失败",
                    )
                }
            }
            GitReviewScope.LAST_TURN -> {
                if (hasClientBaseline && baselineInput != null) {
                    val uncOk = uncommittedOutcome?.isSuccess == true
                    val lastOk = scopedOutcome?.isSuccess == true
                    if (!uncOk && !lastOk) {
                        ReviewListResolution(
                            files = fallbackFiles,
                            reviewBase = fallbackBase,
                            lastTurnState = GitLastTurnState.CLIENT_BASELINE,
                            lastTurnNotice = null,
                            lastTurnClassified = fallbackClassified,
                            filesError =
                                uncommittedOutcome?.errorMessage("本轮变更读取失败") ?: scopedOutcome?.errorMessage("本轮变更读取失败") ?: "本轮变更读取失败",
                        )
                    } else {
                        val postUncommitted = uncommittedOutcome?.getOrNull()?.files.orEmpty()
                        val postLastTurn = scopedOutcome?.getOrNull()?.files.orEmpty()
                        ReviewListResolution(
                            files = postUncommitted.ifEmpty { postLastTurn },
                            reviewBase = scopedOutcome?.getOrNull()?.base ?: baselineInput.snapshot?.baseSha,
                            lastTurnState = GitLastTurnState.CLIENT_BASELINE,
                            lastTurnNotice = null,
                            lastTurnClassified =
                                classifyLastTurnChanges(
                                    preTurn = baselineInput.snapshot,
                                    postUncommitted = postUncommitted,
                                    postLastTurn = postLastTurn,
                                    agentTouchedPaths = baselineInput.agentTouchedPaths,
                                ),
                            filesError = null,
                        )
                    }
                } else if (scopedOutcome?.isSuccess == true) {
                    val list = scopedOutcome.getOrNull()
                    val serverBase = list?.base?.takeIf(String::isNotBlank)
                    val files = list?.files.orEmpty()
                    if (serverBase != null || files.isNotEmpty()) {
                        val notice =
                            if (serverBase != null) {
                                "按基线 ${serverBase.take(7)} 展示（只读，不含本地原有修改归因；需修改请切到“工作区”）。"
                            } else {
                                "服务端返回了变更文件但未提供基线提交，当前仅只读展示，不伪造本轮归因。"
                            }
                        ReviewListResolution(
                            files = files,
                            reviewBase = serverBase,
                            lastTurnState = GitLastTurnState.SERVER_BASELINE,
                            lastTurnNotice = notice,
                            lastTurnClassified =
                                files.map { file ->
                                    GitTurnClassifiedFile(
                                        file = file,
                                        origin = GitEditOrigin.USER_PREEXISTING,
                                        turnAddedDelta = 0,
                                        turnRemovedDelta = 0,
                                    )
                                },
                            filesError = null,
                        )
                    } else {
                        ReviewListResolution(
                            files = emptyList(),
                            reviewBase = null,
                            lastTurnState = GitLastTurnState.UNAVAILABLE,
                            lastTurnNotice = "暂无可靠的本轮改动基线，无法区分本轮与原有修改，请切换到“工作区”查看全部更改。",
                            lastTurnClassified = emptyList(),
                            filesError = null,
                        )
                    }
                } else {
                    ReviewListResolution(
                        files = fallbackFiles,
                        reviewBase = fallbackBase,
                        lastTurnState = GitLastTurnState.UNAVAILABLE,
                        lastTurnNotice = null,
                        lastTurnClassified = fallbackClassified,
                        filesError = scopedOutcome?.errorMessage("本轮变更读取失败") ?: "本轮变更读取失败",
                    )
                }
            }
        }
    }

    private data class DiffTransition(
        val diffCache: Map<String, String>,
        val diffStates: Map<String, GitDiffLoadState>,
        val stagedOverrides: Map<String, Boolean>,
        val expandedKeys: Set<String>,
        val filesToReload: List<Triple<GitReviewFile, String, Boolean>>,
    )

    private fun reconcileExpandedDiffs(
        sameRepo: Boolean,
        previous: GitReviewUiState,
        nextRepoPath: String,
        nextScope: GitReviewScope,
        nextDiffRevision: String,
        visibleAfter: List<GitReviewFile>,
    ): DiffTransition {
        val revisionChanged = !sameRepo || previous.scope != nextScope || previous.diffRevision != nextDiffRevision
        if (!revisionChanged) {
            return DiffTransition(
                diffCache = previous.diffCache,
                diffStates = previous.diffStates,
                stagedOverrides = previous.diffStagedOverrides,
                expandedKeys = previous.expandedKeys,
                filesToReload = emptyList(),
            )
        }
        cancelDiffJobsOnly()
        val previouslyExpanded =
            if (sameRepo && previous.scope == nextScope) {
                val visibleBefore =
                    if (previous.scope == GitReviewScope.LAST_TURN) {
                        previous.lastTurnClassified.map { it.file }
                    } else {
                        previous.reviewFiles
                    }
                visibleBefore
                    .mapNotNull { file ->
                        val oldKey = gitReviewRowKey(previous.scope, file, previous.repoPath, previous.diffRevision)
                        if (oldKey in previous.expandedKeys) {
                            (file.staged to file.path) to (previous.diffStagedOverrides[oldKey] ?: file.staged)
                        } else {
                            null
                        }
                    }.toMap()
            } else {
                emptyMap()
            }
        val migratedKeys = LinkedHashSet<String>()
        val migratedOverrides = LinkedHashMap<String, Boolean>()
        val toReload = ArrayList<Triple<GitReviewFile, String, Boolean>>()
        if (previouslyExpanded.isNotEmpty()) {
            visibleAfter.forEach { file ->
                val stagedView = previouslyExpanded[file.staged to file.path] ?: return@forEach
                val newKey = gitReviewRowKey(nextScope, file, nextRepoPath, nextDiffRevision)
                migratedKeys.add(newKey)
                if (stagedView != file.staged) migratedOverrides[newKey] = stagedView
                if (toReload.size < 4) toReload.add(Triple(file, newKey, stagedView))
            }
        }
        return DiffTransition(
            diffCache = emptyMap(),
            diffStates = emptyMap(),
            stagedOverrides = migratedOverrides,
            expandedKeys = migratedKeys,
            filesToReload = toReload,
        )
    }

    private fun resetContextForSwitch(
        previous: GitReviewUiState,
        targetPath: String,
    ) {
        cancelDiffAndDraftJobs()
        branchesJob?.cancel()
        branchesJob = null
        baseBranchesJob?.cancel()
        baseBranchesJob = null
        commitDialogTarget = null
        publishState(
            previous.copy(
                repoPath = targetPath,
                repoLabel = gitRepoDisplayLabel(targetPath),
                worktreeLabel = "主工作树",
                isLinkedWorktree = false,
                headSha = null,
                reviewBase = null,
                diffRevision = "",
                status = null,
                isNonGitRepo = false,
                lastTurnState = GitLastTurnState.UNAVAILABLE,
                lastTurnNotice = null,
                lastTurnClassified = emptyList(),
                reviewFiles = emptyList(),
                diffCache = emptyMap(),
                diffStates = emptyMap(),
                diffStagedOverrides = emptyMap(),
                expandedKeys = emptySet(),
                branches = emptyList(),
                baseBranches = emptyList(),
                worktrees = emptyList(),
                shipInfo = null,
                prList = null,
                sectionErrors = emptyMap(),
                draftCommitMessage = "",
                generatingCommitMessage = false,
                lowDiskPrompt = null,
                pendingAction = null,
                commitDialogTarget = null,
                needsReconciliation = false,
                loading = true,
                error = null,
            ),
        )
    }

    private fun commitNonRepoState(
        epoch: Long,
        resolvedPath: String,
        targetScope: GitReviewScope,
        currentBeforeCommit: GitReviewUiState,
    ) {
        completedRefreshEpoch = epoch
        commitDialogTarget = null
        publishState(
            currentBeforeCommit.copy(
                repoPath = resolvedPath,
                repoLabel = gitRepoDisplayLabel(resolvedPath),
                worktreeLabel = "主工作树",
                isLinkedWorktree = false,
                headSha = null,
                reviewBase = null,
                diffRevision = "",
                status = null,
                isNonGitRepo = true,
                scope = targetScope,
                lastTurnState = GitLastTurnState.UNAVAILABLE,
                lastTurnNotice = null,
                lastTurnClassified = emptyList(),
                reviewFiles = emptyList(),
                diffCache = emptyMap(),
                diffStates = emptyMap(),
                diffStagedOverrides = emptyMap(),
                expandedKeys = emptySet(),
                branches = emptyList(),
                baseBranches = emptyList(),
                worktrees = emptyList(),
                shipInfo = null,
                prList = null,
                sectionErrors = emptyMap(),
                pendingAction = null,
                lowDiskPrompt = null,
                commitDialogTarget = null,
                loading = false,
                error = null,
            ),
        )
    }

    private fun loadFileDiffInternal(
        file: GitReviewFile,
        rowKey: String,
        stagedView: Boolean,
        expectedEpoch: Long,
    ) {
        if (!recheckAuthorization()) return
        val repoPath = state.repoPath.takeIf(String::isNotBlank) ?: return
        val diffKey = diffCacheEntryKey(rowKey, stagedView)
        access.readBlockMessage(manual = true, repoPath = repoPath)?.let { block ->
            publishState(state.copy(diffStates = state.diffStates + (diffKey to GitDiffLoadState.Failed(block))))
            return
        }
        val expectedScope = state.scope
        val expectedRevision = state.diffRevision
        val expectedBase = state.reviewBase
        val diffScope =
            if (expectedScope == GitReviewScope.LAST_TURN &&
                (state.lastTurnState == GitLastTurnState.CLIENT_BASELINE || expectedBase.isNullOrBlank())
            ) {
                GitReviewScope.UNCOMMITTED
            } else {
                expectedScope
            }
        val diffBase = if (diffScope == GitReviewScope.UNCOMMITTED) null else expectedBase
        diffJobs.remove(diffKey)?.cancel()
        publishState(state.copy(diffStates = state.diffStates + (diffKey to GitDiffLoadState.Loading)))
        diffJobs[diffKey] =
            scope.launch {
                try {
                    val diff =
                        gateway.getReviewDiff(
                            path = repoPath,
                            file = file.path,
                            scope = diffScope,
                            base = diffBase,
                            staged = stagedView,
                        )
                    if (!recheckAuthorization() ||
                        expectedEpoch != loadEpoch ||
                        normalizeGitRepoPath(state.repoPath) != normalizeGitRepoPath(repoPath) ||
                        state.scope != expectedScope ||
                        state.diffRevision != expectedRevision
                    ) {
                        return@launch
                    }
                    publishState(
                        state.copy(
                            diffCache = putBoundedDiffCache(state.diffCache, diffKey, diff),
                            diffStates = state.diffStates + (diffKey to GitDiffLoadState.Loaded(diff)),
                        ),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (handleIfUnauthorized(error)) return@launch
                    if (expectedEpoch != loadEpoch ||
                        normalizeGitRepoPath(state.repoPath) != normalizeGitRepoPath(repoPath) ||
                        state.scope != expectedScope ||
                        state.diffRevision != expectedRevision
                    ) {
                        return@launch
                    }
                    val msg = error.message?.takeIf(String::isNotBlank) ?: "补丁加载失败，请重试。"
                    publishState(state.copy(diffStates = state.diffStates + (diffKey to GitDiffLoadState.Failed(msg))))
                } finally {
                    diffJobs.remove(diffKey)
                }
            }
    }

    /** Always normalize both explicit subdirectories and default cwd to the worktree root. */
    private suspend fun resolveCanonicalRepoRoot(requestedPath: String?): String {
        val candidate =
            requestedPath?.trim()?.takeIf(String::isNotEmpty)
                ?: state.repoPath.trim().takeIf(String::isNotEmpty)
                ?: gateway.getDefaultWorkspace(access.profile).cwd.trim()
        if (candidate.isEmpty()) return ""
        val rootOutcome = safeCall { gateway.discoverGitRoot(candidate, access.profile) }
        rootOutcome.exceptionOrNull()?.let { err ->
            if (isUnauthorizedError(err)) throw err
        }
        return rootOutcome.getOrNull()?.takeIf(String::isNotBlank) ?: candidate
    }

    private fun resolveValidBaselineInput(repoPath: String): GitTurnBaselineInput? {
        val raw = baselineProvider(repoPath) ?: return null
        val snap = raw.snapshot ?: return null
        if (snap.ownerKey.isNotBlank() && snap.ownerKey != access.ownerKey) return null
        if (snap.repoPath.isNotBlank() && normalizeGitRepoPath(snap.repoPath) != normalizeGitRepoPath(repoPath)) return null
        return raw
    }

    private fun rememberRepo(
        root: String,
        label: String,
        isValidRepo: Boolean,
    ) {
        val norm = normalizeGitRepoPath(root)
        if (isValidRepo && norm.isNotEmpty() && norm !in rememberedRepos) {
            rememberedRepos[norm] = GitDiscoveredRepo(root = root, label = label)
        }
    }

    private fun currentActionTarget(): GitActionTarget? {
        if (state.authorizationRevoked || state.repoPath.isBlank() || state.isNonGitRepo || state.hasCoreReadFailure) return null
        val status = state.status ?: return null
        return GitActionTarget(
            ownerKey = access.ownerKey,
            serverLabel = state.serverLabel,
            repoPath = state.repoPath,
            repoLabel = state.repoLabel.ifBlank { gitRepoDisplayLabel(state.repoPath) },
            worktreeLabel = state.worktreeLabel,
            branch = status.branch,
            detached = status.detached,
            headSha = state.headSha,
            statusSignature = gitStatusSignature(status),
            scope = state.scope,
            refreshEpoch = completedRefreshEpoch,
        )
    }

    private fun canStartWriteAction(requireCleanReconciliation: Boolean): Boolean {
        if (state.busyAction != null) {
            emitRefused("已有 Git 操作正在执行，请等待完成。")
            return false
        }
        if (requireCleanReconciliation && state.needsReconciliation) {
            emitRefused("上一项操作结果尚未核对，请先手动刷新确认当前状态。")
            return false
        }
        if (state.hasCoreReadFailure) {
            emitRefused("最新仓库状态读取失败，请先刷新成功后再执行写操作。")
            return false
        }
        if (state.repoPath.isBlank() || state.isNonGitRepo || state.status == null) {
            emitRefused("当前没有可用的 Git 仓库状态，请先刷新。")
            return false
        }
        return true
    }

    private fun publishState(next: GitReviewUiState) {
        state = next
        revokedFlag = next.authorizationRevoked
        currentTargetSnapshot =
            if (next.authorizationRevoked ||
                next.repoPath.isBlank() ||
                next.isNonGitRepo ||
                next.hasCoreReadFailure ||
                next.status == null
            ) {
                null
            } else {
                GitActionTarget(
                    ownerKey = access.ownerKey,
                    serverLabel = next.serverLabel,
                    repoPath = next.repoPath,
                    repoLabel = next.repoLabel.ifBlank { gitRepoDisplayLabel(next.repoPath) },
                    worktreeLabel = next.worktreeLabel,
                    branch = next.status.branch,
                    detached = next.status.detached,
                    headSha = next.headSha,
                    statusSignature = gitStatusSignature(next.status),
                    scope = next.scope,
                    refreshEpoch = completedRefreshEpoch,
                )
            }
    }

    private fun emitRefused(message: String) {
        publishState(state.copy(receipt = TaskReceipt.Refused(message), error = message, notice = null))
    }

    private fun handleOutcomeUnauthorized(outcome: Result<*>?): Boolean {
        val err = outcome?.exceptionOrNull() ?: return false
        return handleIfUnauthorized(err)
    }

    private fun handleIfUnauthorized(error: Throwable): Boolean {
        if (!isUnauthorizedError(error) && access.isAuthorized()) return false
        revokeAccess(notifyHost = isUnauthorizedError(error))
        return true
    }

    private fun isUnauthorizedError(error: Throwable): Boolean = (error as? ApiException)?.httpCode == 401

    private fun revokeAccess(notifyHost: Boolean) {
        val hadInFlightWrite = writeJob?.isActive == true || inFlightWriteTicket != null
        ++loadEpoch
        refreshJob?.cancel()
        refreshJob = null
        auxiliaryJob?.cancel()
        auxiliaryJob = null
        branchesJob?.cancel()
        branchesJob = null
        baseBranchesJob?.cancel()
        baseBranchesJob = null
        writeJob?.cancel()
        writeJob = null
        cancelDiffAndDraftJobs()
        inFlightWriteTicket = null
        commitDialogTarget = null
        val revokedMessage =
            if (hadInFlightWrite) {
                "$GIT_REVOKED_MESSAGE（此前已发出的写操作可能已在服务端生效，重新授权后请手动刷新核对。）"
            } else {
                GIT_REVOKED_MESSAGE
            }
        publishState(
            GitReviewUiState(
                serverLabel = access.serverLabel,
                profileLabel = access.profileLabel,
                ownerKey = access.ownerKey,
                scope = GitReviewScope.UNCOMMITTED,
                authorizationRevoked = true,
                needsReconciliation = hadInFlightWrite,
                receipt = if (hadInFlightWrite) TaskReceipt.Unconfirmed(revokedMessage) else TaskReceipt.Refused(GIT_REVOKED_MESSAGE),
                error = revokedMessage,
                loading = false,
            ),
        )
        if (notifyHost) access.onUnauthorized()
    }

    private fun cancelDiffJobsOnly() {
        diffJobs.values.forEach { it.cancel() }
        diffJobs.clear()
    }

    private fun cancelDiffAndDraftJobs() {
        cancelDiffJobsOnly()
        commitMessageJob?.cancel()
        commitMessageJob = null
    }

    private suspend fun <T> safeCall(block: suspend () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }

    private fun Result<*>.errorMessage(fallback: String): String = exceptionOrNull()?.message?.takeIf(String::isNotBlank) ?: fallback
}

internal fun diffCacheEntryKey(
    rowKey: String,
    stagedView: Boolean,
): String = "$rowKey#${if (stagedView) "staged" else "unstaged"}"

internal fun putBoundedDiffCache(
    cache: Map<String, String>,
    key: String,
    diff: String,
    maxEntries: Int = MAX_GIT_DIFF_CACHE_ENTRIES,
    maxBytes: Int = MAX_GIT_DIFF_CACHE_BYTES,
): Map<String, String> {
    val diffBytes = diff.toByteArray(Charsets.UTF_8).size
    if (maxEntries <= 0 || maxBytes <= 0 || diffBytes > maxBytes) {
        return if (key in cache) cache - key else cache
    }
    val next = LinkedHashMap<String, String>(cache)
    next.remove(key)
    next[key] = diff
    var totalBytes = 0L
    for (entry in next.values) {
        totalBytes += entry.toByteArray(Charsets.UTF_8).size.toLong()
    }
    val iterator = next.entries.iterator()
    while (iterator.hasNext() && (next.size > maxEntries || totalBytes > maxBytes.toLong())) {
        val oldest = iterator.next()
        if (oldest.key == key && next.size == 1) break
        totalBytes -=
            oldest.value
                .toByteArray(Charsets.UTF_8)
                .size
                .toLong()
        iterator.remove()
    }
    return next
}
