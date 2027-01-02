package app.hermes.android

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl
import java.util.Locale
import java.util.zip.ZipInputStream

internal fun canReadTaskTemplate(
    template: TaskTemplate,
    authorizedProfiles: Set<String>,
): Boolean {
    if (template.sourceUnavailable) return false
    val targetProfile = template.profile?.trim()?.takeIf(String::isNotEmpty) ?: return !template.hasSource
    return targetProfile in authorizedProfiles
}

internal fun importThemePackFromBytes(
    fileName: String,
    bytes: ByteArray,
    active: HermesThemePackSpec = HermesThemePackSpec(),
): List<ThemeArchive> {
    require(bytes.isNotEmpty() && bytes.size.toLong() <= VSIX_MAX_ARCHIVE_BYTES) {
        "主题文件为空或超过 40 MiB 上限"
    }
    val lower = fileName.trim().lowercase(Locale.ROOT)
    val zip = bytes.size >= 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
    if (zip || lower.endsWith(".zip") || lower.endsWith(".hermestheme") || lower.endsWith(".vsix")) {
        // Choose the format once. A rejected Hermes archive must never be retried as an extension.
        val firstEntry = ZipInputStream(bytes.inputStream()).use { it.nextEntry?.name.orEmpty() }
        val extension =
            lower.endsWith(".vsix") ||
                firstEntry.startsWith("extension/") ||
                firstEntry in setOf("extension.vsixmanifest", "[Content_Types].xml", "_rels/.rels")
        if (!extension || lower.endsWith(".hermestheme")) return listOf(readThemePack(bytes))
        return importVsixArchive(bytes).foldedPacks.map { ThemeArchive(it.colorsOn(active), null, false) }
    }

    val raw = bytes.decodeToString(throwOnInvalidSequence = true)
    val pack =
        if (lower.endsWith(".yaml") || lower.endsWith(".yml")) {
            require(!raw.trimStart().startsWith("{") && !Regex("(?m)^\\s*(format|specVersion)\\s*:").containsMatchIn(raw)) {
                HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE
            }
            CanonicalSkinDocument.parseYaml(raw).toThemeSpec()
        } else {
            val fallbackName =
                fileName
                    .substringAfterLast('/')
                    .substringBeforeLast('.')
                    .trim()
                    .ifBlank { "导入主题" }
            val json = parseColorThemeJson(raw)
            if (json.has("format") || json.has("specVersion")) {
                // Parse the original bytes strictly. Only VS Code themes permit JSONC syntax.
                return listOf(readThemeText(raw))
            }
            importVsCodeThemeObject(json, fallbackName)
        }
    return listOf(ThemeArchive(pack.colorsOn(active), null, false))
}

internal sealed interface ArtifactOpenAction {
    data class OpenTextFile(
        val path: String,
    ) : ArtifactOpenAction

    data class OpenDirectory(
        val path: String,
    ) : ArtifactOpenAction

    data class OpenExternalUrl(
        val url: String,
    ) : ArtifactOpenAction

    data class Unavailable(
        val reason: String,
    ) : ArtifactOpenAction
}

internal fun resolveArtifactOpenAction(artifact: TrackedArtifact): ArtifactOpenAction {
    val cleanPath = artifact.path?.trim()?.takeIf(String::isNotEmpty)
    if (cleanPath != null && isValidWorkspaceRemotePath(cleanPath)) {
        val lower = cleanPath.lowercase(Locale.ROOT)
        val binaryExt =
            listOf(".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".pdf", ".docx", ".xlsx", ".zip", ".tar", ".gz", ".mp3", ".mp4")
        return if (artifact.kind == ArtifactFilterKind.IMAGE || binaryExt.any(lower::endsWith)) {
            ArtifactOpenAction.OpenDirectory(workspaceParentPath(cleanPath).orEmpty())
        } else {
            ArtifactOpenAction.OpenTextFile(cleanPath)
        }
    }
    val cleanUrl = artifact.url?.trim()?.takeIf(String::isNotEmpty)
    if (cleanUrl != null && isAllowedExternalBrowserUrl(cleanUrl)) {
        return ArtifactOpenAction.OpenExternalUrl(cleanUrl)
    }
    return ArtifactOpenAction.Unavailable("该成果缺少可打开的工作区路径或安全 HTTPS 链接")
}

internal fun deriveSessionLiveMetrics(
    activeProfile: String?,
    enhanced: EnhancedAnalyticsSnapshot?,
    overrideMetrics: SessionLiveMetrics? = null,
): SessionLiveMetrics =
    SessionLiveMetrics(
        model = overrideMetrics?.model ?: enhanced?.models?.firstOrNull()?.model,
        activeProfile = overrideMetrics?.activeProfile ?: activeProfile?.takeIf(String::isNotBlank),
        reasoningEffort = overrideMetrics?.reasoningEffort,
        inputTokens = overrideMetrics?.inputTokens ?: enhanced?.inputTokens,
        outputTokens = overrideMetrics?.outputTokens ?: enhanced?.outputTokens,
        cacheReadTokens = overrideMetrics?.cacheReadTokens ?: enhanced?.cacheReadTokens,
        reasoningTokens = overrideMetrics?.reasoningTokens ?: enhanced?.reasoningTokens,
        cacheHitRate = overrideMetrics?.cacheHitRate ?: enhanced?.cacheHitRate,
        estimatedCostUsd = overrideMetrics?.estimatedCostUsd ?: enhanced?.estimatedCostUsd,
        actualCostUsd = overrideMetrics?.actualCostUsd ?: enhanced?.actualCostUsd,
        // Never pair session usage with a window from the aggregate (or vice versa).
        contextUsedTokens = if (overrideMetrics != null) overrideMetrics.contextUsedTokens else enhanced?.contextUsedTokens,
        contextWindowTokens = if (overrideMetrics != null) overrideMetrics.contextWindowTokens else enhanced?.contextWindowTokens,
        contextEstimated = overrideMetrics?.contextEstimated == true,
        tokensPerSecond = overrideMetrics?.tokensPerSecond ?: enhanced?.avgTokensPerSecond,
    )

internal fun createClipboardClip(
    label: String,
    text: String,
    sensitive: Boolean,
): ClipData =
    ClipData.newPlainText(label, text).apply {
        if (sensitive) {
            description.extras =
                PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
        }
    }

internal fun verifyMessagingChannelsWrite(
    hasIdentity: Boolean,
    authMatches: Boolean,
    ownerPresent: Boolean,
    ownerRetained: Boolean,
    requireCurrentPage: Boolean = false,
    isCurrentPage: Boolean = true,
) {
    if (!hasIdentity || !authMatches || !ownerPresent || !ownerRetained) {
        throw ApiException("当前账号或 Bot 授权已变化，已取消操作", 403)
    }
    if (requireCurrentPage && !isCurrentPage) {
        throw ApiException("页面已切换，已取消操作", 409)
    }
}

internal fun countRoutinesInboxUnread(
    snapshots: Map<String, RoutinesInboxSnapshot>,
    allowedProfiles: Set<String>,
): Int =
    snapshots.entries
        .filter { (profile, _) -> profile in allowedProfiles }
        .sumOf { (_, snapshot) -> snapshot.items.count { it.unread } }

internal fun combineRoutinesInboxSnapshots(
    snapshots: Map<String, RoutinesInboxSnapshot>,
    allowedProfiles: Set<String>,
): RoutinesInboxSnapshot {
    val allowed = snapshots.filterKeys { it in allowedProfiles }
    if (allowed.isEmpty()) return RoutinesInboxSnapshot()
    val items = allowed.values.flatMap { it.items }.sortedByDescending { it.deliveredAtEpochSec }
    return RoutinesInboxSnapshot(
        supported = allowed.values.any { it.supported },
        items = items,
        loading = allowed.values.any { it.loading },
        error = allowed.values.firstNotNullOfOrNull { it.error },
    )
}

internal fun buildGatewayRpcCaller(
    api: Api,
    profile: String?,
): GatewayRpcCaller =
    GatewayRpcCaller { method, params, beforeSend ->
        val cleanProfile =
            profile?.trim()?.takeIf { nativeProfileName.matches(it) && it !in setOf("all", "current") }
                ?: api.nativeGateway.currentProfile
                ?: "default"
        api.nativeGateway.callParityTool(
            profile = cleanProfile,
            method = method,
            params = params,
            beforeSend = beforeSend,
        )
    }

internal fun buildBillingStepUpCaller(
    api: Api,
    profile: String?,
): BillingStepUpCaller =
    BillingStepUpCaller { _, onVerification, beforeSend ->
        val cleanProfile =
            profile?.trim()?.takeIf { nativeProfileName.matches(it) && it !in setOf("all", "current") }
                ?: api.nativeGateway.currentProfile
                ?: "default"
        api.nativeGateway.callBillingStepUp(
            profile = cleanProfile,
            onVerification = onVerification,
            beforeSend = beforeSend,
        )
    }

@Composable
internal fun ParityKanbanSplitPane(
    wave2: Wave2WorkspaceController,
    uiAuth: Int,
    authorizedBots: List<Pair<String, String>>,
    isSplitSecondary: Boolean,
    onBack: () -> Unit,
    onQuoteToChat: (String) -> Unit,
    onUnauthorized: (Int) -> Unit,
) {
    val authorizedSet = remember(authorizedBots) { authorizedBots.mapTo(mutableSetOf()) { it.first } }
    LaunchedEffect(uiAuth) {
        if (!wave2.kanbanSnapshot.loading) {
            wave2.probeAndLoadKanban(
                authGen = uiAuth,
                preferredSlug = wave2.kanbanSnapshot.activeBoardSlug,
                onUnauthorized = onUnauthorized,
            )
        }
    }
    KanbanBoardScreen(
        snapshot = wave2.kanbanSnapshot,
        onBack = onBack,
        isSplitSecondary = isSplitSecondary,
        authorizedBots = authorizedBots,
        onSelectBoard = { slug -> wave2.selectKanbanBoard(slug, uiAuth, onUnauthorized) },
        onRefresh = {
            wave2.probeAndLoadKanban(
                authGen = uiAuth,
                preferredSlug = wave2.kanbanSnapshot.activeBoardSlug,
                onUnauthorized = onUnauthorized,
            )
        },
        onLoadTaskDetail = { taskId -> wave2.loadKanbanTaskDetail(taskId, uiAuth, onUnauthorized) },
        onCreateTask = { draft -> wave2.createKanbanTask(draft, authorizedSet, uiAuth, onUnauthorized) },
        onUpdateTask = { taskId, draft -> wave2.updateKanbanTask(taskId, draft, authorizedSet, uiAuth, onUnauthorized) },
        onCreateTaskForBoard = { expectedBoardSlug, draft ->
            wave2.createKanbanTask(
                draft = draft,
                authorizedProfiles = authorizedSet,
                authGen = uiAuth,
                onUnauthorized = onUnauthorized,
                expectedBoardSlug = expectedBoardSlug,
            )
        },
        onUpdateTaskForBoard = { expectedBoardSlug, taskId, draft, existingDetail ->
            wave2.updateKanbanTask(
                taskId = taskId,
                draft = draft,
                authorizedProfiles = authorizedSet,
                authGen = uiAuth,
                onUnauthorized = onUnauthorized,
                expectedBoardSlug = expectedBoardSlug,
                existingDetail = existingDetail,
            )
        },
        onCreateDraftChanged = { boardSlug, draft -> wave2.saveKanbanCreateDraft(boardSlug, draft) },
        onDismissPendingCreate = { boardSlug, idempotencyKey ->
            wave2.dismissKanbanPendingCreate(boardSlug, idempotencyKey)
        },
        accountKey = wave2.accountKey,
        onMoveTask = { taskId, targetStatus -> wave2.moveKanbanTask(taskId, targetStatus, uiAuth, onUnauthorized) },
        onReassignTask = { taskId, targetProfile ->
            wave2.reassignKanbanTask(taskId, targetProfile, authorizedSet, uiAuth, onUnauthorized)
        },
        onReassignTaskPinned = { target ->
            wave2.reassignKanbanTaskPinned(target, authorizedSet, uiAuth, onUnauthorized)
        },
        onAddComment = { taskId, body -> wave2.addKanbanComment(taskId, body, uiAuth, onUnauthorized) },
        onTerminateRun = { runId -> wave2.terminateKanbanRun(runId, uiAuth, onUnauthorized) },
        onTerminateTaskRun = { boardSlug, taskId, runId ->
            wave2.terminateKanbanRun(
                runId = runId,
                authGen = uiAuth,
                onUnauthorized = onUnauthorized,
                expectedBoardSlug = boardSlug,
                expectedTaskId = taskId,
            )
        },
        onQuoteToChat = onQuoteToChat,
    )
}

@Composable
internal fun ParityAnalyticsSplitPane(
    wave2: Wave2WorkspaceController,
    profile: String?,
    uiAuth: Int,
    online: Boolean,
    isSplitPane: Boolean,
    onBack: () -> Unit,
    onUnauthorized: (Int) -> Unit,
    accountKey: String = wave2.accountKey,
    authorizedBots: List<Pair<String, String>> = emptyList(),
    liveMetrics: SessionLiveMetrics? = null,
) {
    val context = LocalContext.current
    val owner = remember(wave2, profile, uiAuth) { wave2.analyticsOwner(profile, uiAuth) }
    if (owner == null) {
        ProfileSettingsLayout("模型用量与统计", onBack) {
            SettingsNoticeCard(text = "请先选择可访问的 Bot 查看用量统计。", tone = HermesBadgeTone.Neutral)
        }
        return
    }
    val days = wave2.usage.selectedDays(owner)
    val statusBarStore =
        remember(accountKey) {
            ChatStatusBarConfigStore(context.accountPreferences("chat_status_bar", accountKey), scopeKey = accountKey)
        }
    var statusBarConfig by remember(statusBarStore) { mutableStateOf(statusBarStore.load()) }
    var enhanced by remember(owner, days) { mutableStateOf<EnhancedAnalyticsSnapshot?>(null) }
    var enhancedLoading by remember(owner, days) { mutableStateOf(false) }
    var agentBreakdown by remember(owner, days) { mutableStateOf<List<AgentUsageBreakdown>>(emptyList()) }
    var refreshNonce by remember(owner) { mutableIntStateOf(0) }
    val activeLabel =
        remember(authorizedBots, owner.profile) {
            authorizedBots.firstOrNull { it.first == owner.profile }?.second ?: owner.profile
        }

    LaunchedEffect(owner, days, online, refreshNonce) {
        wave2.usage.prepare(owner, online = online, onUnauthorized = onUnauthorized)
        if (!online) {
            enhancedLoading = false
            return@LaunchedEffect
        }
        enhancedLoading = true
        try {
            val primaryResult =
                wave2.analytics.fetchEnhancedAnalytics(
                    profile = owner.profile,
                    days = days,
                    agentLabel = activeLabel,
                    onUsage = { partial ->
                        enhanced = partial
                        if (agentBreakdown.isEmpty()) agentBreakdown = partial.agents
                    },
                )
            when (primaryResult) {
                is CachedProbeResult.Available -> {
                    enhanced = primaryResult.value
                    val collected = primaryResult.value.agents.toMutableList()
                    val others = authorizedBots.filter { it.first != owner.profile }
                    val gate = Semaphore(4)
                    val extraResults =
                        coroutineScope {
                            others
                                .map { (otherProfile, otherLabel) ->
                                    async {
                                        gate.withPermit {
                                            cancellableRunCatching {
                                                wave2.analytics.fetchEnhancedAnalytics(
                                                    profile = otherProfile,
                                                    days = days,
                                                    agentLabel = otherLabel,
                                                )
                                            }.getOrNull()
                                        }
                                    }
                                }.awaitAll()
                        }
                    for (otherRes in extraResults) {
                        if (otherRes is CachedProbeResult.Available) {
                            collected.addAll(otherRes.value.agents)
                        }
                    }
                    agentBreakdown = collected.distinctBy { it.profile }
                }
                is CachedProbeResult.TransientFailure -> {
                    if ((primaryResult.error as? ApiException)?.httpCode == 401) {
                        onUnauthorized(uiAuth)
                    }
                }
                else -> Unit
            }
        } finally {
            enhancedLoading = false
        }
    }

    val resolvedLiveMetrics =
        remember(owner.profile, enhanced, liveMetrics) {
            deriveSessionLiveMetrics(
                activeProfile = owner.profile,
                enhanced = enhanced,
                overrideMetrics = liveMetrics,
            )
        }
    AnalyticsScreen(
        snapshot = wave2.usage.forOwner(owner),
        isSplitPane = isSplitPane,
        onSelectPeriodDays = { wave2.usage.select(owner, it) },
        onRefresh = {
            wave2.usage.prepare(owner, online = online, forceDays = days, onUnauthorized = onUnauthorized)
            refreshNonce++
        },
        onBack = onBack,
        enhanced = enhanced,
        enhancedLoading = enhancedLoading,
        liveMetrics = resolvedLiveMetrics,
        agentBreakdown = agentBreakdown,
        statusBarConfig = statusBarConfig,
        onUpdateStatusBarConfig = { updated ->
            statusBarConfig = updated
            statusBarStore.save(updated)
        },
    )
}

internal const val ROUTINE_CONTINUE_FAILED_MESSAGE = "未能加入聊天草稿，尚未发送。内容仍在输入框中，请核对原会话和存储空间后重试。"

internal typealias RoutineContinuation = (
    profile: String,
    sessionId: String,
    reply: String,
    transferId: String,
    onWritten: (alreadyStored: Boolean) -> Boolean,
    isCurrentSource: () -> Boolean,
) -> Boolean

internal fun handleInboxReplyAndContinue(
    item: RoutinesInboxItem,
    reply: String,
    onContinueInChat: RoutineContinuation,
    isStillCurrent: () -> Boolean,
    transfers: RoutineDraftTransfers,
    clearReplyDraft: () -> Boolean,
    onCleanupUnconfirmed: () -> Unit,
): Result<Unit> {
    if (reply.isBlank()) return Result.failure(IllegalArgumentException("请输入要续写的内容"))
    transfers.begin(item)?.let { return Result.failure(IllegalStateException(it)) }
    var written = false
    var cleared = false

    fun onWritten(alreadyStored: Boolean): Boolean {
        if (written) return cleared
        written = true
        transfers.written(item)
        cleared = !alreadyStored && tryRoutineDraftEdit { isStillCurrent() && clearReplyDraft() }
        if (cleared) {
            transfers.edited(item.profile, item.sessionId)
        } else {
            onCleanupUnconfirmed()
        }
        return cleared
    }
    try {
        if (!item.running && isStillCurrent()) {
            // Unread can change while viewing a delivery. Neither the digest nor the append normalizes the reply.
            val transferId =
                sessionSearchDigest(
                    listOf(item.profile, item.sessionId, item.jobId.trim(), item.deliveredAtEpochSec.toString(), reply)
                        .joinToString("") { "${it.length}:$it" },
                )
            onContinueInChat(item.profile, item.sessionId, reply, transferId, ::onWritten, isStillCurrent)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        if (!written) return Result.failure(failure)
    } finally {
        transfers.release(item)
    }
    return when {
        !written -> Result.failure(IllegalStateException(ROUTINE_CONTINUE_FAILED_MESSAGE))
        !cleared -> Result.failure(IllegalStateException(ROUTINE_CLEAR_UNCONFIRMED))
        else -> Result.success(Unit)
    }
}

internal fun dispatchRoutineContinuation(
    isCurrentPage: () -> Boolean,
    continueWithResult: () -> Boolean,
    onDismiss: () -> Unit,
): Boolean {
    if (!isCurrentPage() || !continueWithResult()) return false
    if (isCurrentPage()) onDismiss()
    return true
}

@Composable
internal fun ParityRoutinesInboxSplitPane(
    sprint: SprintWorkspaceController,
    authorizedBots: List<Pair<String, String>>,
    avatars: Map<String, Bitmap>,
    uiAuth: Int,
    online: Boolean,
    isSplitSecondary: Boolean,
    onBack: () -> Unit,
    onContinueInChat: RoutineContinuation,
    onUnauthorized: (Int) -> Unit,
) {
    val context = LocalContext.current
    val allowedProfiles = remember(authorizedBots) { authorizedBots.map { it.first } }
    val allowedSet = remember(allowedProfiles) { allowedProfiles.toSet() }
    val profileLabels = remember(authorizedBots) { authorizedBots.toMap() }
    val combined = combineRoutinesInboxSnapshots(sprint.routinesSnapshots, allowedSet)
    LaunchedEffect(allowedProfiles, uiAuth) {
        if (allowedProfiles.isNotEmpty() && !combined.loading) {
            sprint.refreshRoutinesInbox(allowedProfiles, uiAuth, onUnauthorized)
        }
    }
    RoutinesInboxScreen(
        snapshot = combined,
        onRefresh = { sprint.refreshRoutinesInbox(allowedProfiles, uiAuth, onUnauthorized) },
        onBack = onBack,
        online = online,
        showProfileBadge = allowedProfiles.size > 1,
        profileLabels = profileLabels,
        avatars = avatars,
        loadBodyResult = { item -> sprint.loadRoutineBodyResult(item, uiAuth, onUnauthorized) },
        onMarkRead = { item -> sprint.markRoutineRead(item, uiAuth, onUnauthorized) },
        onReplyAndContinue = { item, reply ->
            val submittedUiAuth = uiAuth
            handleInboxReplyAndContinue(
                item = item,
                reply = reply,
                onContinueInChat = onContinueInChat,
                isStillCurrent = { sprint.canContinueRoutineDraft(item, reply, submittedUiAuth) },
                transfers = sprint.routineDraftTransfers,
                clearReplyDraft = { sprint.clearRoutineReplyDraft(item, reply, submittedUiAuth) },
                onCleanupUnconfirmed = { Toast.makeText(context, ROUTINE_CLEAR_UNCONFIRMED, Toast.LENGTH_LONG).show() },
            )
        },
        loadReplyDraft = { prof, sid -> sprint.loadRoutineReplyDraft(prof, sid) },
        saveReplyDraft = { prof, sid, text -> sprint.saveRoutineReplyDraft(prof, sid, text) },
        deniedBodyKeys = sprint.effectiveDeniedRoutineBodyKeys(),
        onBodyDeniedChanged = { prof, sid, denied -> sprint.setRoutineBodyDenied(prof, sid, denied) },
        emptyBodyKeys = sprint.emptyRoutineBodies.keys.toSet(),
        onBodyEmptyChanged = { prof, sid, empty -> sprint.setRoutineBodyEmpty(prof, sid, empty) },
        isSplitSecondary = isSplitSecondary,
        authGeneration = uiAuth,
    )
}

@Composable
internal fun ParityRouteHost(
    route: ParityRoute,
    routeFocus: RouteFocus?,
    isCurrentPage: () -> Boolean,
    capabilitySnapshot: ProfileCapabilitySnapshot,
    reloadCapabilities: () -> Unit,
    api: Api,
    accountKey: String,
    dashboardAccount: DashboardAccount?,
    activeProfile: String,
    activeProfileLabel: String,
    authorizedBots: List<Pair<String, String>>,
    avatars: Map<String, Bitmap>,
    session: SessionState,
    profiles: BotProfileStore,
    templates: TaskTemplateStore,
    templateRouting: TemplateRouting,
    attachments: ComposerAttachmentStore,
    sprint: SprintWorkspaceController,
    wave2: Wave2WorkspaceController,
    capabilityClient: CapabilityManagementClient,
    memoryClient: MemoryEditorClient,
    localeManager: AppLocaleManager,
    themeLibrary: ThemeLibrary,
    themePreferences: HermesThemePreferences,
    onboardingStore: OnboardingStore,
    helpState: androidx.compose.runtime.saveable.SaveableStateHolder,
    guideDestination: ExampleDestination?,
    onUseExample: (ExampleDestination, String) -> Int?,
    onManageBot: (String) -> String?,
    mobileGrantStore: MobileGrantStore,
    mobileCoordinator: MobileExecutionCoordinator,
    commandCenterSnapshot: CommandCenterSnapshot,
    directorySessions: List<DirectorySession>,
    uiAuth: Int,
    online: Boolean,
    onDismiss: () -> Unit,
    onNavigateRoute: (ParityRoute, RouteFocus?) -> Unit,
    onSelectBot: (String) -> Unit,
    onInsertDraft: (String) -> Boolean,
    onSendSlashCommand: (String) -> SlashDraftOutcome,
    onOpenSession: (profile: String, sessionId: String) -> Unit,
    onRequestStop: (CommandCenterItem) -> Unit,
    taskAccess: TaskAccess,
    onReview: (CommandCenterAction) -> Unit,
    onContinueRoutineInChat: RoutineContinuation,
    onSwitchServer: () -> Unit,
    onSignOut: () -> Unit,
    onUnauthorized: (Int) -> Unit,
    onOpenStorageUsage: (() -> Unit)? = null,
    artifactTracker: ArtifactDiscoveryTracker? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val serverLabel = if (api.phone != null) "本机" else api.origin.host
    val authorizedProfileSet = remember(authorizedBots) { authorizedBots.mapTo(mutableSetOf()) { it.first } }
    val openExternalUrlChecked: (String) -> Boolean = { raw ->
        openExternalUrlWithCustomTabs(context, raw)
    }
    val openExternalUrl: (String) -> Unit = { raw ->
        openExternalUrlChecked(raw)
    }
    val copyText: (String) -> Unit = { text ->
        val clip = context.getSystemService(ClipboardManager::class.java)
        clip?.setPrimaryClip(createClipboardClip("Hermes", text, sensitive = false))
    }
    val copySensitiveText: (String) -> Unit = { text ->
        val clip = context.getSystemService(ClipboardManager::class.java)
        clip?.setPrimaryClip(createClipboardClip("Hermes", text, sensitive = true))
    }

    val fileBack = remember(route, routeFocus) { WorkspaceFileBack() }
    WorkspaceDialog(onClose = { fileBack.dispatch?.invoke() ?: onDismiss() }) {
        when (route) {
            is ParityRoute.BotDistribution -> {
                val owner = remember(route, activeProfile) { taskAccess.owner(activeProfile) }
                val client =
                    remember(api, owner) {
                        if (owner == null) {
                            null
                        } else {
                            runCatching {
                                api.nativeGateway.agentDistributionClient().guarded {
                                    taskAccess.retains(owner) && profiles.canStartChat(owner.profile)
                                }
                            }.getOrNull()
                        }
                    }
                if (client == null || owner == null || !taskAccess.retains(owner)) {
                    ParityOriginNoticeScreen("导入与导出 Bot", onDismiss)
                } else {
                    AgentDistributionScreen(
                        client = client,
                        existingProfiles = authorizedProfileSet,
                        initialExportProfile = owner.profile,
                        initialImport = route.importing,
                        authorized = { taskAccess.retains(owner) && profiles.canStartChat(owner.profile) },
                        onBack = onDismiss,
                        onImported = { name ->
                            scope.launch {
                                try {
                                    if (taskAccess.retains(owner)) profiles.refresh(name)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    Toast.makeText(context, "已导入。请手动刷新 Bot 列表。", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                    )
                }
            }
            ParityRoute.AccountPlan ->
                ParityAccountPlanRoute(
                    api = api,
                    profile = activeProfile,
                    sprint = sprint,
                    wave2 = wave2,
                    uiAuth = uiAuth,
                    onBack = onDismiss,
                    onOpenBrowser = { url -> openExternalUrlChecked(url.toString()) },
                    onOpenNousAuth = { onNavigateRoute(ParityRoute.Providers, RouteFocus.Provider("nous")) },
                    onSignOut = onSignOut,
                    onUnauthorized = onUnauthorized,
                )
            ParityRoute.GatewayConnections ->
                ParityGatewayConnectionsRoute(
                    api = api,
                    wave2 = wave2,
                    uiAuth = uiAuth,
                    onBack = onDismiss,
                    onOpenOAuthUrl = { start -> openExternalUrl(start.authorizeUrl.toString()) },
                    onUnauthorized = onUnauthorized,
                )
            ParityRoute.Providers, ParityRoute.ModelAdvanced, ParityRoute.LocalModels -> {
                val grant = profiles.avatarGrant(activeProfile)
                androidx.compose.runtime.key(route, accountKey, uiAuth, api, activeProfile, grant) {
                    val access = rememberModelWorkspaceAccess(sprint, profiles, activeProfile, uiAuth, onUnauthorized)
                    when (route) {
                        ParityRoute.Providers -> {
                            val client =
                                remember(access) {
                                    runCatching {
                                        ProviderManagementClient(
                                            origin = api.origin,
                                            client = api.authenticatedHttpClient,
                                            access = access,
                                            termuxEndpoint = api.termuxEndpoint,
                                        ) { activeProfile }
                                    }.getOrNull()
                                }
                            if (client != null) {
                                ProviderManagementScreen(
                                    client = client,
                                    profile = activeProfile,
                                    initialProvider = (routeFocus as? RouteFocus.Provider)?.slug,
                                    onBack = onDismiss,
                                    onOpenVerificationUrl = { openExternalUrlWithCustomTabs(context, it) },
                                )
                            } else {
                                ParityOriginNoticeScreen("模型服务商", onDismiss)
                            }
                        }
                        ParityRoute.ModelAdvanced -> {
                            val client =
                                remember(access) {
                                    runCatching {
                                        ModelAdvancedClient(
                                            origin = api.origin,
                                            client = api.authenticatedHttpClient,
                                            access = access,
                                            termuxEndpoint = api.termuxEndpoint,
                                        ) { activeProfile }
                                    }.getOrNull()
                                }
                            if (client != null) {
                                ModelAdvancedSettingsScreen(
                                    client = client,
                                    preferencesStore = sprint.modelDefaults(activeProfile),
                                    initialTab = (routeFocus as? RouteFocus.ModelTab)?.tab ?: ModelAdvancedTab.PREFERENCES,
                                    profile = activeProfile,
                                    modelCatalog = sprint.modelCatalogFor(activeProfile, uiAuth),
                                    onBack = onDismiss,
                                )
                            } else {
                                ParityOriginNoticeScreen("模型与路由", onDismiss)
                            }
                        }
                        else -> {
                            val client =
                                remember(access) {
                                    runCatching {
                                        LocalModelsClient(api.origin, api.authenticatedHttpClient, activeProfile, access)
                                    }.getOrNull()
                                }
                            if (client != null) {
                                LocalModelsScreen(client = client, onBack = onDismiss)
                            } else {
                                ParityOriginNoticeScreen("实例上的模型", onDismiss)
                            }
                        }
                    }
                }
            }
            ParityRoute.CommandCenter ->
                ParityCommandCenterRoute(
                    api = api,
                    accountKey = accountKey,
                    activeProfile = activeProfile,
                    onlyOwner = (routeFocus as? RouteFocus.BotTasks)?.owner,
                    authorizedBots = authorizedBots,
                    sprint = sprint,
                    baseSnapshot = commandCenterSnapshot,
                    uiAuth = uiAuth,
                    access = taskAccess,
                    onRequestStop = onRequestStop,
                    onReview = onReview,
                    onUnauthorized = onUnauthorized,
                    onBack = onDismiss,
                )
            ParityRoute.Kanban ->
                ParityKanbanSplitPane(
                    wave2 = wave2,
                    uiAuth = uiAuth,
                    authorizedBots = authorizedBots,
                    isSplitSecondary = false,
                    onBack = onDismiss,
                    onQuoteToChat = { quote ->
                        if (onInsertDraft(quote)) onDismiss()
                    },
                    onUnauthorized = onUnauthorized,
                )
            ParityRoute.RoutinesInbox -> {
                val latestContinueRoutine by rememberUpdatedState(onContinueRoutineInChat)
                val latestIsCurrentPage by rememberUpdatedState(isCurrentPage)
                val latestOnDismiss by rememberUpdatedState(onDismiss)
                ParityRoutinesInboxSplitPane(
                    sprint = sprint,
                    authorizedBots = authorizedBots,
                    avatars = avatars,
                    uiAuth = uiAuth,
                    online = online,
                    isSplitSecondary = false,
                    onBack = onDismiss,
                    onContinueInChat = { prof, sid, reply, transferId, written, current ->
                        dispatchRoutineContinuation(
                            isCurrentPage = { latestIsCurrentPage() },
                            continueWithResult = {
                                latestContinueRoutine(prof, sid, reply, transferId, written) { latestIsCurrentPage() && current() }
                            },
                            onDismiss = { latestOnDismiss() },
                        )
                    },
                    onUnauthorized = onUnauthorized,
                )
            }
            ParityRoute.Analytics ->
                ParityAnalyticsSplitPane(
                    wave2 = wave2,
                    profile = activeProfile,
                    uiAuth = uiAuth,
                    online = online,
                    isSplitPane = false,
                    onBack = onDismiss,
                    onUnauthorized = onUnauthorized,
                    accountKey = accountKey,
                    authorizedBots = authorizedBots,
                )
            ParityRoute.Plugins -> {
                val mcp = (routeFocus as? RouteFocus.Tool)?.takeIf { it.server == "MCP" && it.name.startsWith("mcp:") }
                when {
                    routeFocus is RouteFocus.InstallSkill -> {
                        val installOwner = remember(route, routeFocus, activeProfile) { taskAccess.owner(activeProfile) }
                        SkillHubBrowseSheet(
                            profile = activeProfile,
                            client = capabilityClient,
                            initial = routeFocus.value,
                            isCurrentTarget = { isCurrentPage() && installOwner != null && taskAccess.retains(installOwner) },
                            onInstalled = reloadCapabilities,
                            onDismiss = onDismiss,
                        )
                    }
                    routeFocus is RouteFocus.Skill || routeFocus == RouteFocus.Skills || routeFocus == RouteFocus.Mcp || mcp != null ->
                        BotProfileCapabilities(
                            profile = activeProfile,
                            label = activeProfileLabel,
                            snapshot = capabilitySnapshot,
                            store = profiles,
                            onRefresh = reloadCapabilities,
                            onSkillsChanged = reloadCapabilities,
                            onBack = onDismiss,
                            capabilityClient = capabilityClient,
                            memoryClient = memoryClient,
                            onSendSlashCommand = { cmd ->
                                onSendSlashCommand(cmd).also { if (it.inserted) onDismiss() }
                            },
                            initialSkill = (routeFocus as? RouteFocus.Skill)?.id,
                            initialMcp = mcp?.name?.removePrefix("mcp:"),
                            startOnMcp = mcp != null || routeFocus == RouteFocus.Mcp,
                            isCurrentPage = isCurrentPage,
                        )
                    else ->
                        PluginCenterScreen(
                            profile = activeProfile,
                            client = capabilityClient,
                            embedded = false,
                            focus = routeFocus,
                            onBack = onDismiss,
                        )
                }
            }
            ParityRoute.SkillCurator -> {
                var skills by remember(activeProfile) { mutableStateOf<List<ManagedSkillItem>>(emptyList()) }
                LaunchedEffect(activeProfile) {
                    cancellableRunCatching { capabilityClient.listSkills(activeProfile) }.onSuccess { skills = it }
                }
                SkillCuratorSheet(
                    profile = activeProfile,
                    skills = skills,
                    client = capabilityClient,
                    memoryClient = memoryClient,
                    onSkillsChanged = {
                        scope.launch {
                            cancellableRunCatching { capabilityClient.listSkills(activeProfile) }.onSuccess { skills = it }
                        }
                    },
                    onSendSlashCommand = { cmd ->
                        onSendSlashCommand(cmd).also { if (it.inserted) onDismiss() }
                    },
                    onDismiss = onDismiss,
                )
            }
            ParityRoute.MemoryEditor ->
                MemoryEditorScreen(
                    profile = activeProfile,
                    client = memoryClient,
                    embedded = false,
                    onOpenStarMap = { onNavigateRoute(ParityRoute.StarMap, null) },
                    onSendSlashCommand = { cmd ->
                        onSendSlashCommand(cmd).also { if (it.inserted) onDismiss() }
                    },
                    onBack = onDismiss,
                )
            ParityRoute.StarMap ->
                StarMapScreen(
                    profile = activeProfile,
                    label = activeProfileLabel,
                    client = memoryClient,
                    onOpenSession = { sid ->
                        onDismiss()
                        onOpenSession(activeProfile, sid)
                    },
                    onBack = onDismiss,
                )
            ParityRoute.HostedConnectors -> {
                val client =
                    remember(api, activeProfile) {
                        val rpc = buildGatewayRpcCaller(api, activeProfile)
                        HostedConnectorsClient(
                            rpc = HostedConnectorRpcCaller { method, params, beforeSend -> rpc.call(method, params, beforeSend) },
                            profile = activeProfile,
                        )
                    }
                HostedConnectorsScreen(
                    client = client,
                    onBack = onDismiss,
                    onOpenAuthUrl = { url -> openExternalUrlChecked(url.toString()) },
                )
            }
            ParityRoute.MessagingChannels -> {
                SelfAppControlGuard.ProtectScreen()
                ProtectSetupSecrets(active = true)
                val owner = remember(route, activeProfile, uiAuth, taskAccess) { taskAccess.owner(activeProfile) }
                val capturedAuthGen = remember(route, api, activeProfile, uiAuth) { api.nativeGateway.authenticationGeneration }
                val currentIsPage by androidx.compose.runtime.rememberUpdatedState(isCurrentPage)
                val ownerWriteGuard: () -> Unit = {
                    verifyMessagingChannelsWrite(
                        hasIdentity = api.identity != null,
                        authMatches = api.nativeGateway.authenticationGeneration == capturedAuthGen,
                        ownerPresent = owner != null,
                        ownerRetained = owner != null && taskAccess.retains(owner),
                    )
                }
                val pageWriteGuard: () -> Unit = {
                    verifyMessagingChannelsWrite(
                        hasIdentity = api.identity != null,
                        authMatches = api.nativeGateway.authenticationGeneration == capturedAuthGen,
                        ownerPresent = owner != null,
                        ownerRetained = owner != null && taskAccess.retains(owner),
                        requireCurrentPage = true,
                        isCurrentPage = currentIsPage(),
                    )
                }
                val client =
                    remember(api, owner, capturedAuthGen, taskAccess) {
                        if (owner == null || !taskAccess.retains(owner)) {
                            null
                        } else {
                            runCatching { MessagingChannelsClient(api.origin, api.authenticatedHttpClient, ownerWriteGuard) }.getOrNull()
                        }
                    }
                if (client != null) {
                    MessagingChannelsScreen(
                        client = client,
                        profile = activeProfile,
                        onBack = onDismiss,
                        beforeWrite = pageWriteGuard,
                    )
                } else {
                    ParityOriginNoticeScreen("消息渠道管理", onDismiss)
                }
            }
            ParityRoute.TelegramQuickSetup -> {
                SelfAppControlGuard.ProtectScreen()
                ProtectSetupSecrets(active = true)
                val owner = remember(route, activeProfile, uiAuth, taskAccess) { taskAccess.owner(activeProfile) }
                val capturedAuthGen = remember(route, api, activeProfile, uiAuth) { api.nativeGateway.authenticationGeneration }
                val currentIsPage by androidx.compose.runtime.rememberUpdatedState(isCurrentPage)
                val ownerWriteGuard: () -> Unit = {
                    verifyMessagingChannelsWrite(
                        hasIdentity = api.identity != null,
                        authMatches = api.nativeGateway.authenticationGeneration == capturedAuthGen,
                        ownerPresent = owner != null,
                        ownerRetained = owner != null && taskAccess.retains(owner),
                    )
                }
                val pageWriteGuard: () -> Unit = {
                    verifyMessagingChannelsWrite(
                        hasIdentity = api.identity != null,
                        authMatches = api.nativeGateway.authenticationGeneration == capturedAuthGen,
                        ownerPresent = owner != null,
                        ownerRetained = owner != null && taskAccess.retains(owner),
                        requireCurrentPage = true,
                        isCurrentPage = currentIsPage(),
                    )
                }
                val client =
                    remember(api, owner, capturedAuthGen, taskAccess) {
                        if (owner == null || !taskAccess.retains(owner)) {
                            null
                        } else {
                            runCatching { MessagingChannelsClient(api.origin, api.authenticatedHttpClient, ownerWriteGuard) }.getOrNull()
                        }
                    }
                if (client != null) {
                    TelegramQuickSetupSheet(
                        client = client,
                        profile = activeProfile,
                        onDismiss = onDismiss,
                        onCompleted = {
                            Toast.makeText(context, "Telegram 渠道已更新", Toast.LENGTH_SHORT).show()
                            onDismiss()
                        },
                        beforeWrite = pageWriteGuard,
                    )
                } else {
                    ParityOriginNoticeScreen("Telegram 快捷配对", onDismiss)
                }
            }
            is ParityRoute.WorkspaceFiles ->
                WorkspaceFilesRoute(
                    api = api,
                    owner = remember { taskAccess.owner(activeProfile) },
                    session = session,
                    access = taskAccess,
                    sprint = sprint,
                    tracker = artifactTracker,
                    profileLabel = activeProfileLabel,
                    serverLabel = serverLabel,
                    initialPath = route.initialPath,
                    focus = routeFocus as? RouteFocus.File,
                    back = fileBack,
                    onInsertDraft = onInsertDraft,
                    onBack = onDismiss,
                )
            ParityRoute.LiveVoice ->
                ParityLiveVoiceRoute(
                    api = api,
                    accountKey = accountKey,
                    serverLabel = serverLabel,
                    profile = activeProfile,
                    sessionId =
                        session.sessionId?.takeIf {
                            session.botProfile == activeProfile && taskAccess.locate(session) != null
                        },
                    onBack = onDismiss,
                )
            ParityRoute.MobileGrants -> {
                if (routeFocus is RouteFocus.MobileReceipt) {
                    HandoffReceiptReview(routeFocus, dashboardAccount, activeProfile, activeProfileLabel, mobileGrantStore, onDismiss)
                    return@WorkspaceDialog
                }
                val locatedSession = taskAccess.locate(session)?.takeIf { session.botProfile == activeProfile }
                val activeSessionId = session.sessionId?.takeIf { locatedSession != null }
                val activeTaskId =
                    if (locatedSession != null && session.live?.finished == false) {
                        locatedSession.startedAt?.toString() ?: activeSessionId
                    } else {
                        commandCenterSnapshot.items
                            .firstOrNull { item ->
                                item.isActive &&
                                    !item.expired &&
                                    item.source.profile == activeProfile &&
                                    item.source.serverId.trimEnd('/') == api.origin.toString().trimEnd('/')
                            }?.source
                            ?.let { src -> src.location?.startedAt?.toString() ?: src.sessionId }
                    }
                ParityMobileGrantsRoute(
                    api = api,
                    dashboardAccount = dashboardAccount,
                    activeProfile = activeProfile,
                    activeProfileLabel = activeProfileLabel,
                    sessionId = activeSessionId,
                    activeTaskId = activeTaskId,
                    mobileGrantStore = mobileGrantStore,
                    mobileCoordinator = mobileCoordinator,
                    onBack = onDismiss,
                )
            }
            ParityRoute.ThemeGallery ->
                ParityThemeGalleryRoute(
                    transfer = routeFocus as? RouteFocus.ThemeTransfer,
                    themeLibrary = themeLibrary,
                    themePreferences = themePreferences,
                    onCopyText = copyText,
                    onOpenStorageUsage = onOpenStorageUsage,
                    onBack = onDismiss,
                )
            ParityRoute.LanguageSettings -> {
                val lifecycleOwner = LocalLifecycleOwner.current
                DisposableEffect(lifecycleOwner, localeManager) {
                    val observer =
                        LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_RESUME) {
                                localeManager.syncFromSystem()
                            }
                        }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }
                val selected by localeManager.currentSelection.collectAsState()
                val effective by localeManager.effectiveLocale.collectAsState()
                LanguageSettingsSheet(
                    selectedLocale = selected,
                    effectiveLocale = effective,
                    systemLocales = localeManager.systemLocales(),
                    onSelectLocale = { locale -> localeManager.selectLocale(locale) },
                    onDismiss = onDismiss,
                    onOpenSystemAppLanguageSettings = { openAppLocaleSettings(context) },
                )
            }
            ParityRoute.AutoArchive -> {
                val original = remember { taskAccess.owner(activeProfile) }
                if (original == null || original.profile != activeProfile || !taskAccess.retains(original)) {
                    ProfileSettingsLayout("自动归档", onDismiss) {
                        Text("Bot 或访问权限已变化。请重新打开自动归档。")
                    }
                } else {
                    val editing = rememberCoroutineScope()

                    fun current() = editing.isActive && taskAccess.retains(original)
                    val controller =
                        remember(original, api) {
                            val store =
                                AutoArchivePolicyStore(
                                    SharedPrefsAutoArchiveStorage(context.accountPreferences("auto_archive", accountKey)),
                                )
                            val service = api.services.rest("/api/config", profile = original.profile)
                            val writeService = api.services.rest("/api/config", "PUT", profile = original.profile)
                            val gateway =
                                AutoArchiveConfigClient(
                                    base = api.origin,
                                    client = api.authenticatedHttpClient,
                                    identity = { api.identity },
                                    generation = { api.nativeGateway.authenticationGeneration },
                                    authorize = { profile, writing ->
                                        if (original.profile != profile || !current()) throw CancellationException("访问权限已变化")
                                        api.services.requireRead(if (writing) writeService else service, manual = true)
                                    },
                                    epoch = { api.services.epochFor(service) },
                                )
                            AutoArchivePolicyController(
                                store,
                                gateway,
                                original.profile,
                                current = ::current,
                                epoch = { api.services.epochFor(service) },
                                unauthorized = { onUnauthorized(original.login) },
                            )
                        }
                    LaunchedEffect(controller) { controller.refresh() }
                    AutoArchiveSettingsSheet(
                        uiState = controller.state,
                        targetLabel = "$serverLabel · ${original.profile}",
                        onUpdate = { enabled, days -> editing.launch { controller.update(enabled, days) } },
                        onDismiss = onDismiss,
                        previewSessions = directorySessions.autoArchiveFor(original.profile) { taskAccess.retains(original, it) },
                        onRetryRefresh = { editing.launch { controller.refresh() } },
                    )
                }
            }
            ParityRoute.GitReview ->
                ParityGitReviewRoute(
                    api = api,
                    serverLabel = serverLabel,
                    profile = activeProfile,
                    profileLabel = activeProfileLabel,
                    session = session,
                    sprint = sprint,
                    artifactTracker = artifactTracker,
                    taskAccess = taskAccess,
                    uiAuth = uiAuth,
                    onUnauthorized = onUnauthorized,
                    onOpenUrl = openExternalUrl,
                    onBack = onDismiss,
                )
            ParityRoute.Terminal ->
                ParityTerminalRoute(
                    api = api,
                    accountKey = accountKey,
                    serverLabel = serverLabel,
                    profile = activeProfile,
                    onCopyText = copySensitiveText,
                    onSendSelectionToAgent = { draft ->
                        if (onInsertDraft(draft)) onDismiss()
                    },
                    onBack = onDismiss,
                )
            ParityRoute.BotScreen -> {
                val client =
                    remember(api, api.services, activeProfile) {
                        runCatching { api.botScreenClient(activeProfile) }.getOrNull()
                    }
                if (client != null) {
                    BotScreenView(client = client, onBack = onDismiss)
                } else {
                    ParityOriginNoticeScreen("Bot 虚拟桌面", onDismiss)
                }
            }
            is ParityRoute.VaultAndConfig -> {
                val activeSessionId =
                    session.sessionId?.takeIf {
                        session.botProfile == activeProfile && taskAccess.locate(session) != null
                    }
                ParityVaultAndConfigRoute(
                    api = api,
                    serverLabel = serverLabel,
                    profile = activeProfile,
                    activeSessionId = activeSessionId,
                    initialTab = route.initialTab,
                    onCopySecret = copySensitiveText,
                    onOpenSession =
                        activeSessionId?.let { sid ->
                            { onOpenSession(activeProfile, sid) }
                        },
                    onBack = onDismiss,
                )
            }
            ParityRoute.SystemDiagnostics -> {
                val owner = remember { taskOwner(api, uiAuth, activeProfile, profiles, sprint) }
                val retained = remember { sprint.captureSessionRecheck(activeProfile, emptySet()) }
                ParitySystemDiagnosticsRoute(
                    firstSection = (routeFocus as? RouteFocus.Diagnostics)?.section ?: DiagnosticSection.Overview,
                    api = api,
                    serverLabel = serverLabel,
                    profile = activeProfile,
                    onCopyText = copySensitiveText,
                    onOpenLogsViewer = { onNavigateRoute(ParityRoute.LogsViewer, null) },
                    importRetained = retained,
                    importAllowed = {
                        owner != null &&
                            owner.login == uiAuth &&
                            owner.profile == activeProfile &&
                            owner.matches(api) &&
                            isCurrentPage() &&
                            taskAccess.active &&
                            !sprint.isDirectoryDenied(activeProfile) &&
                            profiles.avatarGrant(activeProfile) == owner.grant
                    },
                    onBack = onDismiss,
                )
            }
            ParityRoute.LogsViewer ->
                ParityLogsViewerRoute(
                    api = api,
                    profile = activeProfile,
                    directorySessions = directorySessions,
                    onCopyText = copySensitiveText,
                    onAnalyzeWithAi = { draft ->
                        if (onInsertDraft(draft)) onDismiss()
                    },
                    onOpenSession = { prof, sid ->
                        onDismiss()
                        onOpenSession(prof, sid)
                    },
                    onOpenRoutinesInbox = { onNavigateRoute(ParityRoute.RoutinesInbox, null) },
                    onBack = onDismiss,
                )
            ParityRoute.ForeignSessionImport ->
                ProfileSettingsLayout("导入外部对话", onDismiss) {
                    val owner = remember { taskAccess.owner(activeProfile) }
                    if (owner == null || owner.profile != activeProfile || !taskAccess.retains(owner)) {
                        Text("Bot 或访问权限已变化。请重新打开导入页面。")
                    } else {
                        val reading = rememberCoroutineScope()
                        val reader =
                            remember(owner) {
                                ForeignSessionReader(
                                    api,
                                    sprint.sessionControl,
                                    taskAccess,
                                    owner,
                                    reading,
                                    onUnauthorized,
                                    resources = { context.currentHermesResources() },
                                )
                            }
                        ForeignSessionImportInlinePanel(reader, "$serverLabel · ${owner.profile}") { sid ->
                            if (reader.current && taskAccess.retains(owner, sid)) {
                                onDismiss()
                                onOpenSession(owner.profile, sid)
                            }
                        }
                    }
                }
            ParityRoute.TaskTemplates ->
                androidx.compose.runtime.key(templates, taskAccess) {
                    val source = remember { taskAccess.locate(session) }
                    val original = source?.takeIf { it.owner.profile == activeProfile && taskAccess.resolve(it) === session }
                    if (original == null) {
                        ProfileSettingsLayout("任务模板", onDismiss) {
                            SettingsNoticeCard(text = CHANGED_ROUTE_OWNER, tone = HermesBadgeTone.Neutral)
                        }
                    } else {
                        TaskTemplateDialog(
                            initialText = null,
                            currentDraft = session.input,
                            sourceProfile = activeProfile,
                            sourceRoom = session.hostedRoomKey,
                            sourceSession = original.historySessionId?.let { profileSessionKey(activeProfile, it) },
                            store = templates,
                            profiles = profiles,
                            attachments = attachments,
                            routing = templateRouting,
                            canRead = { template ->
                                taskAccess.resolve(original) === session &&
                                    canReadTaskTemplate(
                                        template,
                                        profiles.directory
                                            ?.profiles
                                            .orEmpty()
                                            .toSet(),
                                    ) &&
                                    templateRouting.source(template)?.invoke() == true
                            },
                            onDismiss = onDismiss,
                        )
                    }
                }
            ParityRoute.OnboardingReplay ->
                helpState.SaveableStateProvider("usage-help") {
                    // A Bot without an available chat model can still have editable provider settings.
                    val grant =
                        if (profiles.directoryVerified && activeProfile in authorizedProfileSet) {
                            profiles.avatarGrant(activeProfile)
                        } else {
                            null
                        }
                    val allowed = grant != null

                    fun stillAuthorized() =
                        isCurrentPage() && grant != null && profiles.directoryVerified && profiles.avatarGrant(activeProfile) == grant
                    val destination = requireNotNull(guideDestination)
                    val bots = authorizedBots.filter { profiles.canStartChat(it.first) }
                    val botGrants = bots.mapNotNull { (id, _) -> profiles.avatarGrant(id)?.let { id to it } }.toMap()
                    val readProgress: (suspend () -> Int)? =
                        if (activeProfile == "default" && allowed) {
                            {
                                val caller = buildGatewayRpcCaller(api, activeProfile)
                                val client =
                                    OnboardingRpcClient { method, params ->
                                        caller.call(method, params) { check(stillAuthorized()) }
                                    }
                                // A sessionless read retires the upstream's active first-chat sessions.
                                val progress =
                                    try {
                                        client.fetchState()
                                    } catch (error: ApiException) {
                                        if (error.httpCode == 401) onUnauthorized(uiAuth)
                                        throw error
                                    }
                                check(stillAuthorized())
                                when {
                                    progress.skipped -> R.string.parity_guide_desktop_skipped
                                    progress.activeRunId != null -> R.string.parity_guide_desktop_running
                                    progress.completed -> R.string.parity_guide_desktop_done
                                    else -> R.string.parity_guide_desktop_open
                                }
                            }
                        } else {
                            null
                        }
                    OnboardingFlowScreen(
                        store = onboardingStore,
                        services = api.services,
                        activeBot = guideAssistantName(activeProfile, activeProfileLabel, bots).takeIf { allowed },
                        availableBots = bots,
                        exampleDestination = destination,
                        exampleIssue = destination.rejection(session, uiAuth, activeProfile, grant, profiles.canStartChat(activeProfile)),
                        onUseExample = use@{ prompt ->
                            if (!isCurrentPage()) return@use R.string.parity_guide_reopen
                            val issue = onUseExample(destination, prompt)
                            if (issue == null) onDismiss()
                            issue
                        },
                        onSelectBot = { profile ->
                            val expected = botGrants[profile]
                            val usable =
                                isCurrentPage() &&
                                    expected != null &&
                                    profiles.canStartChat(profile) &&
                                    profiles.canReceiveChat(profile, expected)
                            if (usable) {
                                onDismiss()
                                onSelectBot(profile)
                            }
                            usable
                        },
                        onManageBot = {
                            if (stillAuthorized()) onManageBot(activeProfile) else CHANGED_ROUTE_OWNER
                        },
                        onOpen = { target ->
                            if (target == ParityRoute.ThemeGallery || stillAuthorized()) {
                                onNavigateRoute(target, null)
                            }
                        },
                        onSwitchServer = {
                            if (isCurrentPage()) {
                                onDismiss()
                                onSwitchServer()
                            }
                        },
                        onRefreshBots = {
                            try {
                                profiles.refreshDirectory()
                            } catch (error: ApiException) {
                                if (error.httpCode == 401) onUnauthorized(uiAuth)
                                throw error
                            }
                        },
                        onReadProgress = readProgress,
                        onClose = onDismiss,
                    )
                }
        }
    }
}

@Composable
internal fun ParityOriginNoticeScreen(
    title: String,
    onBack: () -> Unit,
) {
    ProfileSettingsLayout(title, onBack) {
        SettingsNoticeCard(
            text = "此功能需要已连接的远端 HTTPS Hermes 服务器，当前连接模式暂不支持。",
            tone = HermesBadgeTone.Neutral,
        )
    }
}

@Composable
private fun ParityAccountPlanRoute(
    api: Api,
    profile: String,
    sprint: SprintWorkspaceController,
    wave2: Wave2WorkspaceController,
    uiAuth: Int,
    onBack: () -> Unit,
    onOpenBrowser: (HttpUrl) -> Boolean,
    onOpenNousAuth: () -> Unit,
    onSignOut: () -> Unit,
    onUnauthorized: (Int) -> Unit,
) {
    val client =
        remember(api, profile) {
            runCatching {
                AccountBillingClient(
                    origin = api.origin,
                    authenticatedClient = api.authenticatedHttpClient,
                    rpc = buildGatewayRpcCaller(api, profile),
                    profile = profile,
                    stepUpCaller = buildBillingStepUpCaller(api, profile),
                    termuxEndpoint = api.termuxEndpoint,
                )
            }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("账号与套餐额度", onBack)
        return
    }
    var uiState by remember(client) {
        mutableStateOf(
            AccountPlanUiState(
                overview =
                    AccountPlanOverview(
                        hostedCloudMachineCount = wave2.cloudSnapshot.machines.size,
                        hostedCloudRunningCount = wave2.cloudSnapshot.machines.count { it.status.equals("running", ignoreCase = true) },
                        isSelfHostedServer = api.phone == null,
                    ),
                accountDisplayName = null,
                serverUserId = api.userId,
                serverLabel = if (api.phone != null) "本机" else api.origin.toString().removeSuffix("/"),
                botKey = profile,
                loading = true,
                initialized = false,
            ),
        )
    }

    fun Throwable.asBillingError(): BillingEnvelopeError {
        if (this is ApiException && httpCode == 401) {
            return BillingEnvelopeError(
                code = "server_unauthorized",
                message = "当前 Hermes 服务器登录已失效，请重新登录服务器",
            )
        }
        val code =
            when {
                this is ApiException && httpCode == 429 -> KnownBillingRefusalCode.RATE_LIMITED.wireCode
                this is ApiException && httpCode == 403 -> KnownBillingRefusalCode.ROLE_REQUIRED.wireCode
                else -> KnownBillingRefusalCode.TEMPORARILY_UNAVAILABLE.wireCode
            }
        return BillingEnvelopeError(
            code = code,
            message = message?.takeIf(String::isNotBlank) ?: defaultBillingErrorMessage(code),
        )
    }

    suspend fun collectProviderQuotas(): Map<String, ProviderQuota> {
        val catalog = sprint.modelCatalogFor(profile, uiAuth) ?: return uiState.overview.providerQuotas
        val providers = catalog.uniqueRoutes().filter { it.authenticated && it.quota != null }
        if (providers.isEmpty()) return emptyMap()
        val collected = linkedMapOf<String, ProviderQuota>()
        providers.forEach { route ->
            val inline = route.quota
            if (inline != null && !inline.onDemand) {
                collected[route.slug] = inline
            }
        }
        val onDemandSlugs = providers.filter { it.quota?.onDemand == true }.map { it.slug }.toSet()
        if (onDemandSlugs.isNotEmpty()) {
            val watch = sprint.modelCatalogWatch(profile, uiAuth, wave2.hermesFeatures(api), onUnauthorized)
            val fetched = cancellableRunCatching { watch?.quota?.read(onDemandSlugs) }.getOrNull()
            fetched?.providers?.forEach { (slug, quota) ->
                if (quota != null) collected[slug] = quota
            }
        }
        return collected
    }

    suspend fun refreshOverview(): Result<Unit> {
        uiState = uiState.copy(loading = true, notice = null, lastError = null)
        var refreshedError: BillingEnvelopeError? = null
        val outcome =
            cancellableRunCatching {
                var firstError: BillingEnvelopeError? = null

                fun recordError(err: Throwable) {
                    if (err is CancellationException) throw err
                    if (err is ApiException && err.httpCode == 401) {
                        onUnauthorized(uiAuth)
                    }
                    if (firstError == null) {
                        firstError = err.asBillingError()
                    }
                }

                val portal =
                    try {
                        client.fetchPortalStatus()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: ApiException) {
                        if (err.httpCode == 404) {
                            PortalAccountStatus(supported = false)
                        } else {
                            recordError(err)
                            uiState.overview.portal
                        }
                    } catch (err: Exception) {
                        recordError(err)
                        uiState.overview.portal
                    }
                val usage =
                    try {
                        client.fetchUsageBars()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: ApiException) {
                        if (err.httpCode == 404) {
                            BillingUsageModel()
                        } else {
                            recordError(err)
                            uiState.overview.usage
                        }
                    } catch (err: Exception) {
                        recordError(err)
                        uiState.overview.usage
                    }
                var billingFailed = false
                val billing =
                    try {
                        client.fetchBillingState().also { fetched ->
                            if (!fetched.ok || fetched.error != null) billingFailed = true
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: ApiException) {
                        if (err.httpCode == 404) {
                            null
                        } else {
                            billingFailed = true
                            recordError(err)
                            uiState.overview.billing
                        }
                    } catch (err: Exception) {
                        billingFailed = true
                        recordError(err)
                        uiState.overview.billing
                    }
                var subscriptionFailed = false
                val subscription =
                    try {
                        client.fetchSubscriptionState().also { fetched ->
                            if (!fetched.ok || fetched.error != null) subscriptionFailed = true
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: ApiException) {
                        if (err.httpCode == 404) {
                            null
                        } else {
                            subscriptionFailed = true
                            recordError(err)
                            uiState.overview.subscription
                        }
                    } catch (err: Exception) {
                        subscriptionFailed = true
                        recordError(err)
                        uiState.overview.subscription
                    }
                val freeTier =
                    try {
                        client.fetchFreeTierStatus()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: ApiException) {
                        if (err.httpCode == 404) {
                            null
                        } else {
                            recordError(err)
                            uiState.overview.freeTier
                        }
                    } catch (err: Exception) {
                        recordError(err)
                        uiState.overview.freeTier
                    }
                val providerQuotas = collectProviderQuotas()
                val effectiveError = firstError ?: billing?.error ?: subscription?.error ?: freeTier?.error
                val nextDisplayName =
                    when {
                        !billingFailed && billing?.orgName != null -> billing.orgName
                        !subscriptionFailed && subscription?.orgName != null -> subscription.orgName
                        billingFailed || subscriptionFailed -> uiState.accountDisplayName
                        else -> billing?.orgName ?: subscription?.orgName
                    }
                refreshedError = effectiveError
                uiState =
                    uiState.copy(
                        overview =
                            AccountPlanOverview(
                                portal = portal,
                                usage = usage,
                                billing = billing,
                                subscription = subscription,
                                freeTier = freeTier,
                                hostedCloudMachineCount = wave2.cloudSnapshot.machines.size,
                                hostedCloudRunningCount =
                                    wave2.cloudSnapshot.machines.count {
                                        it.status.equals("running", ignoreCase = true)
                                    },
                                providerQuotas = providerQuotas,
                                isSelfHostedServer = api.phone == null,
                            ),
                        accountDisplayName = nextDisplayName,
                        loading = false,
                        initialized = true,
                        lastError = effectiveError,
                        subscriptionRefreshFailed = subscriptionFailed,
                        billingRefreshFailed = billingFailed,
                    )
            }.onFailure { err ->
                if (err is CancellationException) throw err
                uiState =
                    uiState.copy(
                        loading = false,
                        initialized = true,
                        lastError = err.asBillingError(),
                        notice = err.message,
                        subscriptionRefreshFailed = true,
                        billingRefreshFailed = true,
                    )
            }
        val err = refreshedError
        return if (outcome.isSuccess && err != null) {
            Result.failure(ApiException(err.message))
        } else {
            outcome
        }
    }
    LaunchedEffect(client) { refreshOverview() }
    val actions =
        remember(client) {
            object : AccountPlanActions {
                override suspend fun refresh() = refreshOverview()

                override suspend fun openPortalInBrowser(url: HttpUrl): Result<Unit> =
                    cancellableRunCatching {
                        if (!onOpenBrowser(url)) {
                            throw ApiException("无法打开外部浏览器，请检查系统浏览器设置后重试")
                        }
                    }

                override suspend fun signInNous(): Result<Unit> = cancellableRunCatching { onOpenNousAuth() }

                override suspend fun signOutCurrentServer(): Result<Unit> = cancellableRunCatching { onSignOut() }

                override suspend fun reconnectNous(): Result<Unit> = cancellableRunCatching { onOpenNousAuth() }

                override suspend fun previewTierChange(tierId: String) = cancellableRunCatching { client.previewSubscriptionChange(tierId) }

                override suspend fun confirmTierUpgrade(
                    tierId: String,
                    idempotencyKey: String,
                ) = cancellableRunCatching { client.upgradeSubscription(tierId, idempotencyKey) }

                override suspend fun scheduleTierChange(
                    tierId: String?,
                    cancel: Boolean,
                ) = cancellableRunCatching { client.scheduleSubscriptionChange(tierId, cancel) }

                override suspend fun resumeSubscription() =
                    cancellableRunCatching {
                        client.resumeSubscription()
                    }

                override suspend fun startTopUp(
                    amountUsd: Double,
                    idempotencyKey: String,
                ) = cancellableRunCatching { client.startTopUpCharge(amountUsd, idempotencyKey) }

                override suspend fun pollCharge(chargeId: String) = cancellableRunCatching { client.pollChargeStatus(chargeId) }

                override suspend fun updateAutoReload(
                    enabled: Boolean,
                    thresholdUsd: Double?,
                    topUpAmountUsd: Double?,
                ) = cancellableRunCatching { client.updateAutoReload(enabled, thresholdUsd, topUpAmountUsd) }

                override suspend fun updateKeepGoingOnCredits(enabled: Boolean) =
                    cancellableRunCatching { client.updateKeepGoingOnCredits(enabled) }

                override suspend fun requestStepUp(onVerification: (BillingStepUpVerification) -> Unit) =
                    cancellableRunCatching { client.requestBillingStepUp(onVerification = onVerification) }

                override suspend fun provisionOrClaimFreeTier() =
                    cancellableRunCatching {
                        client.provisionFreeTier()
                    }
            }
        }
    AccountPlanScreen(state = uiState, actions = actions, onBack = onBack)
}
