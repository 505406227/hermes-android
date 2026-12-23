package app.hermes.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.LocalHermesReducedMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class GitReviewDeviceTest {
    @get:Rule val ui = createComposeRule()

    private fun dirtyStatus(
        branch: String,
        file: String,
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
            added = 3,
            removed = 1,
            files = listOf(GitStatusFile(file, staged = false, unstaged = true, untracked = false, conflicted = false)),
        )

    @Test
    fun switchingRepoAWithExpandedSameNamedFileToRepoBClearsOldPatchAndShowsScopedConfirm() {
        val file = GitReviewFile("README.md", added = 3, removed = 1, status = "M", staged = false)
        val keyA = gitReviewRowKey(GitReviewScope.UNCOMMITTED, file, "/repos/repo-a", "rev-a")
        val keyB = gitReviewRowKey(GitReviewScope.UNCOMMITTED, file, "/repos/repo-b", "rev-b")
        var state by mutableStateOf(
            GitReviewUiState(
                serverLabel = "远端主机",
                profileLabel = "开发伙伴",
                ownerKey = "owner-1",
                repoPath = "/repos/repo-a",
                repoLabel = "repo-a",
                headSha = "aaaa111",
                diffRevision = "rev-a",
                status = dirtyStatus("feat/a", "README.md"),
                scope = GitReviewScope.UNCOMMITTED,
                reviewFiles = listOf(file),
                expandedKeys = setOf(keyA),
                diffStates = mapOf(keyA to GitDiffLoadState.Loaded("@@ -1,1 +1,1 @@\n-old\n+PATCH_FROM_REPO_A\n")),
            ),
        )
        ui.setContent {
            HermesTheme(HermesThemePackSpec()) {
                CompositionLocalProvider(LocalHermesReducedMotion provides true) {
                    Box(Modifier.fillMaxSize()) {
                        GitReviewScreen(
                            state = state,
                            onToggleFileExpanded = { target ->
                                val key = gitReviewRowKey(state.scope, target, state.repoPath, state.diffRevision)
                                state = state.copy(expandedKeys = setOf(key))
                            },
                        )
                    }
                }
            }
        }
        ui.onNodeWithText("+PATCH_FROM_REPO_A", substring = true).assertIsDisplayed()

        // Switch to repo B with same-named README.md: repo A patch must disappear completely.
        ui.runOnIdle {
            state =
                state.copy(
                    repoPath = "/repos/repo-b",
                    repoLabel = "repo-b",
                    headSha = "bbbb222",
                    diffRevision = "rev-b",
                    status = dirtyStatus("feat/b", "README.md"),
                    expandedKeys = emptySet(),
                    diffStates = mapOf(keyB to GitDiffLoadState.Loaded("@@ -1,1 +1,1 @@\n-old\n+PATCH_FROM_REPO_B\n")),
                )
        }
        ui.onNodeWithText("PATCH_FROM_REPO_A", substring = true).assertDoesNotExist()
        ui.onNodeWithText("README.md").performClick()
        ui.onNodeWithText("+PATCH_FROM_REPO_B", substring = true).assertIsDisplayed()

        // Anchored confirmation dialog displays the exact target repository and branch.
        ui.runOnIdle {
            val targetB =
                GitActionTarget(
                    ownerKey = "owner-1",
                    serverLabel = "远端主机",
                    repoPath = "/repos/repo-b",
                    repoLabel = "repo-b",
                    worktreeLabel = "主工作树",
                    branch = "feat/b",
                    detached = false,
                    headSha = "bbbb222",
                    statusSignature = gitStatusSignature(state.status),
                    scope = GitReviewScope.UNCOMMITTED,
                    refreshEpoch = 2L,
                )
            state = state.copy(pendingAction = GitPendingAction.RevertFile(targetB, "README.md", staged = false, status = "M"))
        }
        ui.onNodeWithTag("git-confirm-dialog").assertIsDisplayed()
        ui.onNodeWithText("repo-b · 主工作树 · feat/b", substring = true).assertIsDisplayed()
    }

    @Test
    fun partialRefreshFailureNeverShowsCleanWorkspaceAndAllowsManualRetry() {
        var refreshClicks = 0
        val state =
            GitReviewUiState(
                serverLabel = "远端主机",
                ownerKey = "owner-1",
                repoPath = "/repos/repo-a",
                repoLabel = "repo-a",
                status = dirtyStatus("main", "App.kt"),
                scope = GitReviewScope.UNCOMMITTED,
                reviewFiles = emptyList(),
                sectionErrors = mapOf(GitReviewSection.FILES to "变更文件列表请求超时"),
                error = "变更文件列表请求超时",
            )
        ui.setContent {
            HermesTheme(HermesThemePackSpec()) {
                CompositionLocalProvider(LocalHermesReducedMotion provides true) {
                    GitReviewScreen(state = state, onRefresh = { refreshClicks++ })
                }
            }
        }
        ui.onNodeWithText("工作区干净，没有未提交修改").assertDoesNotExist()
        ui.onNodeWithTag("git-partial-error").assertIsDisplayed()
        ui.onNodeWithText("重新读取").performClick()
        ui.runOnIdle { assertEquals(1, refreshClicks) }
    }

    @Test
    fun lastTurnWithoutBaselineHidesRevertAllAndGuidesSwitchToWorkspace() {
        var selectedScope: GitReviewScope? = null
        val state =
            GitReviewUiState(
                serverLabel = "远端主机",
                ownerKey = "owner-1",
                repoPath = "/repos/repo-a",
                repoLabel = "repo-a",
                status = dirtyStatus("main", "App.kt"),
                scope = GitReviewScope.LAST_TURN,
                lastTurnState = GitLastTurnState.UNAVAILABLE,
                lastTurnNotice = "暂无可靠的本轮改动基线，无法区分本轮与原有修改，请切换到“工作区”查看全部更改。",
                lastTurnClassified = emptyList(),
            )
        ui.setContent {
            HermesTheme(HermesThemePackSpec()) {
                CompositionLocalProvider(LocalHermesReducedMotion provides true) {
                    GitReviewScreen(
                        state = state,
                        onSelectScope = { selectedScope = it },
                    )
                }
            }
        }
        ui.onNodeWithText("撤销全部").assertDoesNotExist()
        ui.onNodeWithTag("git-last-turn-notice").assertIsDisplayed()
        ui.onNodeWithText("查看工作区变更").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(GitReviewScope.UNCOMMITTED, selectedScope) }
    }

    @Test
    fun unconfirmedReceiptAndRevokedAuthLockWriteButtonsAndHideStaleFiles() {
        var reconciledClicks = 0
        val file = GitReviewFile("App.kt", added = 2, removed = 0, status = "M", staged = false)
        var state by mutableStateOf(
            GitReviewUiState(
                serverLabel = "远端主机",
                ownerKey = "owner-1",
                repoPath = "/repos/repo-a",
                repoLabel = "repo-a",
                status = dirtyStatus("main", "App.kt"),
                scope = GitReviewScope.UNCOMMITTED,
                reviewFiles = listOf(file),
                needsReconciliation = true,
                receipt = TaskReceipt.Unconfirmed("网络中断，提交可能已在服务端生效。请手动刷新核对，系统不会自动重发。"),
            ),
        )
        ui.setContent {
            HermesTheme(HermesThemePackSpec()) {
                CompositionLocalProvider(LocalHermesReducedMotion provides true) {
                    GitReviewScreen(state = state, onRefresh = { reconciledClicks++ })
                }
            }
        }
        ui.onNodeWithTag("git-receipt-banner").assertIsDisplayed()
        ui.onNodeWithText("提交").assertIsNotEnabled()
        ui.onNodeWithText("撤销全部").assertIsNotEnabled()
        ui.onNodeWithText("知道了").assertDoesNotExist()
        ui.onNodeWithText("刷新核对").assertIsDisplayed().performClick()
        ui.runOnIdle { assertTrue(reconciledClicks == 1) }

        // Once authorization is revoked, stale files and action buttons disappear completely.
        ui.runOnIdle {
            state =
                GitReviewUiState(
                    serverLabel = "远端主机",
                    ownerKey = "owner-1",
                    authorizationRevoked = true,
                    error = GIT_REVOKED_MESSAGE,
                )
        }
        ui.onNodeWithTag("git-revoked-notice").assertIsDisplayed()
        ui.onNodeWithText("App.kt").assertDoesNotExist()
        ui.onNodeWithText("提交").assertDoesNotExist()
    }

    @Test
    fun serverBaselineIsReadOnlyAndPartialStagedRevertWarnsAndShowsRenameDiff() {
        val file = GitReviewFile("src/App.kt", added = 4, removed = 1, status = "M", staged = true)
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
                added = 4,
                removed = 1,
                files = listOf(GitStatusFile("src/App.kt", staged = true, unstaged = true, untracked = false, conflicted = false)),
            )
        val rowKey = gitReviewRowKey(GitReviewScope.LAST_TURN, file, "/repos/a", "rev-1")
        val renameDiff =
            """
            diff --git a/src/Old.kt b/src/App.kt
            similarity index 100%
            rename from src/Old.kt
            rename to src/App.kt
            """.trimIndent()
        var state by mutableStateOf(
            GitReviewUiState(
                serverLabel = "远端主机",
                ownerKey = "owner-1",
                repoPath = "/repos/a",
                repoLabel = "a",
                diffRevision = "rev-1",
                status = partialStatus,
                scope = GitReviewScope.LAST_TURN,
                lastTurnState = GitLastTurnState.SERVER_BASELINE,
                lastTurnNotice = "按基线 abc1234 展示（只读，不含本地原有修改归因；需修改请切到“工作区”）。",
                lastTurnClassified = listOf(GitTurnClassifiedFile(file, GitEditOrigin.USER_PREEXISTING, 0, 0)),
                expandedKeys = setOf(rowKey),
                diffStates = mapOf(diffCacheEntryKey(rowKey, true) to GitDiffLoadState.Loaded(renameDiff)),
            ),
        )
        ui.setContent {
            HermesTheme(HermesThemePackSpec()) {
                CompositionLocalProvider(LocalHermesReducedMotion provides true) {
                    GitReviewScreen(
                        state = state,
                        onToggleFileExpanded = {},
                    )
                }
            }
        }
        // SERVER_BASELINE hides write actions and renders pure rename metadata cleanly.
        ui.onNodeWithText("撤销").assertDoesNotExist()
        ui.onNodeWithText("提交").assertDoesNotExist()
        ui.onNodeWithText("rename from src/Old.kt", substring = true).assertIsDisplayed()

        // Core refresh failure with cached workspace files locks writes before opening any confirmation.
        ui.runOnIdle {
            state =
                state.copy(
                    scope = GitReviewScope.UNCOMMITTED,
                    reviewFiles = listOf(file),
                    sectionErrors = mapOf(GitReviewSection.FILES to "刷新失败"),
                )
        }
        ui.onNodeWithText("提交").assertIsNotEnabled()

        // Partial-staged revert confirmation explicitly warns that both staged and unstaged changes will be discarded.
        ui.runOnIdle {
            val target =
                GitActionTarget(
                    ownerKey = "owner-1",
                    serverLabel = "远端主机",
                    repoPath = "/repos/a",
                    repoLabel = "a",
                    worktreeLabel = "主工作树",
                    branch = "main",
                    detached = false,
                    headSha = "sha1",
                    statusSignature = gitStatusSignature(partialStatus),
                    scope = GitReviewScope.UNCOMMITTED,
                    refreshEpoch = 1L,
                )
            state =
                state.copy(
                    pendingAction =
                        GitPendingAction.RevertFile(
                            target = target,
                            file = "src/App.kt",
                            staged = true,
                            status = "M",
                            hasStagedChanges = true,
                            hasUnstagedChanges = true,
                        ),
                )
        }
        ui.onNodeWithTag("git-confirm-dialog").assertIsDisplayed()
        ui.onNodeWithText("已暂存与未暂存修改", substring = true).assertIsDisplayed()
    }

    @Test
    fun routeCallbacksWireLazyPickersPartialStagedDiffSwitchAndSafePrOpening() {
        val file = GitReviewFile("src/App.kt", added = 5, removed = 1, status = "M", staged = true)
        val partialStatus =
            GitRepoStatus(
                branch = "main",
                defaultBranch = "main",
                detached = false,
                ahead = 1,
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
        val rowKey = gitReviewRowKey(GitReviewScope.UNCOMMITTED, file, "/repos/a", "rev-1")
        var branchLoads = 0
        var baseBranchLoads = 0
        val stageSwitches = mutableListOf<Pair<String, Boolean>>()
        val openedUrls = mutableListOf<String>()
        var state by mutableStateOf(
            GitReviewUiState(
                serverLabel = "远端主机",
                ownerKey = "owner-1",
                repoPath = "/repos/a",
                repoLabel = "a",
                diffRevision = "rev-1",
                status = partialStatus,
                scope = GitReviewScope.UNCOMMITTED,
                reviewFiles = listOf(file),
                expandedKeys = setOf(rowKey),
                diffStates = mapOf(diffCacheEntryKey(rowKey, true) to GitDiffLoadState.Loaded("@@ -1,1 +1,1 @@\n-a\n+b\n")),
                worktrees = listOf(GitWorktreeEntry("/repos/a", "main", isMain = true, detached = false, locked = false)),
                shipInfo =
                    GitShipInfo(
                        ghReady = true,
                        pr = GitBranchPrSummary("https://github.com/o/r/pull/42", "open", 42),
                    ),
            ),
        )
        ui.setContent {
            HermesTheme(HermesThemePackSpec()) {
                CompositionLocalProvider(LocalHermesReducedMotion provides true) {
                    Box(Modifier.fillMaxSize()) {
                        GitReviewScreen(
                            state = state,
                            onToggleFileExpanded = {},
                            onSwitchFileDiffStage = { target, viewStaged -> stageSwitches.add(target.path to viewStaged) },
                            onOpenBranches = { branchLoads++ },
                            onOpenAddWorktree = { baseBranchLoads++ },
                            onOpenPrUrl = { openedUrls.add(it) },
                        )
                    }
                }
            }
        }

        // Lazy picker triggers: branch picker and add-worktree base-branch load.
        ui.onNodeWithText("分支: main").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(1, branchLoads) }
        ui.onNodeWithText("关闭").performClick()

        ui.onNodeWithText("工作树 (1)").assertIsDisplayed().performClick()
        ui.onNodeWithText("新建工作树").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(1, baseBranchLoads) }
        ui.onNodeWithText("取消").performClick()

        // Partial-staged diff stage switch routes to onSwitchFileDiffStage.
        ui.onNodeWithTag("git-review-list").performScrollToNode(hasText("未暂存补丁"))
        ui.onNodeWithText("未暂存补丁").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(listOf("src/App.kt" to false), stageSwitches) }

        // Safe PR opening accepts HTTPS and blocks non-HTTPS.
        ui.onNodeWithTag("git-review-list").performScrollToNode(hasText("查看 PR"))
        ui.onNodeWithText("查看 PR").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(listOf("https://github.com/o/r/pull/42"), openedUrls) }

        ui.runOnIdle {
            state =
                state.copy(
                    shipInfo = GitShipInfo(ghReady = true, pr = GitBranchPrSummary("http://insecure.example/pr/1", "open", 1)),
                )
        }
        ui.onNodeWithText("查看 PR").performClick()
        ui.runOnIdle { assertEquals(1, openedUrls.size) }
    }
}
