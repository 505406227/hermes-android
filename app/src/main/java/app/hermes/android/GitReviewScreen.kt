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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesEmptyStateArt
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular

internal fun gitReviewRowKey(
    scope: GitReviewScope,
    file: GitReviewFile,
): String = "${scope.wireValue}:${file.staged}:${file.path}"

@Immutable
internal data class GitReviewUiState(
    val serverLabel: String = "本机",
    val repoPath: String = "",
    val repoLabel: String = "",
    val worktreeLabel: String = "主工作树",
    val isLinkedWorktree: Boolean = false,
    val status: GitRepoStatus? = null,
    val scope: GitReviewScope = GitReviewScope.LAST_TURN,
    val lastTurnClassified: List<GitTurnClassifiedFile> = emptyList(),
    val reviewFiles: List<GitReviewFile> = emptyList(),
    val diffCache: Map<String, String> = emptyMap(),
    val branches: List<GitBranchInfo> = emptyList(),
    val baseBranches: List<GitBaseBranchInfo> = emptyList(),
    val worktrees: List<GitWorktreeEntry> = emptyList(),
    val discoveredRepos: List<GitDiscoveredRepo> = emptyList(),
    val shipInfo: GitShipInfo? = null,
    val prList: GitPrListResult? = null,
    val ghAuth: GitGhAuthStatus? = null,
    val draftCommitMessage: String = "",
    val lowDiskPrompt: GitWorktreeAddResult.LowDisk? = null,
    val loading: Boolean = false,
    val busyAction: String? = null,
    val error: String? = null,
    val notice: String? = null,
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun GitReviewScreen(
    state: GitReviewUiState,
    isSplitPane: Boolean = false,
    onSelectScope: (GitReviewScope) -> Unit = {},
    onRefresh: () -> Unit = {},
    onLoadFileDiff: (file: String, staged: Boolean) -> Unit = { _, _ -> },
    onStageFile: (file: String?) -> Unit = {},
    onUnstageFile: (file: String?) -> Unit = {},
    onRevertFile: (file: String?) -> Unit = {},
    onGenerateCommitMessage: () -> Unit = {},
    onCommit: (message: String, push: Boolean) -> Unit = { _, _ -> },
    onPush: () -> Unit = {},
    onCreatePr: () -> Unit = {},
    onOpenPrUrl: (String) -> Unit = {},
    onSwitchBranch: (String) -> Unit = {},
    onSelectWorktree: (String) -> Unit = {},
    onAddWorktree: (name: String?, branch: String?, base: String?, existingBranch: String?, ignoreDiskSpace: Boolean) -> Unit =
        { _, _, _, _, _ -> },
    onRemoveWorktree: (worktreePath: String, force: Boolean) -> Unit = { _, _ -> },
    onSelectRepo: (String) -> Unit = {},
    onDismissLowDisk: () -> Unit = {},
    onBack: () -> Unit = {},
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    BackHandler(enabled = !isSplitPane, onBack = onBack)

    val expandedFiles = remember { mutableStateMapOf<String, Boolean>() }
    var originFilter by rememberSaveable { mutableStateOf<GitEditOrigin?>(null) }
    var showCommitDialog by rememberSaveable { mutableStateOf(false) }
    var showPushConfirm by rememberSaveable { mutableStateOf(false) }
    var showCreatePrConfirm by rememberSaveable { mutableStateOf(false) }
    var revertTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var showRevertAllConfirm by rememberSaveable { mutableStateOf(false) }
    var showBranchDialog by rememberSaveable { mutableStateOf(false) }
    var showWorktreeDialog by rememberSaveable { mutableStateOf(false) }
    var showAddWorktreeDialog by rememberSaveable { mutableStateOf(false) }
    var pendingWorktreeName by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingWorktreeBranch by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingWorktreeBase by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingWorktreeExisting by rememberSaveable { mutableStateOf<String?>(null) }
    var removeWorktreeTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var showRepoDialog by rememberSaveable { mutableStateOf(false) }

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
                    HermesIconButton(
                        icon = AppIconName.Refresh,
                        contentDescription = "刷新 Git 状态",
                        onClick = onRefresh,
                        enabled = !state.loading,
                    )
                },
            )
        }

        // Explicit Server / Repo / Worktree / Branch scope header
        GitScopeHeaderCard(
            state = state,
            onOpenRepos = { showRepoDialog = true },
            onOpenWorktrees = { showWorktreeDialog = true },
            onOpenBranches = { showBranchDialog = true },
        )

        // Scope selector: Last Turn ("本轮变更") / Uncommitted ("工作区") / Branch ("分支对比")
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
        ) {
            HermesSegmentedControl(
                options = GitReviewScope.entries.map { it.label },
                selectedIndex = GitReviewScope.entries.indexOf(state.scope).coerceAtLeast(0),
                onSelect = { idx ->
                    val chosen = GitReviewScope.entries.getOrElse(idx) { GitReviewScope.LAST_TURN }
                    if (chosen != state.scope) onSelectScope(chosen)
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (!state.error.isNullOrBlank()) {
            GitInlineBanner(
                text = state.error,
                containerColor = semantic.dangerContainer,
                contentColor = semantic.onDangerContainer,
            )
        } else if (!state.notice.isNullOrBlank()) {
            GitInlineBanner(
                text = state.notice,
                containerColor = semantic.successContainer,
                contentColor = semantic.onSuccessContainer,
            )
        }

        val activeFiles: List<GitTurnClassifiedFile> =
            when (state.scope) {
                GitReviewScope.LAST_TURN -> {
                    val base = state.lastTurnClassified
                    if (originFilter == null) base else base.filter { it.origin == originFilter }
                }
                GitReviewScope.UNCOMMITTED,
                GitReviewScope.BRANCH,
                -> state.reviewFiles.map { GitTurnClassifiedFile(it, GitEditOrigin.AGENT_TURN, it.added, it.removed) }
            }

        RefreshableContent(
            refreshing = state.loading,
            onRefresh = onRefresh,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (state.scope == GitReviewScope.LAST_TURN) {
                    item(key = "last_turn_banner") {
                        GitLastTurnSummaryCard(
                            classified = state.lastTurnClassified,
                            selectedFilter = originFilter,
                            onSelectFilter = { originFilter = it },
                        )
                    }
                }

                // Write actions + PR summary bar
                item(key = "write_actions") {
                    GitWriteActionsCard(
                        state = state,
                        onStageAll = { onStageFile(null) },
                        onUnstageAll = { onUnstageFile(null) },
                        onRevertAll = { showRevertAllConfirm = true },
                        onOpenCommit = { showCommitDialog = true },
                        onRequestPush = { showPushConfirm = true },
                        onRequestCreatePr = { showCreatePrConfirm = true },
                        onOpenPrUrl = onOpenPrUrl,
                    )
                }

                if (activeFiles.isEmpty()) {
                    item(key = "empty") {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            HermesEmptyStateArt(size = 96.dp)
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
                } else {
                    items(items = activeFiles, key = { gitReviewRowKey(state.scope, it.file) }) { row ->
                        val rowKey = gitReviewRowKey(state.scope, row.file)
                        val expanded = expandedFiles[rowKey] == true
                        GitFileReviewCard(
                            item = row,
                            showOriginBadge = state.scope == GitReviewScope.LAST_TURN,
                            allowWriteActions = state.scope != GitReviewScope.BRANCH,
                            expanded = expanded,
                            rawDiff = state.diffCache[rowKey] ?: state.diffCache[row.file.path],
                            busy = state.busyAction != null,
                            onToggleExpand = {
                                val next = !expanded
                                expandedFiles[rowKey] = next
                                if (next) onLoadFileDiff(row.file.path, row.file.staged)
                            },
                            onToggleStage = {
                                if (row.file.staged) onUnstageFile(row.file.path) else onStageFile(row.file.path)
                            },
                            onRequestRevert = { revertTarget = row.file.path },
                        )
                    }
                }

                // Related PRs list if loaded
                val prs = state.prList?.prs.orEmpty()
                if (prs.isNotEmpty()) {
                    item(key = "pr_list") {
                        GitPrListCard(prs = prs, onOpenPrUrl = onOpenPrUrl)
                    }
                }

                item(key = "spacer") { Spacer(Modifier.height(16.dp)) }
            }
        }
    }

    if (showCommitDialog) {
        GitCommitDialog(
            branchName = state.status?.branch ?: "HEAD",
            initialMessage = state.draftCommitMessage,
            stagedCount = state.status?.staged ?: 0,
            changedCount = state.status?.changed ?: 0,
            onGenerateMessage = onGenerateCommitMessage,
            onDismiss = { showCommitDialog = false },
            onConfirm = { msg, push ->
                showCommitDialog = false
                onCommit(msg, push)
            },
        )
    }

    if (showPushConfirm) {
        val branch = state.status?.branch ?: "当前分支"
        val ahead = state.status?.ahead ?: 0
        AlertDialog(
            onDismissRequest = { showPushConfirm = false },
            title = { Text("确认推送到远端") },
            text = {
                Text(
                    "目标服务器：${state.serverLabel}\n" +
                        "仓库：${state.repoLabel.ifBlank { state.repoPath }}\n" +
                        "分支：$branch（领先 $ahead 个提交）\n\n" +
                        "推送将更新远端分支，确认继续？",
                )
            },
            confirmButton = {
                HermesButton(
                    text = "确认推送",
                    onClick = {
                        showPushConfirm = false
                        onPush()
                    },
                )
            },
            dismissButton = {
                HermesButton(
                    text = "取消",
                    style = HermesButtonStyle.Text,
                    onClick = { showPushConfirm = false },
                )
            },
        )
    }

    if (showCreatePrConfirm) {
        val branch = state.status?.branch ?: "当前分支"
        AlertDialog(
            onDismissRequest = { showCreatePrConfirm = false },
            title = { Text("确认创建 Pull Request") },
            text = {
                Text(
                    "将为分支 $branch 推送提交并调用 gh pr create --fill 创建 PR。\n" +
                        "仓库：${state.repoLabel.ifBlank { state.repoPath }}",
                )
            },
            confirmButton = {
                HermesButton(
                    text = "创建 PR",
                    onClick = {
                        showCreatePrConfirm = false
                        onCreatePr()
                    },
                )
            },
            dismissButton = {
                HermesButton(
                    text = "取消",
                    style = HermesButtonStyle.Text,
                    onClick = { showCreatePrConfirm = false },
                )
            },
        )
    }

    if (revertTarget != null || showRevertAllConfirm) {
        val target = revertTarget
        AlertDialog(
            onDismissRequest = {
                revertTarget = null
                showRevertAllConfirm = false
            },
            title = { Text(if (target == null) "确认撤销全部修改" else "确认撤销文件修改") },
            text = {
                Text(
                    if (target == null) {
                        "将把当前工作树恢复到 HEAD，并清理未跟踪文件。该操作不可撤回，确认继续？"
                    } else {
                        "将撤销 $target 的未提交修改（若为未跟踪文件将被删除）。该操作不可撤回，确认继续？"
                    },
                )
            },
            confirmButton = {
                HermesButton(
                    text = "确认撤销",
                    style = HermesButtonStyle.Danger,
                    onClick = {
                        val fileToRevert = target
                        revertTarget = null
                        showRevertAllConfirm = false
                        onRevertFile(fileToRevert)
                    },
                )
            },
            dismissButton = {
                HermesButton(
                    text = "取消",
                    style = HermesButtonStyle.Text,
                    onClick = {
                        revertTarget = null
                        showRevertAllConfirm = false
                    },
                )
            },
        )
    }

    if (showBranchDialog) {
        GitBranchPickerDialog(
            currentBranch = state.status?.branch,
            branches = state.branches,
            onSelect = { branch ->
                showBranchDialog = false
                onSwitchBranch(branch)
            },
            onDismiss = { showBranchDialog = false },
        )
    }

    if (showWorktreeDialog) {
        GitWorktreeDialog(
            activePath = state.repoPath,
            worktrees = state.worktrees,
            onSelect = { wtPath ->
                showWorktreeDialog = false
                onSelectWorktree(wtPath)
            },
            onRequestAdd = {
                showWorktreeDialog = false
                showAddWorktreeDialog = true
            },
            onRequestRemove = { wtPath ->
                showWorktreeDialog = false
                removeWorktreeTarget = wtPath
            },
            onDismiss = { showWorktreeDialog = false },
        )
    }

    if (showAddWorktreeDialog) {
        GitAddWorktreeDialog(
            baseBranches = state.baseBranches,
            onDismiss = { showAddWorktreeDialog = false },
            onConfirm = { name, branch, base, existingBranch ->
                showAddWorktreeDialog = false
                pendingWorktreeName = name
                pendingWorktreeBranch = branch
                pendingWorktreeBase = base
                pendingWorktreeExisting = existingBranch
                onAddWorktree(name, branch, base, existingBranch, false)
            },
        )
    }

    if (removeWorktreeTarget != null) {
        val targetPath = removeWorktreeTarget.orEmpty()
        var forceRemove by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { removeWorktreeTarget = null },
            title = { Text("确认移除 Worktree") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("将移除工作树：\n$targetPath")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = forceRemove, onCheckedChange = { forceRemove = it })
                        Text("强制移除（即使包含未提交改动）", fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                HermesButton(
                    text = "移除",
                    style = HermesButtonStyle.Danger,
                    onClick = {
                        removeWorktreeTarget = null
                        onRemoveWorktree(targetPath, forceRemove)
                    },
                )
            },
            dismissButton = {
                HermesButton(
                    text = "取消",
                    style = HermesButtonStyle.Text,
                    onClick = { removeWorktreeTarget = null },
                )
            },
        )
    }

    if (state.lowDiskPrompt != null) {
        AlertDialog(
            onDismissRequest = onDismissLowDisk,
            title = { Text("磁盘空间不足") },
            text = { Text(state.lowDiskPrompt.message) },
            confirmButton = {
                HermesButton(
                    text = "忽略空间限制并创建",
                    style = HermesButtonStyle.Danger,
                    onClick = {
                        onDismissLowDisk()
                        onAddWorktree(
                            pendingWorktreeName,
                            pendingWorktreeBranch,
                            pendingWorktreeBase,
                            pendingWorktreeExisting,
                            true,
                        )
                    },
                )
            },
            dismissButton = {
                HermesButton(
                    text = "取消",
                    style = HermesButtonStyle.Text,
                    onClick = onDismissLowDisk,
                )
            },
        )
    }

    if (showRepoDialog) {
        AlertDialog(
            onDismissRequest = { showRepoDialog = false },
            title = { Text("切换 Git 仓库") },
            text = {
                if (state.discoveredRepos.isEmpty()) {
                    Text("暂未发现其他仓库，请先在项目设置中配置扫描根目录。")
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        state.discoveredRepos.forEach { repo ->
                            HermesListRow(
                                title = repo.label,
                                subtitle = "${repo.root} · ${repo.sessions} 个会话",
                                selected = repo.root == state.repoPath,
                                onClick = {
                                    showRepoDialog = false
                                    onSelectRepo(repo.root)
                                },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                HermesButton(
                    text = "关闭",
                    style = HermesButtonStyle.Text,
                    onClick = { showRepoDialog = false },
                )
            },
        )
    }
}

@Composable
private fun GitScopeHeaderCard(
    state: GitReviewUiState,
    onOpenRepos: () -> Unit,
    onOpenWorktrees: () -> Unit,
    onOpenBranches: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    val status = state.status
    val branchLabel =
        when {
            status == null -> "未检测到 Git 仓库"
            status.detached -> "HEAD (游离)"
            else -> status.branch ?: "HEAD"
        }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "${state.serverLabel} · ${state.repoLabel.ifBlank { state.repoPath.ifBlank { "未选择仓库" } }}",
                    color = scheme.onSurface,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${state.worktreeLabel}${if (state.isLinkedWorktree) " (Linked)" else ""} · $branchLabel",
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
                label = "分支: $branchLabel",
                selected = false,
                onClick = onOpenBranches,
            )
            HermesFilterChip(
                label = "Worktree (${state.worktrees.size})",
                selected = state.isLinkedWorktree,
                onClick = onOpenWorktrees,
            )
            HermesFilterChip(
                label = "仓库 (${state.discoveredRepos.size.coerceAtLeast(1)})",
                selected = false,
                onClick = onOpenRepos,
            )
            if (status != null && (status.ahead > 0 || status.behind > 0)) {
                HermesFilterChip(
                    label = "↑${status.ahead} ↓${status.behind}",
                    selected = true,
                    onClick = {},
                )
            }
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
            Text(
                text = "本轮改了什么",
                color = scheme.onSurface,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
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
                count = classified.size,
                selected = selectedFilter == null,
                onClick = { onSelectFilter(null) },
            )
            HermesFilterChip(
                label = GitEditOrigin.AGENT_TURN.label,
                count = agentCount,
                selected = selectedFilter == GitEditOrigin.AGENT_TURN,
                onClick = { onSelectFilter(GitEditOrigin.AGENT_TURN) },
            )
            HermesFilterChip(
                label = GitEditOrigin.MIXED_USER_AND_AGENT.label,
                count = mixedCount,
                selected = selectedFilter == GitEditOrigin.MIXED_USER_AND_AGENT,
                onClick = { onSelectFilter(GitEditOrigin.MIXED_USER_AND_AGENT) },
            )
            HermesFilterChip(
                label = GitEditOrigin.USER_PREEXISTING.label,
                count = userCount,
                selected = selectedFilter == GitEditOrigin.USER_PREEXISTING,
                onClick = { onSelectFilter(GitEditOrigin.USER_PREEXISTING) },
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
    val enabled = state.busyAction == null && state.repoPath.isNotBlank()

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HermesButton(text = "全部暂存", style = HermesButtonStyle.Tonal, enabled = enabled, onClick = onStageAll)
            HermesButton(text = "取消暂存", style = HermesButtonStyle.Tonal, enabled = enabled, onClick = onUnstageAll)
            HermesButton(text = "提交", style = HermesButtonStyle.Primary, enabled = enabled, onClick = onOpenCommit)
            HermesButton(text = "推送", style = HermesButtonStyle.Tonal, enabled = enabled, onClick = onRequestPush)
            HermesButton(text = "撤销全部", style = HermesButtonStyle.Danger, enabled = enabled, onClick = onRevertAll)
        }
        val ship = state.shipInfo
        val pr = ship?.pr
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
                        state.ghAuth?.available == false -> "服务器未安装 gh CLI"
                        else -> "未登录 gh，PR 功能受限"
                    },
                color = scheme.onSurfaceVariant,
                fontSize = 12.sp,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (pr != null) {
                HermesButton(
                    text = "查看 PR",
                    style = HermesButtonStyle.Text,
                    onClick = { onOpenPrUrl(pr.url) },
                )
            } else if (ship?.ghReady == true) {
                HermesButton(
                    text = "创建 PR",
                    style = HermesButtonStyle.Text,
                    enabled = enabled,
                    onClick = onRequestCreatePr,
                )
            }
        }
    }
}

@Composable
private fun GitFileReviewCard(
    item: GitTurnClassifiedFile,
    showOriginBadge: Boolean,
    allowWriteActions: Boolean,
    expanded: Boolean,
    rawDiff: String?,
    busy: Boolean,
    onToggleExpand: () -> Unit,
    onToggleStage: () -> Unit,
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
                .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpand),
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
                    if (file.staged) {
                        Text("已暂存", color = semantic.success, fontSize = 11.sp)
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesButton(
                    text = if (file.staged) "取消暂存" else "暂存",
                    style = HermesButtonStyle.Tonal,
                    enabled = !busy,
                    onClick = onToggleStage,
                )
                HermesButton(
                    text = "撤销",
                    style = HermesButtonStyle.Text,
                    destructive = true,
                    enabled = !busy,
                    onClick = onRequestRevert,
                )
            }
        }

        if (expanded) {
            HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.5f))
            val sections = remember(rawDiff, file.path) { parseGitUnifiedDiff(rawDiff.orEmpty(), fallbackPath = file.path) }
            if (rawDiff == null) {
                Text("正在加载 Diff…", color = scheme.onSurfaceVariant, fontSize = 12.sp)
            } else if (sections.isEmpty()) {
                Text("暂无文本差异（可能为空文件或无变更）", color = scheme.onSurfaceVariant, fontSize = 12.sp)
            } else {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(scheme.surface)
                            .horizontalScroll(rememberScrollState())
                            .padding(vertical = 6.dp),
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
    branchName: String,
    initialMessage: String,
    stagedCount: Int,
    changedCount: Int,
    onGenerateMessage: () -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (message: String, push: Boolean) -> Unit,
) {
    var message by remember(initialMessage) { mutableStateOf(initialMessage) }
    var alsoPush by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("提交到 $branchName") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
                    value = message,
                    onValueChange = { message = it },
                    label = { Text("Commit 信息") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                    maxLines = 5,
                )
                HermesButton(
                    text = "生成提交信息",
                    style = HermesButtonStyle.Tonal,
                    leadingIcon = AppIconName.Sparkle,
                    onClick = onGenerateMessage,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("提交后立即推送", fontSize = 13.sp)
                    Switch(checked = alsoPush, onCheckedChange = { alsoPush = it })
                }
            }
        },
        confirmButton = {
            HermesButton(
                text = if (alsoPush) "提交并推送" else "确认提交",
                enabled = message.isNotBlank(),
                onClick = { onConfirm(message.trim(), alsoPush) },
            )
        },
        dismissButton = {
            HermesButton(text = "取消", style = HermesButtonStyle.Text, onClick = onDismiss)
        },
    )
}

@Composable
private fun GitBranchPickerDialog(
    currentBranch: String?,
    branches: List<GitBranchInfo>,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("切换分支") },
        text = {
            if (branches.isEmpty()) {
                Text("暂无可切换的分支")
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    branches.take(20).forEach { branch ->
                        val tags =
                            buildList {
                                if (branch.isDefault) add("默认")
                                if (branch.isRemote) add("远端")
                                if (branch.checkedOut) add("已检出")
                            }.joinToString(" · ")
                        HermesListRow(
                            title = branch.name,
                            subtitle = tags.ifBlank { null },
                            selected = branch.name == currentBranch,
                            onClick = { onSelect(branch.name) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            HermesButton(text = "关闭", style = HermesButtonStyle.Text, onClick = onDismiss)
        },
    )
}

@Composable
private fun GitWorktreeDialog(
    activePath: String,
    worktrees: List<GitWorktreeEntry>,
    onSelect: (String) -> Unit,
    onRequestAdd: () -> Unit,
    onRequestRemove: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Git Worktrees") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (worktrees.isEmpty()) {
                    Text("暂无 Worktree 信息")
                } else {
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
                            selected = wt.path == activePath,
                            onClick = { onSelect(wt.path) },
                            trailingContent =
                                if (!wt.isMain) {
                                    {
                                        HermesIconButton(
                                            icon = AppIconName.Trash,
                                            contentDescription = "移除 Worktree",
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
                HermesButton(
                    text = "新建 Worktree",
                    leadingIcon = AppIconName.Add,
                    onClick = onRequestAdd,
                )
            }
        },
        confirmButton = {
            HermesButton(text = "关闭", style = HermesButtonStyle.Text, onClick = onDismiss)
        },
    )
}

@Composable
private fun GitAddWorktreeDialog(
    baseBranches: List<GitBaseBranchInfo>,
    onDismiss: () -> Unit,
    onConfirm: (name: String?, branch: String?, base: String?, existingBranch: String?) -> Unit,
) {
    val defaultBase = baseBranches.firstOrNull { it.isDefault }?.name.orEmpty()
    var name by remember { mutableStateOf("") }
    var branch by remember { mutableStateOf("") }
    var base by remember(defaultBase) { mutableStateOf(defaultBase) }
    var existingBranch by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建 Worktree") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("目录名（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = branch,
                    onValueChange = { branch = it },
                    label = { Text("新分支名（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = base,
                    onValueChange = { base = it },
                    label = { Text("基线分支（如 origin/main）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = existingBranch,
                    onValueChange = { existingBranch = it },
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
        dismissButton = {
            HermesButton(text = "取消", style = HermesButtonStyle.Text, onClick = onDismiss)
        },
    )
}

@Composable
private fun GitInlineBanner(
    text: String,
    containerColor: Color,
    contentColor: Color,
) {
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(containerColor)
                .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(text = text, color = contentColor, fontSize = 12.sp)
    }
}
