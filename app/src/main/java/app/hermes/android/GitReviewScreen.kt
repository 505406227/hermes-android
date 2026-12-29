package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesBannerAction
import app.hermes.android.designsystem.HermesEmptyStateArt
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesStateBanner
import app.hermes.android.designsystem.HermesStateTone
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular

internal fun gitReviewRowKey(
    scope: GitReviewScope,
    file: GitReviewFile,
    repoPath: String = "",
    revision: String = "",
): String =
    if (repoPath.isEmpty() && revision.isEmpty()) {
        "${scope.wireValue}:${file.staged}:${file.path}"
    } else {
        taskKey(normalizeGitRepoPath(repoPath), revision, scope.wireValue, file.staged.toString(), file.path)
    }

@Immutable
internal data class GitReviewUiState(
    val serverLabel: String = "本机",
    val profileLabel: String = "",
    val ownerKey: String = "",
    val repoPath: String = "",
    val repoLabel: String = "",
    val worktreeLabel: String = "主工作树",
    val isLinkedWorktree: Boolean = false,
    val headSha: String? = null,
    val reviewBase: String? = null,
    val diffRevision: String = "",
    val status: GitRepoStatus? = null,
    val isNonGitRepo: Boolean = false,
    val scope: GitReviewScope = GitReviewScope.UNCOMMITTED,
    val lastTurnState: GitLastTurnState = GitLastTurnState.UNAVAILABLE,
    val lastTurnNotice: String? = null,
    val lastTurnClassified: List<GitTurnClassifiedFile> = emptyList(),
    val reviewFiles: List<GitReviewFile> = emptyList(),
    val diffCache: Map<String, String> = emptyMap(),
    val diffStates: Map<String, GitDiffLoadState> = emptyMap(),
    val diffStagedOverrides: Map<String, Boolean> = emptyMap(),
    val expandedKeys: Set<String> = emptySet(),
    val branches: List<GitBranchInfo> = emptyList(),
    val baseBranches: List<GitBaseBranchInfo> = emptyList(),
    val worktrees: List<GitWorktreeEntry> = emptyList(),
    val discoveredRepos: List<GitDiscoveredRepo> = emptyList(),
    val shipInfo: GitShipInfo? = null,
    val prList: GitPrListResult? = null,
    val ghAuth: GitGhAuthStatus? = null,
    val sectionErrors: Map<GitReviewSection, String> = emptyMap(),
    val draftCommitMessage: String = "",
    val generatingCommitMessage: Boolean = false,
    val lowDiskPrompt: GitWorktreeAddResult.LowDisk? = null,
    val pendingAction: GitPendingAction? = null,
    val commitDialogTarget: GitActionTarget? = null,
    val receipt: TaskReceipt? = null,
    val needsReconciliation: Boolean = false,
    val authorizationRevoked: Boolean = false,
    val loading: Boolean = false,
    val busyAction: String? = null,
    val error: String? = null,
    val notice: String? = null,
) {
    val hasCoreReadFailure: Boolean
        get() = GitReviewSection.STATUS in sectionErrors || GitReviewSection.FILES in sectionErrors

    val canMutateFiles: Boolean
        get() =
            scope == GitReviewScope.UNCOMMITTED ||
                (scope == GitReviewScope.LAST_TURN && lastTurnState == GitLastTurnState.CLIENT_BASELINE)
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun GitReviewScreen(
    state: GitReviewUiState,
    isSplitPane: Boolean = false,
    onSelectScope: (GitReviewScope) -> Unit = {},
    onRefresh: () -> Unit = {},
    onLoadFileDiff: (file: String, staged: Boolean) -> Unit = { _, _ -> },
    onToggleFileExpanded: ((GitReviewFile) -> Unit)? = null,
    onSwitchFileDiffStage: ((GitReviewFile, Boolean) -> Unit)? = null,
    onRetryFileDiff: (GitReviewFile) -> Unit = { onLoadFileDiff(it.path, it.staged) },
    onStageFile: (file: String?) -> Unit = {},
    onUnstageFile: (file: String?) -> Unit = {},
    onRevertFile: (file: String?) -> Unit = {},
    onRequestRevertFile: ((GitReviewFile, GitEditOrigin?) -> Unit)? = null,
    onRequestRevertAll: (() -> Unit)? = null,
    onOpenCommitDialog: (() -> Unit)? = null,
    onDismissCommitDialog: () -> Unit = {},
    onDraftCommitMessageChange: ((String) -> Unit)? = null,
    onGenerateCommitMessage: () -> Unit = {},
    onCommit: (message: String, push: Boolean) -> Unit = { _, _ -> },
    onSubmitCommit: ((GitActionTarget?, String, Boolean) -> Unit)? = null,
    onPush: () -> Unit = {},
    onCreatePr: () -> Unit = {},
    onOpenPrUrl: (String) -> Unit = {},
    onSwitchBranch: (String) -> Unit = {},
    onRequestSwitchBranch: ((GitBranchInfo) -> Unit)? = null,
    onOpenBranches: () -> Unit = {},
    onSelectWorktree: (String) -> Unit = {},
    onOpenAddWorktree: () -> Unit = {},
    onAddWorktree: (name: String?, branch: String?, base: String?, existingBranch: String?, ignoreDiskSpace: Boolean) -> Unit =
        { _, _, _, _, _ -> },
    onRemoveWorktree: (worktreePath: String, force: Boolean) -> Unit = { _, _ -> },
    onRequestRemoveWorktree: ((String) -> Unit)? = null,
    onSelectRepo: (String) -> Unit = {},
    onConfirmPendingAction: (GitPendingAction) -> Unit = {},
    onUpdatePendingRemoveForce: (Boolean) -> Unit = {},
    onDismissPendingAction: () -> Unit = {},
    onDismissLowDisk: () -> Unit = {},
    onDismissReceipt: () -> Unit = {},
    onBack: () -> Unit = {},
) {
    SelfAppControlGuard.ProtectScreen()
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    BackHandler(enabled = !isSplitPane, onBack = onBack)

    val localExpanded =
        remember(state.ownerKey, state.repoPath, state.scope, state.diffRevision, state.authorizationRevoked) {
            mutableStateMapOf<String, Boolean>()
        }
    var originFilter by remember(state.ownerKey, state.repoPath, state.scope, state.authorizationRevoked) {
        mutableStateOf<GitEditOrigin?>(null)
    }
    var showBranchDialog by remember(state.ownerKey, state.repoPath, state.authorizationRevoked) { mutableStateOf(false) }
    var showWorktreeDialog by remember(state.ownerKey, state.repoPath, state.authorizationRevoked) { mutableStateOf(false) }
    var showAddWorktreeDialog by remember(
        state.ownerKey,
        state.repoPath,
        state.headSha,
        state.authorizationRevoked,
    ) { mutableStateOf(false) }
    var showRepoDialog by remember(state.ownerKey, state.repoPath, state.authorizationRevoked) { mutableStateOf(false) }

    val safeOpenPrUrl: (String) -> Unit = { url ->
        if (!state.authorizationRevoked && isAllowedExternalBrowserUrl(url)) onOpenPrUrl(url)
    }

    val rootModifier =
        if (isSplitPane) {
            Modifier.fillMaxSize().background(scheme.surface)
        } else {
            Modifier
                .fillMaxSize()
                .background(scheme.surface)
                .statusBarsPadding()
                .navigationBarsPadding()
                .displayCutoutPadding()
        }

    Column(modifier = rootModifier) {
        if (!isSplitPane) {
            HermesPageTopBar(
                title = "Git 审查与工作树",
                onBack = onBack,
                action = {
                    if (!state.authorizationRevoked) {
                        HermesIconButton(
                            icon = AppIconName.Refresh,
                            contentDescription = "刷新 Git 状态",
                            onClick = onRefresh,
                            enabled = !state.loading && state.busyAction == null,
                        )
                    }
                },
            )
        }

        if (state.authorizationRevoked) {
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 20.dp).testTag("git-revoked-notice"),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                GitInlineBanner(
                    text = state.error ?: GIT_REVOKED_MESSAGE,
                    tone = HermesStateTone.Error,
                    horizontalPadding = 0.dp,
                )
                HermesButton(text = "返回", style = HermesButtonStyle.Tonal, onClick = onBack)
            }
            return
        }

        GitScopeHeaderCard(
            state = state,
            controlsEnabled = state.busyAction == null,
            onOpenRepos = { showRepoDialog = true },
            onOpenWorktrees = { showWorktreeDialog = true },
            onOpenBranches = {
                onOpenBranches()
                showBranchDialog = true
            },
        )

        Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
            HermesSegmentedControl(
                options = GitReviewScope.entries.map { it.label },
                selectedIndex = GitReviewScope.entries.indexOf(state.scope).coerceAtLeast(0),
                onSelect = { idx ->
                    if (state.busyAction != null) return@HermesSegmentedControl
                    val chosen = GitReviewScope.entries.getOrElse(idx) { GitReviewScope.UNCOMMITTED }
                    if (chosen != state.scope) onSelectScope(chosen)
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        GitStatusBannerHost(
            state = state,
            onRefresh = onRefresh,
            onDismissReceipt = onDismissReceipt,
        )

        val showLastTurnOrigin =
            state.scope == GitReviewScope.LAST_TURN && state.lastTurnState == GitLastTurnState.CLIENT_BASELINE
        val activeFiles: List<GitTurnClassifiedFile> =
            when (state.scope) {
                GitReviewScope.LAST_TURN -> {
                    val base = state.lastTurnClassified
                    if (!showLastTurnOrigin || originFilter == null) base else base.filter { it.origin == originFilter }
                }
                GitReviewScope.UNCOMMITTED,
                GitReviewScope.BRANCH,
                -> state.reviewFiles.map { GitTurnClassifiedFile(it, GitEditOrigin.USER_PREEXISTING, it.added, it.removed) }
            }
        val statusByPath =
            remember(state.status?.files) {
                state.status
                    ?.files
                    .orEmpty()
                    .associateBy { normalizeGitFilePath(it.path) }
            }
        val coreError = state.sectionErrors[GitReviewSection.STATUS] ?: state.sectionErrors[GitReviewSection.FILES]

        RefreshableContent(
            refreshing = state.loading,
            onRefresh = onRefresh,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().testTag("git-review-list"),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (state.isNonGitRepo) {
                    item(key = "non_repo") {
                        GitGuidanceCard(
                            title = "当前目录不是 Git 仓库",
                            body =
                                if (state.repoPath.isNotBlank()) {
                                    "路径 ${state.repoPath} 未检测到 Git 仓库。可切换到其他仓库路径或刷新重试。"
                                } else {
                                    "未检测到默认 Git 仓库，可点击下方按钮指定远端仓库路径。"
                                },
                            primaryLabel = "切换仓库路径",
                            onPrimary = { showRepoDialog = true },
                            secondaryLabel = "刷新",
                            onSecondary = onRefresh,
                            tag = "git-non-repo-card",
                        )
                    }
                    return@LazyColumn
                }

                if (!state.lastTurnNotice.isNullOrBlank()) {
                    item(key = "last_turn_notice") {
                        GitGuidanceCard(
                            title = if (state.scope == GitReviewScope.LAST_TURN) "本轮变更说明" else "默认视图说明",
                            body = state.lastTurnNotice,
                            primaryLabel =
                                if (state.scope == GitReviewScope.LAST_TURN && state.lastTurnState != GitLastTurnState.CLIENT_BASELINE) {
                                    "查看工作区变更"
                                } else {
                                    null
                                },
                            onPrimary = { onSelectScope(GitReviewScope.UNCOMMITTED) },
                            tag = "git-last-turn-notice",
                        )
                    }
                }

                if (showLastTurnOrigin) {
                    item(key = "last_turn_banner") {
                        GitLastTurnSummaryCard(
                            classified = state.lastTurnClassified,
                            selectedFilter = originFilter,
                            onSelectFilter = { originFilter = it },
                        )
                    }
                }

                if (state.status != null) {
                    item(key = "write_actions") {
                        GitWriteActionsCard(
                            state = state,
                            onStageAll = { onStageFile(null) },
                            onUnstageAll = { onUnstageFile(null) },
                            onRevertAll = { onRequestRevertAll?.invoke() },
                            onOpenCommit = { onOpenCommitDialog?.invoke() },
                            onRequestPush = onPush,
                            onRequestCreatePr = onCreatePr,
                            onOpenPrUrl = safeOpenPrUrl,
                        )
                    }
                }

                if (coreError != null && activeFiles.isNotEmpty()) {
                    item(key = "partial_stale_files") {
                        GitGuidanceCard(
                            title = "变更列表刷新失败，写操作已锁定",
                            body = "$coreError。以下仍为上次缓存结果，请刷新成功后再执行写操作。",
                            primaryLabel = "重新加载",
                            onPrimary = onRefresh,
                            tag = "git-partial-error",
                        )
                    }
                }

                if (activeFiles.isEmpty()) {
                    item(key = "empty_or_error") {
                        GitEmptyOrErrorSlot(
                            coreError = coreError,
                            state = state,
                            onRefresh = onRefresh,
                        )
                    }
                } else {
                    items(
                        items = activeFiles,
                        key = { gitReviewRowKey(state.scope, it.file, state.repoPath, state.diffRevision) },
                    ) { row ->
                        val rowKey = gitReviewRowKey(state.scope, row.file, state.repoPath, state.diffRevision)
                        val expanded =
                            if (onToggleFileExpanded != null) {
                                rowKey in state.expandedKeys
                            } else {
                                localExpanded[rowKey] == true
                            }
                        val statusEntry = statusByPath[normalizeGitFilePath(row.file.path)]
                        val isPartiallyStaged = statusEntry?.staged == true && statusEntry.unstaged
                        val stagedView = state.diffStagedOverrides[rowKey] ?: row.file.staged
                        val diffKey = diffCacheEntryKey(rowKey, stagedView)
                        val diffState =
                            state.diffStates[diffKey]
                                ?: state.diffStates[rowKey]
                                ?: state.diffCache[diffKey]?.let { GitDiffLoadState.Loaded(it) }
                                ?: state.diffCache[rowKey]?.let { GitDiffLoadState.Loaded(it) }
                        val writeEnabled =
                            state.canMutateFiles &&
                                !state.hasCoreReadFailure &&
                                state.busyAction == null &&
                                !state.needsReconciliation &&
                                state.status != null
                        GitFileReviewCard(
                            item = row,
                            showOriginBadge = showLastTurnOrigin,
                            allowWriteActions = state.canMutateFiles,
                            writeEnabled = writeEnabled,
                            isPartiallyStaged = isPartiallyStaged,
                            viewingStagedDiff = stagedView,
                            expanded = expanded,
                            diffState = diffState,
                            onToggleExpand = {
                                if (onToggleFileExpanded != null) {
                                    onToggleFileExpanded(row.file)
                                } else {
                                    val next = !expanded
                                    localExpanded[rowKey] = next
                                    if (next) onLoadFileDiff(row.file.path, stagedView)
                                }
                            },
                            onSwitchDiffStage =
                                if (isPartiallyStaged && state.scope != GitReviewScope.BRANCH && onSwitchFileDiffStage != null) {
                                    { nextStaged -> onSwitchFileDiffStage(row.file, nextStaged) }
                                } else {
                                    null
                                },
                            onRetryDiff = { onRetryFileDiff(row.file) },
                            onStage = { onStageFile(row.file.path) },
                            onUnstage = { onUnstageFile(row.file.path) },
                            onRequestRevert = {
                                val origin = row.origin.takeIf { showLastTurnOrigin }
                                onRequestRevertFile?.invoke(row.file, origin)
                            },
                        )
                    }
                }

                val prs = state.prList?.prs.orEmpty()
                if (prs.isNotEmpty()) {
                    item(key = "pr_list") {
                        GitPrListCard(prs = prs, onOpenPrUrl = safeOpenPrUrl)
                    }
                }

                item(key = "spacer") { Spacer(Modifier.height(16.dp)) }
            }
        }
    }

    state.commitDialogTarget?.let { target ->
        val commitConfirmEnabled =
            state.commitDialogTarget == target &&
                state.busyAction == null &&
                !state.needsReconciliation &&
                !state.authorizationRevoked
        key(target) {
            GitCommitDialog(
                target = target,
                message = state.draftCommitMessage,
                generating = state.generatingCommitMessage,
                stagedCount = state.status?.staged ?: 0,
                changedCount = state.status?.changed ?: 0,
                confirmEnabled = commitConfirmEnabled,
                onMessageChange = onDraftCommitMessageChange,
                onGenerateMessage = onGenerateCommitMessage,
                onDismiss = onDismissCommitDialog,
                onConfirm = { msg, push ->
                    if (state.commitDialogTarget == target) {
                        onSubmitCommit?.invoke(target, msg, push)
                    }
                },
            )
        }
    }

    state.pendingAction?.let { pending ->
        val pendingConfirmEnabled =
            state.pendingAction == pending &&
                state.busyAction == null &&
                !state.needsReconciliation &&
                !state.authorizationRevoked
        key(pending.target) {
            GitPendingActionDialog(
                action = pending,
                confirmEnabled = pendingConfirmEnabled,
                onUpdateRemoveForce = onUpdatePendingRemoveForce,
                onConfirm = {
                    if (state.pendingAction == pending) onConfirmPendingAction(pending)
                },
                onDismiss = {
                    onDismissPendingAction()
                    onDismissLowDisk()
                },
            )
        }
    }

    if (showBranchDialog) {
        GitBranchPickerDialog(
            currentBranch = state.status?.branch,
            activeRepoPath = state.repoPath,
            branches = state.branches,
            sectionError = state.sectionErrors[GitReviewSection.BRANCHES],
            onRefresh = {
                onOpenBranches()
                onRefresh()
            },
            onSelect = { branch ->
                showBranchDialog = false
                onRequestSwitchBranch?.invoke(branch)
            },
            onDismiss = { showBranchDialog = false },
        )
    }

    if (showWorktreeDialog) {
        GitWorktreeDialog(
            activePath = state.repoPath,
            worktrees = state.worktrees,
            sectionError = state.sectionErrors[GitReviewSection.WORKTREES],
            onRefresh = onRefresh,
            onSelect = { wtPath ->
                showWorktreeDialog = false
                onSelectWorktree(wtPath)
            },
            onRequestAdd = {
                showWorktreeDialog = false
                onOpenAddWorktree()
                showAddWorktreeDialog = true
            },
            onRequestRemove = { wtPath ->
                showWorktreeDialog = false
                onRequestRemoveWorktree?.invoke(wtPath)
            },
            onDismiss = { showWorktreeDialog = false },
        )
    }

    if (showAddWorktreeDialog) {
        val defaultBase =
            state.baseBranches.firstOrNull { it.isDefault }?.name
                ?: state.branches.firstOrNull { it.isDefault }?.name
                ?: state.status?.defaultBranch
                ?: ""
        key(state.ownerKey, state.repoPath, state.headSha, state.diffRevision) {
            GitAddWorktreeDialog(
                defaultBase = defaultBase,
                onDismiss = { showAddWorktreeDialog = false },
                onConfirm = { name, branch, base, existingBranch ->
                    showAddWorktreeDialog = false
                    onAddWorktree(name, branch, base, existingBranch, false)
                },
            )
        }
    }

    if (showRepoDialog) {
        GitRepoPickerDialog(
            activeRepoPath = state.repoPath,
            discoveredRepos = state.discoveredRepos,
            onSelectRepo = { path ->
                showRepoDialog = false
                onSelectRepo(path)
            },
            onDismiss = { showRepoDialog = false },
        )
    }
}

@Composable
private fun GitStatusBannerHost(
    state: GitReviewUiState,
    onRefresh: () -> Unit,
    onDismissReceipt: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    when {
        !state.busyAction.isNullOrBlank() ->
            GitInlineBanner(
                text = state.busyAction,
                tone = HermesStateTone.Live,
                tag = "git-busy-banner",
            )
        state.receipt != null ->
            GitReceiptBanner(
                receipt = state.receipt,
                needsReconciliation = state.needsReconciliation,
                loading = state.loading,
                onReconcileRefresh = onRefresh,
                onDismiss = onDismissReceipt,
            )
        !state.error.isNullOrBlank() ->
            GitInlineBanner(
                text = state.error,
                tone = HermesStateTone.Error,
                tag = "git-error-banner",
            )
        !state.notice.isNullOrBlank() ->
            GitInlineBanner(
                text = state.notice,
                tone = HermesStateTone.Ok,
                tag = "git-notice-banner",
            )
    }
}

@Composable
private fun GitEmptyOrErrorSlot(
    coreError: String?,
    state: GitReviewUiState,
    onRefresh: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    when {
        coreError != null ->
            GitGuidanceCard(
                title = "未能读取工作区变更",
                body = "$coreError。状态未确认，不会视为工作区干净。",
                primaryLabel = "重新读取",
                onPrimary = onRefresh,
                tag = "git-partial-error",
            )
        state.loading ->
            Box(modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp), contentAlignment = Alignment.Center) {
                Text("正在读取 Git 变更…", color = scheme.onSurfaceVariant, fontSize = 13.sp)
            }
        state.scope == GitReviewScope.LAST_TURN && state.lastTurnState == GitLastTurnState.UNAVAILABLE ->
            Spacer(Modifier.height(4.dp))
        else ->
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp).testTag("git-empty-state"),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesEmptyStateArt(size = 88.dp)
                Text(
                    text =
                        when (state.scope) {
                            GitReviewScope.LAST_TURN -> "本轮没有符合筛选条件的文件变更"
                            GitReviewScope.UNCOMMITTED -> "工作区干净，没有未提交修改"
                            GitReviewScope.BRANCH -> "当前分支与基线分支没有差异"
                        },
                    color = scheme.onSurfaceVariant,
                    fontSize = 13.sp,
                )
            }
    }
}

@Composable
private fun GitScopeHeaderCard(
    state: GitReviewUiState,
    controlsEnabled: Boolean,
    onOpenRepos: () -> Unit,
    onOpenWorktrees: () -> Unit,
    onOpenBranches: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    val status = state.status
    val branchLabel =
        when {
            state.isNonGitRepo -> "非 Git 目录"
            status == null -> if (GitReviewSection.STATUS in state.sectionErrors) "状态读取失败" else "未检测到仓库"
            status.detached -> "HEAD (游离)"
            else -> status.branch ?: "HEAD"
        }
    val subjectPrefix = listOf(state.serverLabel, state.profileLabel).filter(String::isNotBlank).joinToString(" · ")
    val repoTitle = state.repoLabel.ifBlank { state.repoPath.ifBlank { "未选择仓库" } }
    val branchIssue = GitReviewSection.BRANCHES in state.sectionErrors
    val wtIssue = GitReviewSection.WORKTREES in state.sectionErrors

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(12.dp)
                .testTag("git-scope-header"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (subjectPrefix.isNotBlank()) "$subjectPrefix · $repoTitle" else repoTitle,
                    color = scheme.onSurface,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val syncTag =
                    if (status != null && (status.ahead > 0 || status.behind > 0)) {
                        " · ↑${status.ahead} ↓${status.behind}"
                    } else {
                        ""
                    }
                val headTag =
                    state.headSha
                        ?.take(7)
                        ?.let { " · $it" }
                        .orEmpty()
                Text(
                    text = "${state.worktreeLabel}${if (state.isLinkedWorktree) " (联动)" else ""} · $branchLabel$headTag$syncTag",
                    color = scheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (status != null) {
                Text(
                    text = "+${status.added} -${status.removed}",
                    color = scheme.primary,
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HermesFilterChip(
                label = if (branchIssue) "分支 (待重试)" else "分支: $branchLabel",
                selected = false,
                onClick = { if (controlsEnabled) onOpenBranches() },
            )
            HermesFilterChip(
                label = if (wtIssue) "工作树 (待重试)" else "工作树 (${state.worktrees.size})",
                selected = state.isLinkedWorktree,
                onClick = { if (controlsEnabled) onOpenWorktrees() },
            )
            HermesFilterChip(
                label = "仓库 (${state.discoveredRepos.size.coerceAtLeast(if (state.repoPath.isNotBlank()) 1 else 0)})",
                selected = false,
                onClick = { if (controlsEnabled) onOpenRepos() },
            )
        }
    }
}

@Composable
private fun GitLastTurnSummaryCard(
    classified: List<GitTurnClassifiedFile>,
    selectedFilter: GitEditOrigin?,
    onSelectFilter: (GitEditOrigin?) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    val agentCount = classified.count { it.origin == GitEditOrigin.AGENT_TURN }
    val mixedCount = classified.count { it.origin == GitEditOrigin.MIXED_USER_AND_AGENT }
    val userCount = classified.count { it.origin == GitEditOrigin.USER_PREEXISTING }
    val turnAdded = classified.sumOf { it.turnAddedDelta }
    val turnRemoved = classified.sumOf { it.turnRemovedDelta }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.primaryContainer.copy(alpha = 0.42f), shape)
                .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = "本轮改了什么", color = scheme.onSurface, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
            Text(
                text = "本轮净变 +$turnAdded -$turnRemoved",
                color = scheme.primary,
                style = MaterialTheme.typography.labelSmall.tabular(),
                fontWeight = FontWeight.SemiBold,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            HermesFilterChip(
                label = "全部",
                selected = selectedFilter == null,
                onClick = { onSelectFilter(null) },
                count = classified.size,
            )
            HermesFilterChip(
                label = GitEditOrigin.AGENT_TURN.label,
                selected = selectedFilter == GitEditOrigin.AGENT_TURN,
                onClick = { onSelectFilter(GitEditOrigin.AGENT_TURN) },
                count = agentCount,
            )
            HermesFilterChip(
                label = GitEditOrigin.MIXED_USER_AND_AGENT.label,
                selected = selectedFilter == GitEditOrigin.MIXED_USER_AND_AGENT,
                onClick = { onSelectFilter(GitEditOrigin.MIXED_USER_AND_AGENT) },
                count = mixedCount,
            )
            HermesFilterChip(
                label = GitEditOrigin.USER_PREEXISTING.label,
                selected = selectedFilter == GitEditOrigin.USER_PREEXISTING,
                onClick = { onSelectFilter(GitEditOrigin.USER_PREEXISTING) },
                count = userCount,
            )
        }
    }
}

@Composable
private fun GitWriteActionsCard(
    state: GitReviewUiState,
    onStageAll: () -> Unit,
    onUnstageAll: () -> Unit,
    onRevertAll: () -> Unit,
    onOpenCommit: () -> Unit,
    onRequestPush: () -> Unit,
    onRequestCreatePr: () -> Unit,
    onOpenPrUrl: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    val status = state.status
    val canWrite =
        state.busyAction == null &&
            !state.needsReconciliation &&
            !state.hasCoreReadFailure &&
            state.repoPath.isNotBlank() &&
            status != null
    val isDirty = isGitWorkspaceDirty(status)
    val canStageAll =
        canWrite &&
            state.canMutateFiles &&
            status != null &&
            (
                status.unstaged > 0 ||
                    status.untracked > 0 ||
                    state.reviewFiles.any { !it.staged } ||
                    state.lastTurnClassified.any { !it.file.staged }
            )
    val canUnstageAll =
        canWrite &&
            state.canMutateFiles &&
            status != null &&
            (status.staged > 0 || state.reviewFiles.any { it.staged } || state.lastTurnClassified.any { it.file.staged })
    val canCommit = canWrite && state.canMutateFiles && isDirty && status?.detached != true
    val canPush = canWrite && status?.detached != true && !status?.branch.isNullOrBlank()
    val showRevertAll = state.scope == GitReviewScope.UNCOMMITTED

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!state.canMutateFiles) {
            val hint =
                if (state.scope == GitReviewScope.BRANCH) {
                    val baseLabel = state.reviewBase?.takeIf(String::isNotBlank) ?: status?.defaultBranch ?: "基线分支"
                    "分支对比（基线：$baseLabel）仅提供只读补丁审查；暂存、提交与撤销请在“工作区”执行。"
                } else {
                    "当前视图无可靠本地归因，暂存、提交与撤销已锁定为只读；请切换到“工作区”操作。"
                }
            Text(text = hint, color = scheme.onSurfaceVariant, fontSize = 12.sp)
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesButton("提交", style = HermesButtonStyle.Primary, enabled = canCommit, onClick = onOpenCommit)
                HermesButton("全部暂存", style = HermesButtonStyle.Tonal, enabled = canStageAll, onClick = onStageAll)
                HermesButton("取消暂存", style = HermesButtonStyle.Tonal, enabled = canUnstageAll, onClick = onUnstageAll)
                HermesButton(
                    text = if ((status?.ahead ?: 0) > 0) "推送 (↑${status?.ahead})" else "推送",
                    style = HermesButtonStyle.Tonal,
                    enabled = canPush,
                    onClick = onRequestPush,
                )
                if (showRevertAll) {
                    HermesButton("撤销全部", style = HermesButtonStyle.Danger, enabled = canWrite && isDirty, onClick = onRevertAll)
                }
            }
        }

        val ship = state.shipInfo
        val pr = ship?.pr
        val shipError = state.sectionErrors[GitReviewSection.SHIP] ?: state.sectionErrors[GitReviewSection.GH_AUTH]
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text =
                    when {
                        pr != null -> "当前分支 PR #${pr.number} (${pr.state})"
                        ship?.ghReady == true -> "GitHub CLI 已就绪，可创建 PR"
                        shipError != null -> "PR / gh 状态暂不可用，请刷新重试"
                        state.ghAuth?.available == false -> "服务器未安装 gh CLI"
                        state.ghAuth?.authenticated == false -> "未登录 gh，PR 功能受限"
                        else -> "正在检查 PR 状态"
                    },
                color = scheme.onSurfaceVariant,
                fontSize = 12.sp,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (pr != null) {
                HermesButton("查看 PR", style = HermesButtonStyle.Text, onClick = { onOpenPrUrl(pr.url) })
            } else if (ship?.ghReady == true) {
                HermesButton("创建 PR", style = HermesButtonStyle.Text, enabled = canPush, onClick = onRequestCreatePr)
            }
        }
    }
}

@Composable
private fun GitFileReviewCard(
    item: GitTurnClassifiedFile,
    showOriginBadge: Boolean,
    allowWriteActions: Boolean,
    writeEnabled: Boolean,
    isPartiallyStaged: Boolean,
    viewingStagedDiff: Boolean,
    expanded: Boolean,
    diffState: GitDiffLoadState?,
    onToggleExpand: () -> Unit,
    onSwitchDiffStage: ((Boolean) -> Unit)?,
    onRetryDiff: () -> Unit,
    onStage: () -> Unit,
    onUnstage: () -> Unit,
    onRequestRevert: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val shape = RoundedCornerShape(16.dp)
    val file = item.file

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(12.dp)
                .testTag("git-file-${file.path}"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onToggleExpand),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                    Modifier
                        .clip(CircleShape)
                        .background(
                            when (file.status) {
                                "A", "?" -> semantic.successContainer
                                "D" -> semantic.dangerContainer
                                "U" -> semantic.warningContainer
                                else -> scheme.primaryContainer
                            },
                            CircleShape,
                        ).padding(horizontal = 8.dp, vertical = 2.dp),
            ) {
                Text(
                    text = file.status,
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    fontWeight = FontWeight.Bold,
                )
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = file.path,
                    color = scheme.onSurface,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (showOriginBadge) {
                        Text(
                            text = item.origin.label,
                            color =
                                when (item.origin) {
                                    GitEditOrigin.AGENT_TURN -> scheme.primary
                                    GitEditOrigin.MIXED_USER_AND_AGENT -> semantic.warning
                                    GitEditOrigin.USER_PREEXISTING -> scheme.onSurfaceVariant
                                },
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    when {
                        isPartiallyStaged -> Text("部分暂存", color = semantic.warning, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        file.staged -> Text("已暂存", color = semantic.success, fontSize = 11.sp)
                    }
                    Text(
                        text = "+${file.added} -${file.removed}",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                    )
                }
            }
            AppIcon(
                name = if (expanded) AppIconName.ChevronDown else AppIconName.ChevronRight,
                size = 18.dp,
                tint = scheme.onSurfaceVariant,
            )
        }

        if (allowWriteActions) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isPartiallyStaged) {
                    HermesButton("暂存", style = HermesButtonStyle.Tonal, enabled = writeEnabled, onClick = onStage)
                    HermesButton("取消暂存", style = HermesButtonStyle.Text, enabled = writeEnabled, onClick = onUnstage)
                } else {
                    HermesButton(
                        text = if (file.staged) "取消暂存" else "暂存",
                        style = HermesButtonStyle.Tonal,
                        enabled = writeEnabled,
                        onClick = if (file.staged) onUnstage else onStage,
                    )
                }
                HermesButton(
                    text = "撤销",
                    style = HermesButtonStyle.Text,
                    destructive = true,
                    enabled = writeEnabled,
                    onClick = onRequestRevert,
                )
            }
        }

        if (expanded) {
            HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.5f))
            if (onSwitchDiffStage != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    HermesFilterChip(
                        label = "已暂存补丁",
                        selected = viewingStagedDiff,
                        onClick = { onSwitchDiffStage(true) },
                    )
                    HermesFilterChip(
                        label = "未暂存补丁",
                        selected = !viewingStagedDiff,
                        onClick = { onSwitchDiffStage(false) },
                    )
                }
            }
            GitDiffBody(
                filePath = file.path,
                diffState = diffState,
                onRetryDiff = onRetryDiff,
            )
        }
    }
}

@Composable
private fun GitDiffBody(
    filePath: String,
    diffState: GitDiffLoadState?,
    onRetryDiff: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    when (diffState) {
        null, GitDiffLoadState.Loading ->
            Text("正在加载补丁…", color = scheme.onSurfaceVariant, fontSize = 12.sp)
        is GitDiffLoadState.Failed ->
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(diffState.message, color = semantic.onDangerContainer, fontSize = 12.sp)
                HermesButton("重试加载补丁", style = HermesButtonStyle.Tonal, onClick = onRetryDiff)
            }
        is GitDiffLoadState.Loaded -> {
            val sections =
                remember(diffState.rawDiff, filePath) {
                    parseGitUnifiedDiff(diffState.rawDiff, fallbackPath = filePath)
                }
            if (sections.isEmpty()) {
                Text("暂无文本差异（可能为空文件或无变更）", color = scheme.onSurfaceVariant, fontSize = 12.sp)
            } else {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(scheme.surface)
                            .horizontalScroll(rememberScrollState())
                            .padding(vertical = 6.dp)
                            .testTag("git-diff-$filePath"),
                ) {
                    sections.forEach { section ->
                        section.lines.forEach { line ->
                            val rowBg =
                                when (line.type) {
                                    GitUnifiedLineType.ADDED -> semantic.successContainer.copy(alpha = 0.45f)
                                    GitUnifiedLineType.REMOVED -> semantic.dangerContainer.copy(alpha = 0.45f)
                                    GitUnifiedLineType.HUNK_HEADER -> scheme.secondaryContainer.copy(alpha = 0.45f)
                                    else -> Color.Transparent
                                }
                            val prefix =
                                when (line.type) {
                                    GitUnifiedLineType.ADDED -> "+"
                                    GitUnifiedLineType.REMOVED -> "-"
                                    GitUnifiedLineType.CONTEXT -> " "
                                    else -> ""
                                }
                            val lineNo =
                                when (line.type) {
                                    GitUnifiedLineType.ADDED -> "   ${line.newLineNumber ?: ""}"
                                    GitUnifiedLineType.REMOVED -> "${line.oldLineNumber ?: ""}   "
                                    GitUnifiedLineType.CONTEXT -> "${line.oldLineNumber ?: ""}:${line.newLineNumber ?: ""}"
                                    else -> ""
                                }
                            Row(
                                modifier = Modifier.fillMaxWidth().background(rowBg).padding(horizontal = 8.dp, vertical = 1.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (lineNo.isNotEmpty()) {
                                    Text(
                                        text = lineNo,
                                        color = scheme.onSurfaceVariant,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                        modifier = Modifier.width(54.dp),
                                    )
                                }
                                Text(
                                    text = "$prefix${line.text}",
                                    color =
                                        when (line.type) {
                                            GitUnifiedLineType.HUNK_HEADER -> scheme.primary
                                            GitUnifiedLineType.META -> scheme.onSurfaceVariant
                                            else -> scheme.onSurface
                                        },
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.5.sp,
                                    lineHeight = 16.sp,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GitPendingActionDialog(
    action: GitPendingAction,
    confirmEnabled: Boolean,
    onUpdateRemoveForce: (Boolean) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val targetLine = "目标：${action.target.targetSummary}"
    when (action) {
        is GitPendingAction.RevertFile -> {
            val scopeWarning =
                when {
                    action.hasStagedChanges && action.hasUnstagedChanges ->
                        "\n注意：该文件同时存在已暂存与未暂存修改，撤销将整文件恢复到 HEAD（一并丢弃已暂存内容）。"
                    action.hasStagedChanges ->
                        "\n注意：该文件包含已暂存修改，撤销将一并清空暂存区与工作区改动。"
                    else -> ""
                }
            val originWarning =
                when {
                    action.origin == GitEditOrigin.MIXED_USER_AND_AGENT ->
                        "\n注意：该文件同时包含用户原有修改与本轮修改，撤销将一并丢弃全部未提交改动。"
                    action.origin == GitEditOrigin.USER_PREEXISTING ->
                        "\n注意：该文件属于原有未提交改动，并非本轮新增。"
                    else -> ""
                }
            val dialogScheme = MaterialTheme.colorScheme
            AlertDialog(
                modifier = Modifier.testTag("git-confirm-dialog"),
                containerColor = dialogScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(28.dp),
                onDismissRequest = onDismiss,
                title = { Text("确认撤销文件修改", style = MaterialTheme.typography.titleMedium, color = dialogScheme.onSurface) },
                text = {
                    Text(
                        "$targetLine\n文件：${action.file}\n\n" +
                            "将丢弃该文件的全部未提交修改（若为未跟踪文件将被删除），且不可撤回。$scopeWarning$originWarning",
                    )
                },
                confirmButton = {
                    HermesButton("确认撤销", style = HermesButtonStyle.Danger, enabled = confirmEnabled, onClick = onConfirm)
                },
                dismissButton = { HermesButton("取消", style = HermesButtonStyle.Tonal, onClick = onDismiss) },
            )
        }
        is GitPendingAction.RevertAll -> {
            val dialogScheme = MaterialTheme.colorScheme
            AlertDialog(
                modifier = Modifier.testTag("git-confirm-dialog"),
                containerColor = dialogScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(28.dp),
                onDismissRequest = onDismiss,
                title = { Text("确认撤销工作区全部修改", style = MaterialTheme.typography.titleMedium, color = dialogScheme.onSurface) },
                text = {
                    Text(
                        "$targetLine\n影响范围：已暂存 ${action.stagedCount} · 未暂存 ${action.unstagedCount} · 未跟踪 ${action.untrackedCount}\n\n" +
                            "将把当前工作树整体恢复到 HEAD 并清理未跟踪文件，不可撤回，确认继续？",
                    )
                },
                confirmButton = {
                    HermesButton("确认撤销全部", style = HermesButtonStyle.Danger, enabled = confirmEnabled, onClick = onConfirm)
                },
                dismissButton = { HermesButton("取消", style = HermesButtonStyle.Tonal, onClick = onDismiss) },
            )
        }
        is GitPendingAction.Push -> {
            val dialogScheme = MaterialTheme.colorScheme
            AlertDialog(
                modifier = Modifier.testTag("git-confirm-dialog"),
                containerColor = dialogScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(28.dp),
                onDismissRequest = onDismiss,
                title = { Text("确认推送到远端", style = MaterialTheme.typography.titleMedium, color = dialogScheme.onSurface) },
                text = {
                    val aheadHint =
                        if (action.ahead > 0) "领先远端 ${action.ahead} 个提交" else "领先 0 个提交（若为新分支将建立远端追踪）"
                    Text("$targetLine\n状态：$aheadHint\n\n推送将更新远端分支，确认继续？")
                },
                confirmButton = { HermesButton("确认推送", enabled = confirmEnabled, onClick = onConfirm) },
                dismissButton = { HermesButton("取消", style = HermesButtonStyle.Tonal, onClick = onDismiss) },
            )
        }
        is GitPendingAction.CreatePr -> {
            val dialogScheme = MaterialTheme.colorScheme
            AlertDialog(
                modifier = Modifier.testTag("git-confirm-dialog"),
                containerColor = dialogScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(28.dp),
                onDismissRequest = onDismiss,
                title = { Text("确认创建 Pull Request", style = MaterialTheme.typography.titleMedium, color = dialogScheme.onSurface) },
                text = {
                    Text("$targetLine\n待推送提交：${action.ahead}\n\n将推送当前分支并创建 PR，确认继续？")
                },
                confirmButton = { HermesButton("创建 PR", enabled = confirmEnabled, onClick = onConfirm) },
                dismissButton = { HermesButton("取消", style = HermesButtonStyle.Tonal, onClick = onDismiss) },
            )
        }
        is GitPendingAction.SwitchBranch -> {
            val dialogScheme = MaterialTheme.colorScheme
            AlertDialog(
                modifier = Modifier.testTag("git-confirm-dialog"),
                containerColor = dialogScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(28.dp),
                onDismissRequest = onDismiss,
                title = { Text("确认切换分支", style = MaterialTheme.typography.titleMedium, color = dialogScheme.onSurface) },
                text = {
                    Text(
                        "$targetLine\n切换至：${action.branch}\n\n" +
                            "当前工作区存在 ${action.dirtyCount} 处未提交修改，切换可能因冲突失败或携带未提交改动，确认继续？",
                    )
                },
                confirmButton = { HermesButton("继续切换", enabled = confirmEnabled, onClick = onConfirm) },
                dismissButton = { HermesButton("取消", style = HermesButtonStyle.Tonal, onClick = onDismiss) },
            )
        }
        is GitPendingAction.SwitchToWorktreeForBranch -> {
            val dialogScheme = MaterialTheme.colorScheme
            AlertDialog(
                modifier = Modifier.testTag("git-confirm-dialog"),
                containerColor = dialogScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(28.dp),
                onDismissRequest = onDismiss,
                title = { Text("切换到已有工作树", style = MaterialTheme.typography.titleMedium, color = dialogScheme.onSurface) },
                text = {
                    Text(
                        "分支 ${action.branch} 已在另一个工作树检出：\n${action.worktreePath}\n\n" +
                            "将直接切换审查目标到该工作树（不修改当前工作树分支），确认切换？",
                    )
                },
                confirmButton = { HermesButton("切换工作树", enabled = confirmEnabled, onClick = onConfirm) },
                dismissButton = { HermesButton("取消", style = HermesButtonStyle.Tonal, onClick = onDismiss) },
            )
        }
        is GitPendingAction.RemoveWorktree -> {
            val dialogScheme = MaterialTheme.colorScheme
            AlertDialog(
                modifier = Modifier.testTag("git-confirm-dialog"),
                containerColor = dialogScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(28.dp),
                onDismissRequest = onDismiss,
                title = { Text("确认移除工作树", style = MaterialTheme.typography.titleMedium, color = dialogScheme.onSurface) },
                text = {
                    val activeHint =
                        if (action.isActiveWorktree) "\n注意：这是当前正在查看的工作树，移除后将自动切回主工作树。" else ""
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("$targetLine\n将移除工作树：\n${action.worktreePath}$activeHint")
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = action.force, onCheckedChange = onUpdateRemoveForce)
                            Text("强制移除（即使包含未提交改动）", fontSize = 12.sp)
                        }
                    }
                },
                confirmButton = {
                    HermesButton("移除", style = HermesButtonStyle.Danger, enabled = confirmEnabled, onClick = onConfirm)
                },
                dismissButton = { HermesButton("取消", style = HermesButtonStyle.Tonal, onClick = onDismiss) },
            )
        }
        is GitPendingAction.AddWorktreeForceDisk -> {
            val dialogScheme = MaterialTheme.colorScheme
            AlertDialog(
                modifier = Modifier.testTag("git-confirm-dialog"),
                containerColor = dialogScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(28.dp),
                onDismissRequest = onDismiss,
                title = { Text("磁盘空间不足", style = MaterialTheme.typography.titleMedium, color = dialogScheme.onSurface) },
                text = { Text("$targetLine\n\n${action.lowDisk.message}") },
                confirmButton = {
                    HermesButton("忽略空间限制并创建", style = HermesButtonStyle.Danger, enabled = confirmEnabled, onClick = onConfirm)
                },
                dismissButton = { HermesButton("取消", style = HermesButtonStyle.Tonal, onClick = onDismiss) },
            )
        }
    }
}

@Composable
private fun GitPrListCard(
    prs: List<GitBranchPrSummary>,
    onOpenPrUrl: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("关联 Pull Requests", color = scheme.onSurface, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
        prs.forEach { pr ->
            HermesListRow(
                title = "#${pr.number} ${pr.title.ifBlank { pr.branch }}",
                subtitle = "${pr.branch} · ${if (pr.draft) "Draft" else pr.state}",
                onClick = { onOpenPrUrl(pr.url) },
            )
        }
    }
}

@Composable
private fun GitCommitDialog(
    target: GitActionTarget,
    message: String,
    generating: Boolean,
    stagedCount: Int,
    changedCount: Int,
    confirmEnabled: Boolean,
    onMessageChange: ((String) -> Unit)?,
    onGenerateMessage: () -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (message: String, push: Boolean) -> Unit,
) {
    val targetSummary = target.targetSummary
    val branchName = target.branchDisplay
    var localMessage by remember(target, message) { mutableStateOf(message) }
    val displayMessage = if (onMessageChange != null) message else localMessage
    var alsoPush by remember(target) { mutableStateOf(false) }

    val dialogScheme = MaterialTheme.colorScheme
    AlertDialog(
        modifier = Modifier.testTag("git-commit-dialog"),
        containerColor = dialogScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        onDismissRequest = onDismiss,
        title = { Text("提交到 $branchName", style = MaterialTheme.typography.titleMedium, color = dialogScheme.onSurface) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(text = "目标：$targetSummary", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    text =
                        if (stagedCount > 0) {
                            "将提交已暂存的 $stagedCount 个文件"
                        } else {
                            "当前无暂存文件，提交时将自动暂存全部 $changedCount 个改动"
                        },
                    fontSize = 12.sp,
                )
                OutlinedTextField(
                    value = displayMessage,
                    onValueChange = { next -> if (onMessageChange != null) onMessageChange(next) else localMessage = next },
                    label = { Text("Commit 信息") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                    maxLines = 5,
                )
                HermesButton(
                    text = if (generating) "正在生成提交信息…" else "生成提交信息",
                    style = HermesButtonStyle.Tonal,
                    leadingIcon = AppIconName.Sparkle,
                    enabled = !generating,
                    onClick = onGenerateMessage,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("提交后立即推送", fontSize = 13.sp)
                    Switch(
                        checked = alsoPush,
                        onCheckedChange = { alsoPush = it },
                        colors = hermesSwitchColors(LocalPalette.current),
                    )
                }
            }
        },
        confirmButton = {
            HermesButton(
                text = if (alsoPush) "提交并推送" else "确认提交",
                enabled = confirmEnabled && displayMessage.isNotBlank() && !generating,
                onClick = { onConfirm(displayMessage.trim(), alsoPush) },
            )
        },
        dismissButton = { HermesButton("取消", style = HermesButtonStyle.Tonal, onClick = onDismiss) },
    )
}

@Composable
private fun GitBranchPickerDialog(
    currentBranch: String?,
    activeRepoPath: String,
    branches: List<GitBranchInfo>,
    sectionError: String?,
    onRefresh: () -> Unit,
    onSelect: (GitBranchInfo) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered =
        remember(branches, query) {
            val needle = query.trim()
            if (needle.isEmpty()) branches else branches.filter { it.name.contains(needle, ignoreCase = true) }
        }
    val normActive = remember(activeRepoPath) { normalizeGitRepoPath(activeRepoPath) }

    val dialogScheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = dialogScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = { Text("切换分支", style = MaterialTheme.typography.titleMedium, color = dialogScheme.onSurface) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (sectionError != null) {
                    Text(sectionError, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                    HermesButton("重新加载分支", style = HermesButtonStyle.Tonal, onClick = onRefresh)
                }
                if (branches.size > 6) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = { Text("筛选分支") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (filtered.isEmpty()) {
                    Text(if (branches.isEmpty()) "暂无可切换的分支" else "没有匹配的分支")
                } else {
                    Column(
                        modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        filtered.forEach { branch ->
                            val otherWt =
                                branch.worktreePath?.takeIf { it.isNotBlank() && normalizeGitRepoPath(it) != normActive }
                            val tags =
                                buildList {
                                    if (branch.isDefault) add("默认")
                                    if (branch.isRemote) add("远端")
                                    if (branch.checkedOut && otherWt == null) add("当前")
                                    if (otherWt != null) add("位于工作树 ${gitRepoDisplayLabel(otherWt)}")
                                }.joinToString(" · ")
                            HermesListRow(
                                title = branch.name,
                                subtitle = tags.ifBlank { null },
                                selected = branch.name == currentBranch,
                                onClick = { onSelect(branch) },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { HermesButton("关闭", style = HermesButtonStyle.Text, onClick = onDismiss) },
    )
}

@Composable
private fun GitWorktreeDialog(
    activePath: String,
    worktrees: List<GitWorktreeEntry>,
    sectionError: String?,
    onRefresh: () -> Unit,
    onSelect: (String) -> Unit,
    onRequestAdd: () -> Unit,
    onRequestRemove: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val normActive = remember(activePath) { normalizeGitRepoPath(activePath) }
    val dialogScheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = dialogScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = { Text("Git 工作树", style = MaterialTheme.typography.titleMedium, color = dialogScheme.onSurface) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (sectionError != null) {
                    Text(sectionError, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                    HermesButton("重新加载工作树", style = HermesButtonStyle.Tonal, onClick = onRefresh)
                }
                if (worktrees.isEmpty()) {
                    Text("暂无工作树信息")
                } else {
                    Column(
                        modifier = Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        worktrees.forEach { wt ->
                            val flags =
                                buildList {
                                    if (wt.isMain) add("主工作树")
                                    if (wt.detached) add("游离 HEAD")
                                    if (wt.locked) add("已锁定")
                                }.joinToString(" · ")
                            HermesListRow(
                                title = wt.branch ?: "(detached)",
                                subtitle = "${wt.path}${if (flags.isNotEmpty()) "\n$flags" else ""}",
                                selected = normalizeGitRepoPath(wt.path) == normActive,
                                onClick = { onSelect(wt.path) },
                                trailingContent =
                                    if (!wt.isMain) {
                                        {
                                            HermesIconButton(
                                                icon = AppIconName.Trash,
                                                contentDescription = "移除工作树",
                                                compact = true,
                                                onClick = { onRequestRemove(wt.path) },
                                            )
                                        }
                                    } else {
                                        null
                                    },
                            )
                        }
                    }
                }
                HermesButton("新建工作树", leadingIcon = AppIconName.Add, onClick = onRequestAdd)
            }
        },
        confirmButton = { HermesButton("关闭", style = HermesButtonStyle.Text, onClick = onDismiss) },
    )
}

@Composable
private fun GitAddWorktreeDialog(
    defaultBase: String,
    onDismiss: () -> Unit,
    onConfirm: (name: String?, branch: String?, base: String?, existingBranch: String?) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var branch by remember { mutableStateOf("") }
    var base by remember(defaultBase) { mutableStateOf(defaultBase) }
    var existingBranch by remember { mutableStateOf("") }

    val dialogScheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = dialogScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = { Text("新建工作树", style = MaterialTheme.typography.titleMedium, color = dialogScheme.onSurface) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("目录名（可选）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    branch,
                    { branch = it },
                    label = { Text("新分支名（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    base,
                    { base = it },
                    label = { Text("基线分支（如 origin/main）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    existingBranch,
                    { existingBranch = it },
                    label = { Text("或检出已有分支（优先于新分支）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            HermesButton(
                text = "创建",
                onClick = {
                    onConfirm(
                        name.trim().ifEmpty { null },
                        branch.trim().ifEmpty { null },
                        base.trim().ifEmpty { null },
                        existingBranch.trim().ifEmpty { null },
                    )
                },
            )
        },
        dismissButton = { HermesButton("取消", style = HermesButtonStyle.Text, onClick = onDismiss) },
    )
}

@Composable
private fun GitRepoPickerDialog(
    activeRepoPath: String,
    discoveredRepos: List<GitDiscoveredRepo>,
    onSelectRepo: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val normActive = remember(activeRepoPath) { normalizeGitRepoPath(activeRepoPath) }
    var customPath by remember(activeRepoPath) { mutableStateOf("") }

    val dialogScheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = dialogScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = { Text("切换 Git 仓库", style = MaterialTheme.typography.titleMedium, color = dialogScheme.onSurface) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (discoveredRepos.isNotEmpty()) {
                    Column(
                        modifier = Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        discoveredRepos.forEach { repo ->
                            val subtitle = if (repo.sessions > 0) "${repo.root} · ${repo.sessions} 个会话" else repo.root
                            HermesListRow(
                                title = repo.label,
                                subtitle = subtitle,
                                selected = normalizeGitRepoPath(repo.root) == normActive,
                                onClick = { onSelectRepo(repo.root) },
                            )
                        }
                    }
                } else {
                    Text("可输入远端服务器上的仓库绝对路径进行切换。", fontSize = 12.sp)
                }
                OutlinedTextField(
                    value = customPath,
                    onValueChange = { customPath = it },
                    label = { Text("仓库路径") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                HermesButton(
                    text = "切换到该路径",
                    style = HermesButtonStyle.Tonal,
                    enabled = customPath.isNotBlank(),
                    onClick = { onSelectRepo(customPath.trim()) },
                )
            }
        },
        confirmButton = { HermesButton("关闭", style = HermesButtonStyle.Text, onClick = onDismiss) },
    )
}

@Composable
private fun GitReceiptBanner(
    receipt: TaskReceipt,
    needsReconciliation: Boolean,
    loading: Boolean,
    onReconcileRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    val tone =
        when (receipt) {
            is TaskReceipt.Completed -> HermesStateTone.Ok
            is TaskReceipt.Refused -> HermesStateTone.Error
            is TaskReceipt.Unconfirmed,
            is TaskReceipt.Acknowledged,
            -> HermesStateTone.Warn
        }
    val actions =
        buildList {
            if (needsReconciliation || receipt is TaskReceipt.Unconfirmed || receipt is TaskReceipt.Acknowledged) {
                add(HermesBannerAction(label = "刷新状态", enabled = !loading, onClick = onReconcileRefresh))
            }
            if (!needsReconciliation) {
                add(HermesBannerAction(label = "知道了", onClick = onDismiss))
            }
        }
    HermesStateBanner(
        title = receipt.message,
        tone = tone,
        actions = actions,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("git-receipt-banner"),
    )
}

@Composable
private fun GitGuidanceCard(
    title: String,
    body: String,
    primaryLabel: String? = null,
    onPrimary: () -> Unit = {},
    secondaryLabel: String? = null,
    onSecondary: () -> Unit = {},
    tag: String? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(14.dp)
                .then(if (tag != null) Modifier.testTag(tag) else Modifier),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(text = title, color = scheme.onSurface, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
        Text(text = body, color = scheme.onSurfaceVariant, fontSize = 12.5.sp)
        if (primaryLabel != null || secondaryLabel != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (primaryLabel != null) {
                    HermesButton(primaryLabel, style = HermesButtonStyle.Tonal, onClick = onPrimary)
                }
                if (secondaryLabel != null) {
                    HermesButton(secondaryLabel, style = HermesButtonStyle.Text, onClick = onSecondary)
                }
            }
        }
    }
}

@Composable
private fun GitInlineBanner(
    text: String,
    tone: HermesStateTone,
    horizontalPadding: Dp = 16.dp,
    tag: String? = null,
) {
    HermesStateBanner(
        title = text,
        tone = tone,
        modifier =
            Modifier
                .padding(horizontal = horizontalPadding, vertical = 4.dp)
                .then(if (tag != null) Modifier.testTag(tag) else Modifier),
    )
}
