package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState

internal data class GitReviewInitialWorkspace(
    val preferredPath: String? = null,
    val initialRepos: List<GitDiscoveredRepo> = emptyList(),
)

internal fun resolveAuthorizedProjectFolders(
    record: ProjectRecord?,
    ownerProfile: String,
    authenticationMatches: Boolean,
    grantMatches: Boolean,
): Pair<String?, List<Pair<String, String>>> {
    if (record == null || !authenticationMatches || !grantMatches) return null to emptyList()
    if (record.profile != ownerProfile || record.archived) return null to emptyList()
    val validFolders = record.folders.filter { projectDirectoryPath(it.path) }
    if (validFolders.isEmpty()) return null to emptyList()
    val primary = record.primary?.takeIf { projectDirectoryPath(it.path) }
    val ordered =
        if (primary != null) {
            listOf(primary) + validFolders.filterNot { it.path == primary.path }
        } else {
            validFolders
        }
    val entries =
        ordered.map { folder ->
            val label = folder.label.trim().ifEmpty { record.fields.name.trim() }
            folder.path to label
        }
    return primary?.path to entries
}

internal fun resolveGitReviewInitialWorkspace(
    projectDirectories: List<Pair<String, String>> = emptyList(),
    artifactPaths: List<Triple<String, String, Long>> = emptyList(),
    worktreePaths: List<String> = emptyList(),
    preferFirstProjectDirectory: Boolean = true,
    explicitPreferredPath: String? = null,
): GitReviewInitialWorkspace {
    fun cleanAbsoluteDir(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any(Char::isISOControl)) return null
        val normalized = normalizeGitRepoPath(trimmed)
        if (normalized.split('/').any { it == ".." }) return null
        val isUnixAbs = normalized.startsWith("/") && normalized.length > 1
        val isWindowsAbs =
            normalized.length >= 4 &&
                normalized[0].isLetter() &&
                normalized[1] == ':' &&
                normalized[2] == '/'
        return normalized.takeIf { isUnixAbs || isWindowsAbs }
    }

    val byNorm = LinkedHashMap<String, GitDiscoveredRepo>()
    var preferred: String? = explicitPreferredPath?.let(::cleanAbsoluteDir)

    fun record(
        rawPath: String,
        preferredLabel: String? = null,
        asPreferred: Boolean = false,
    ) {
        val normalized = cleanAbsoluteDir(rawPath) ?: return
        if (asPreferred && preferred == null) preferred = normalized
        if (normalized !in byNorm) {
            val label = preferredLabel?.trim()?.takeIf(String::isNotEmpty) ?: gitRepoDisplayLabel(normalized)
            byNorm[normalized] = GitDiscoveredRepo(root = normalized, label = label)
        }
    }

    worktreePaths.forEach { record(it, asPreferred = true) }
    projectDirectories.forEach { (dir, projectName) ->
        record(dir, preferredLabel = projectName, asPreferred = preferFirstProjectDirectory)
    }

    val artifactSessions = LinkedHashMap<String, MutableSet<String>>()
    val artifactLatestSec = LinkedHashMap<String, Double>()
    artifactPaths.forEach { (rawFilePath, sessionId, updatedAtMs) ->
        val cleanFile = rawFilePath.trim()
        if (cleanFile.isEmpty() || cleanFile.any(Char::isISOControl)) return@forEach
        val normFile = normalizeGitRepoPath(cleanFile)
        val parentDir = normFile.substringBeforeLast('/', missingDelimiterValue = "")
        val normalizedDir = cleanAbsoluteDir(parentDir) ?: return@forEach
        artifactSessions.getOrPut(normalizedDir) { LinkedHashSet() }.add(sessionId)
        val sec = (updatedAtMs / 1000.0).coerceAtLeast(0.0)
        if (sec > (artifactLatestSec[normalizedDir] ?: 0.0)) artifactLatestSec[normalizedDir] = sec
    }
    artifactSessions.entries
        .sortedByDescending { artifactLatestSec[it.key] ?: 0.0 }
        .forEach { (dir, sessionIds) ->
            val sec = artifactLatestSec[dir] ?: 0.0
            val existing = byNorm[dir]
            byNorm[dir] =
                if (existing == null) {
                    GitDiscoveredRepo(
                        root = dir,
                        label = gitRepoDisplayLabel(dir),
                        sessions = sessionIds.size,
                        lastActiveSeconds = sec,
                    )
                } else {
                    existing.copy(
                        sessions = maxOf(existing.sessions, sessionIds.size),
                        lastActiveSeconds = maxOf(existing.lastActiveSeconds, sec),
                    )
                }
        }

    return GitReviewInitialWorkspace(
        preferredPath = preferred,
        initialRepos = byNorm.values.take(16),
    )
}

internal fun resolveSessionGitTurnBaseline(
    owner: TaskOwner,
    ownerKey: String,
    sessionProfile: String?,
    sessionPreviewUnavailable: Boolean,
    sessionPlaceholderSid: Boolean,
    sessionKey: String,
    storedSessionId: String?,
    runtimeSessionId: String?,
    baselines: GitTurnBaselineStore,
    repoPath: String,
    isSessionRetained: (String) -> Boolean,
    collectArtifactPaths: (String) -> List<Pair<String, Long>>,
): GitTurnBaselineInput? {
    if (sessionProfile != owner.profile || sessionPreviewUnavailable) return null
    val cleanStoredSid = if (sessionPlaceholderSid) null else storedSessionId?.takeIf(String::isNotBlank)
    val cleanRuntimeSid = if (sessionPlaceholderSid) null else runtimeSessionId?.takeIf(String::isNotBlank)
    if (cleanStoredSid != null && !isSessionRetained(cleanStoredSid)) return null
    if (cleanRuntimeSid != null && cleanRuntimeSid != cleanStoredSid && !isSessionRetained(cleanRuntimeSid)) return null
    val currentSid = cleanStoredSid ?: cleanRuntimeSid
    val snapshot =
        baselines.latestFor(
            ownerKey = ownerKey,
            sessionKey = sessionKey,
            sessionId = currentSid,
            repoPath = repoPath,
        ) ?: return null
    val artifactPaths = if (currentSid == null) emptyList() else collectArtifactPaths(currentSid)
    val touched =
        resolveAgentTouchedRepoRelativePaths(
            repoPath = repoPath,
            artifactPaths = artifactPaths,
            capturedAtMs = snapshot.capturedAtMs,
        )
    return GitTurnBaselineInput(
        snapshot = snapshot,
        agentTouchedPaths = touched,
    )
}

internal fun resolveSessionGitTurnBaseline(
    owner: TaskOwner,
    ownerKey: String,
    session: SessionState,
    sprint: SprintWorkspaceController,
    artifactTracker: ArtifactDiscoveryTracker?,
    taskAccess: TaskAccess,
    repoPath: String,
): GitTurnBaselineInput? =
    resolveSessionGitTurnBaseline(
        owner = owner,
        ownerKey = ownerKey,
        sessionProfile = session.botProfile,
        sessionPreviewUnavailable = session.previewUnavailable,
        sessionPlaceholderSid = session.placeholderSid,
        sessionKey = session.key,
        storedSessionId = session.storedSessionId,
        runtimeSessionId = session.sessionId,
        baselines = sprint.gitTurnBaselines,
        repoPath = repoPath,
        isSessionRetained = { sid -> taskAccess.retains(owner, sid) },
        collectArtifactPaths = { currentSid ->
            artifactTracker
                ?.allTrackedArtifacts(
                    allowed = { source ->
                        source.profile == owner.profile &&
                            source.ownedBy(owner) &&
                            source.sessionId == currentSid &&
                            taskAccess.retains(owner, source.sessionId)
                    },
                ).orEmpty()
                .mapNotNull { tracked ->
                    val path = tracked.path?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                    path to tracked.updatedAtMs
                }
        },
    )

@Composable
internal fun ParityGitReviewRoute(
    api: Api,
    serverLabel: String,
    profile: String,
    profileLabel: String,
    session: SessionState,
    sprint: SprintWorkspaceController,
    artifactTracker: ArtifactDiscoveryTracker?,
    taskAccess: TaskAccess,
    uiAuth: Int,
    onUnauthorized: (Int) -> Unit,
    onOpenUrl: (String) -> Unit,
    onBack: () -> Unit,
    baselineProvider: ((repoPath: String) -> GitTurnBaselineInput?)? = null,
) {
    val owner = remember { taskAccess.owner(profile) }
    val retained = owner != null && owner.profile == profile && taskAccess.retains(owner)
    val worktreeCount = sprint.worktrees[session.key]?.size ?: 0
    if (owner == null) {
        ProfileSettingsLayout("Git 审查与工作树", onBack) {
            SettingsNoticeCard(text = GIT_REVOKED_MESSAGE, tone = HermesBadgeTone.Warning)
        }
        return
    }
    val scope = rememberCoroutineScope()
    val currentOnUnauthorized = rememberUpdatedState(onUnauthorized)
    val currentOnOpenUrl = rememberUpdatedState(onOpenUrl)
    val currentBaselineProvider = rememberUpdatedState(baselineProvider)
    val currentSession = rememberUpdatedState(session)
    val currentSprint = rememberUpdatedState(sprint)
    val currentArtifactTracker = rememberUpdatedState(artifactTracker)
    val currentTaskAccess = rememberUpdatedState(taskAccess)
    val routeRetainedFlag =
        remember(owner) {
            java.util.concurrent.atomic
                .AtomicBoolean(retained)
        }
    androidx.compose.runtime.SideEffect { routeRetainedFlag.set(retained) }
    val access =
        remember(api, owner, taskAccess, serverLabel, profileLabel) {
            TaskAccessGitReviewAccess(
                api = api,
                owner = owner,
                taskAccess = taskAccess,
                serverLabel = serverLabel,
                profileLabel = profileLabel,
                notifyUnauthorized = { auth -> currentOnUnauthorized.value(auth) },
            )
        }
    val initialWorkspace =
        remember(api, owner) {
            if (!retained) {
                GitReviewInitialWorkspace()
            } else {
                val locatedSession = taskAccess.locate(session)?.takeIf { it.owner == owner }
                val opening = session.projectStart?.takeIf { locatedSession != null }
                val (primaryProjectPath, projectDirs) =
                    resolveAuthorizedProjectFolders(
                        record = opening?.project,
                        ownerProfile = owner.profile,
                        authenticationMatches = opening?.authentication == owner.authentication,
                        grantMatches = opening?.grant == owner.grant,
                    )
                val artifactPaths =
                    artifactTracker
                        ?.allTrackedArtifacts(
                            allowed = { source ->
                                source.profile == owner.profile &&
                                    source.ownedBy(owner) &&
                                    taskAccess.retains(owner, source.sessionId)
                            },
                        ).orEmpty()
                        .mapNotNull { tracked ->
                            val path = tracked.path?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                            Triple(path, tracked.sessionId, tracked.updatedAtMs)
                        }
                resolveGitReviewInitialWorkspace(
                    projectDirectories = projectDirs,
                    artifactPaths = artifactPaths,
                    preferFirstProjectDirectory = false,
                    explicitPreferredPath = primaryProjectPath,
                )
            }
        }
    val controller =
        remember(api, owner, access, scope) {
            var ref: GitReviewController? = null
            val writeGuard =
                NativeWriteGuard {
                    if (!routeRetainedFlag.get() || !access.isAuthorized()) throw ApiException(GIT_REVOKED_MESSAGE, 401)
                    if (ref?.verifyInFlightWriteAllowed() != true) {
                        throw ApiException("目标工作区或状态已变化，已取消操作。", 409)
                    }
                }
            val readGuard =
                NativeWriteGuard {
                    if (!routeRetainedFlag.get() || !access.isAuthorized()) throw ApiException(GIT_REVOKED_MESSAGE, 401)
                }
            val client =
                runCatching {
                    GitClient(
                        origin = api.origin,
                        client = api.authenticatedHttpClient,
                        writeGuard = writeGuard,
                        readGuard = readGuard,
                        services = api.services,
                        termuxEndpoint = api.termuxEndpoint,
                    )
                }.getOrNull() ?: return@remember null
            GitReviewController(
                gateway = GitClientReviewGateway(client),
                access = access,
                scope = scope,
                baselineProvider = { repoPath ->
                    if (!routeRetainedFlag.get() || !access.isAuthorized()) {
                        null
                    } else {
                        val customProvider = currentBaselineProvider.value
                        if (customProvider != null) {
                            customProvider(repoPath)
                        } else {
                            resolveSessionGitTurnBaseline(
                                owner = owner,
                                ownerKey = access.ownerKey,
                                session = currentSession.value,
                                sprint = currentSprint.value,
                                artifactTracker = currentArtifactTracker.value,
                                taskAccess = currentTaskAccess.value,
                                repoPath = repoPath,
                            )
                        }
                    }
                },
                initialRepos = initialWorkspace.initialRepos,
                onOpenPrUrl = { url -> currentOnOpenUrl.value(url) },
            ).also { ref = it }
        }
    if (controller == null) {
        ParityOriginNoticeScreen("Git 审查与工作树", onBack)
        return
    }
    LaunchedEffect(controller) { controller.initialLoad(initialWorkspace.preferredPath) }
    LaunchedEffect(
        controller,
        retained,
        worktreeCount,
        uiAuth,
        profile,
        taskAccess.active,
        api.nativeGateway.authenticationGeneration,
    ) {
        if (!retained) controller.dispose()
        controller.recheckAuthorization()
    }
    DisposableEffect(controller) {
        onDispose { controller.dispose() }
    }
    val visibleState =
        if (retained) {
            controller.state
        } else {
            GitReviewUiState(
                serverLabel = serverLabel,
                profileLabel = profileLabel,
                ownerKey = access.ownerKey,
                authorizationRevoked = true,
                receipt = TaskReceipt.Refused(GIT_REVOKED_MESSAGE),
                error = GIT_REVOKED_MESSAGE,
            )
        }
    GitReviewScreen(
        state = visibleState,
        onSelectScope = controller::selectScope,
        onRefresh = { controller.refresh(manual = true) },
        onToggleFileExpanded = controller::toggleFileExpanded,
        onSwitchFileDiffStage = controller::switchFileDiffStage,
        onRetryFileDiff = controller::retryFileDiff,
        onStageFile = controller::stageFile,
        onUnstageFile = controller::unstageFile,
        onRequestRevertFile = controller::requestRevertFile,
        onRequestRevertAll = controller::requestRevertAll,
        onOpenCommitDialog = { controller.beginCommitDialog() },
        onDismissCommitDialog = controller::dismissCommitDialog,
        onDraftCommitMessageChange = controller::updateDraftCommitMessage,
        onGenerateCommitMessage = controller::generateCommitMessage,
        onSubmitCommit = controller::submitCommit,
        onPush = controller::requestPush,
        onCreatePr = controller::requestCreatePr,
        onOpenPrUrl = controller::openPrUrl,
        onRequestSwitchBranch = controller::requestSwitchBranch,
        onOpenBranches = { controller.ensureBranchesLoaded() },
        onSelectWorktree = controller::selectWorktree,
        onOpenAddWorktree = { controller.ensureBaseBranchesLoaded() },
        onAddWorktree = { name, branch, base, existingBranch, _ ->
            controller.requestAddWorktree(name, branch, base, existingBranch)
        },
        onRequestRemoveWorktree = controller::requestRemoveWorktree,
        onSelectRepo = controller::selectRepo,
        onConfirmPendingAction = controller::confirmPendingAction,
        onUpdatePendingRemoveForce = controller::updatePendingRemoveWorktreeForce,
        onDismissPendingAction = controller::dismissPendingAction,
        onDismissLowDisk = controller::dismissPendingAction,
        onDismissReceipt = controller::dismissReceipt,
        onBack = onBack,
    )
}
